package com.goodspb.piji.coding.session;

import com.goodspb.piji.agent.AgentMessage;
import com.goodspb.piji.agent.AppMessage;
import com.goodspb.piji.agent.LlmMessage;
import com.goodspb.piji.ai.Api;
import com.goodspb.piji.ai.AssistantContent;
import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.Content;
import com.goodspb.piji.ai.ImageContent;
import com.goodspb.piji.ai.Message;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.SystemMessage;
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.ThinkingContent;
import com.goodspb.piji.ai.Tool;
import com.goodspb.piji.ai.ToolCall;
import com.goodspb.piji.ai.ToolResultMessage;
import com.goodspb.piji.ai.Usage;
import com.goodspb.piji.ai.UsageCost;
import com.goodspb.piji.ai.UserContent;
import com.goodspb.piji.ai.UserMessage;
import com.goodspb.piji.coding.CodingMessage;
import com.goodspb.piji.session.SessionMessage;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * Converts messages to and from Pi's JSON shape: a {@code role}, camelCase fields and timestamps in epoch
 * milliseconds. Session files and the CLI's JSON mode both use it.
 */
public final class MessageJson {

    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    private MessageJson() {}

    /**
     * Encodes a transcript message. An application message that is not a {@link SessionMessage} or a
     * {@link CodingMessage} becomes an object with only its {@code role}.
     *
     * @param message the message
     * @return the JSON object
     */
    public static ObjectNode encode(AgentMessage message) {
        return switch (message) {
            case LlmMessage(Message llm) -> encode(llm);
            case SessionMessage.CustomMessage custom -> custom(custom);
            case CodingMessage.BashExecution bash -> bash(bash);
            case SessionMessage.BranchSummary branch -> timestamp(NODES.objectNode().put("role", branch.kind())
                    .put("summary", branch.summary()).put("fromId", branch.fromId()), branch.timestamp());
            case SessionMessage.CompactionSummary compaction -> timestamp(NODES.objectNode()
                    .put("role", compaction.kind()).put("summary", compaction.summary())
                    .put("tokensBefore", compaction.tokensBefore()), compaction.timestamp());
            case AppMessage app -> NODES.objectNode().put("role", app.kind());
        };
    }

    /**
     * Encodes a model message.
     *
     * @param message the message
     * @return the JSON object
     */
    public static ObjectNode encode(Message message) {
        return switch (message) {
            case SystemMessage system -> system(system);
            case UserMessage user -> timestamp(withContent(NODES.objectNode().put("role", "user"),
                    user.content()), user.timestamp());
            case AssistantMessage assistant -> assistant(assistant);
            case ToolResultMessage result -> toolResult(result);
        };
    }

    /**
     * Decodes a transcript message written by {@link #encode(AgentMessage)} or by Pi. User and custom
     * content may be a plain string.
     *
     * @param node the JSON object
     * @return the message
     * @throws IllegalArgumentException if the object is not a message this class knows
     */
    public static AgentMessage decode(JsonNode node) {
        String role = text(node, "role");
        return switch (role) {
            case "system" -> AgentMessage.of(decodeSystem(node));
            case "user" -> AgentMessage.of(new UserMessage(userContents(node.get("content")), time(node)));
            case "assistant" -> AgentMessage.of(decodeAssistant(node));
            case "toolResult" -> AgentMessage.of(new ToolResultMessage(text(node, "toolCallId"),
                    text(node, "toolName"), userContents(node.get("content")), optionalNode(node, "details"),
                    node.path("isError").asBoolean(false), time(node)));
            case "custom" -> new SessionMessage.CustomMessage(text(node, "customType"),
                    userContents(node.get("content")), node.path("display").asBoolean(true),
                    optionalNode(node, "details"), time(node));
            case "bashExecution" -> decodeBash(node);
            case "branchSummary" -> new SessionMessage.BranchSummary(text(node, "summary"),
                    node.path("fromId").asString("root"), time(node));
            case "compactionSummary" -> new SessionMessage.CompactionSummary(text(node, "summary"),
                    node.path("tokensBefore").asLong(0), time(node));
            default -> throw new IllegalArgumentException("unknown message role " + role);
        };
    }

    /**
     * Encodes content blocks.
     *
     * @param blocks the blocks
     * @return the JSON array
     */
    public static ArrayNode contents(List<? extends Content> blocks) {
        ArrayNode array = NODES.arrayNode();
        blocks.forEach(block -> array.add(content(block)));
        return array;
    }

    /**
     * Returns Pi's name for a stop reason.
     *
     * @param reason the stop reason
     * @return {@code stop}, {@code length}, {@code toolUse}, {@code error} or {@code aborted}
     */
    public static String stopReason(StopReason reason) {
        return switch (reason) {
            case STOP -> "stop";
            case LENGTH -> "length";
            case TOOL_USE -> "toolUse";
            case ERROR -> "error";
            case ABORTED -> "aborted";
        };
    }

    // Encoding

    private static ObjectNode system(SystemMessage message) {
        var node = NODES.objectNode().put("role", "system").put("content", message.content());
        ObjectNode sections = node.putObject("sections");
        message.sections().forEach((name, text) -> {
            if (text == null) {
                sections.putNull(name);
            } else {
                sections.put(name, text);
            }
        });
        ArrayNode added = node.putArray("toolsAdded");
        for (Tool tool : message.toolsAdded()) {
            added.addObject().put("name", tool.name()).put("description", tool.description())
                    .set("parameters", tool.parameters());
        }
        ArrayNode removed = node.putArray("toolsRemoved");
        message.toolsRemoved().forEach(name -> removed.addObject().put("name", name));
        return timestamp(node, message.timestamp());
    }

    private static ObjectNode assistant(AssistantMessage message) {
        var node = withContent(NODES.objectNode().put("role", "assistant"), message.content());
        node.put("api", message.api().id()).put("provider", message.provider()).put("model", message.model());
        node.set("usage", usage(message.usage()));
        node.put("stopReason", stopReason(message.stopReason()));
        if (message.errorMessage() != null) {
            node.put("errorMessage", message.errorMessage());
        }
        return timestamp(node, message.timestamp());
    }

    private static ObjectNode toolResult(ToolResultMessage message) {
        var node = NODES.objectNode().put("role", "toolResult")
                .put("toolCallId", message.toolCallId()).put("toolName", message.toolName());
        withContent(node, message.content());
        if (message.details() != null) {
            node.set("details", message.details());
        }
        node.put("isError", message.isError());
        return timestamp(node, message.timestamp());
    }

    private static ObjectNode custom(SessionMessage.CustomMessage message) {
        var node = NODES.objectNode().put("role", message.kind()).put("customType", message.customType());
        withContent(node, message.content());
        node.put("display", message.display());
        if (message.details() != null) {
            node.set("details", message.details());
        }
        return timestamp(node, message.timestamp());
    }

    private static ObjectNode bash(CodingMessage.BashExecution message) {
        var node = NODES.objectNode().put("role", message.kind()).put("command", message.command())
                .put("output", message.output());
        if (message.exitCode() != null) {
            node.put("exitCode", message.exitCode());
        }
        node.put("cancelled", message.cancelled()).put("truncated", message.truncated());
        if (message.fullOutputPath() != null) {
            node.put("fullOutputPath", message.fullOutputPath());
        }
        if (message.fullOutputError() != null) {
            node.put("fullOutputError", message.fullOutputError());
        }
        timestamp(node, message.timestamp());
        if (message.excludeFromContext()) {
            node.put("excludeFromContext", true);
        }
        return node;
    }

    private static ObjectNode withContent(ObjectNode node, List<? extends Content> blocks) {
        node.set("content", contents(blocks));
        return node;
    }

    /**
     * Encodes one content block.
     *
     * @param block the block
     * @return the JSON object
     */
    public static ObjectNode content(Content block) {
        return switch (block) {
            case TextContent text -> text(text);
            case ImageContent image -> NODES.objectNode().put("type", "image").put("data", image.data())
                    .put("mimeType", image.mimeType());
            case ThinkingContent thinking -> thinking(thinking);
            case ToolCall call -> toolCall(call);
        };
    }

    private static ObjectNode text(TextContent text) {
        var node = NODES.objectNode().put("type", "text").put("text", text.text());
        if (text.signature() != null) {
            node.put("textSignature", text.signature());
        }
        return node;
    }

    private static ObjectNode thinking(ThinkingContent thinking) {
        var node = NODES.objectNode().put("type", "thinking").put("thinking", thinking.thinking());
        if (thinking.signature() != null) {
            node.put("thinkingSignature", thinking.signature());
        }
        if (thinking.redacted()) {
            node.put("redacted", true);
        }
        return node;
    }

    private static ObjectNode toolCall(ToolCall call) {
        var node = NODES.objectNode().put("type", "toolCall").put("id", call.id()).put("name", call.name());
        node.set("arguments", call.arguments());
        if (call.argumentsError() != null) {
            node.put("argumentsError", call.argumentsError());
        }
        if (call.thoughtSignature() != null) {
            node.put("thoughtSignature", call.thoughtSignature());
        }
        return node;
    }

    /**
     * Encodes token usage and cost.
     *
     * @param usage the usage
     * @return the JSON object
     */
    public static ObjectNode usage(Usage usage) {
        var node = NODES.objectNode().put("input", usage.input()).put("output", usage.output())
                .put("cacheRead", usage.cacheRead()).put("cacheWrite", usage.cacheWrite())
                .put("totalTokens", usage.totalTokens());
        node.putObject("cost").put("input", usage.cost().input()).put("output", usage.cost().output())
                .put("cacheRead", usage.cost().cacheRead()).put("cacheWrite", usage.cost().cacheWrite())
                .put("total", usage.cost().total());
        return node;
    }

    private static ObjectNode timestamp(ObjectNode node, @Nullable Instant timestamp) {
        return node.put("timestamp", timestamp == null ? 0 : timestamp.toEpochMilli());
    }

    // Decoding

    private static CodingMessage.BashExecution decodeBash(JsonNode node) {
        JsonNode exitCode = node.get("exitCode");
        return new CodingMessage.BashExecution(text(node, "command"), text(node, "output"),
                exitCode != null && exitCode.isIntegralNumber() ? Integer.valueOf(exitCode.asInt()) : null,
                node.path("cancelled").asBoolean(false), node.path("truncated").asBoolean(false),
                optionalText(node, "fullOutputPath"), optionalText(node, "fullOutputError"),
                node.path("excludeFromContext").asBoolean(false), time(node));
    }

    private static SystemMessage decodeSystem(JsonNode node) {
        var sections = new LinkedHashMap<String, @Nullable String>();
        for (var field : node.path("sections").properties()) {
            sections.put(field.getKey(), field.getValue().isNull() ? null : field.getValue().asString());
        }
        var added = new ArrayList<Tool>();
        for (JsonNode tool : node.path("toolsAdded")) {
            added.add(new Tool(text(tool, "name"), tool.path("description").asString(""),
                    tool.path("parameters").deepCopy()));
        }
        var removed = new ArrayList<String>();
        for (JsonNode tool : node.path("toolsRemoved")) {
            removed.add(tool.isString() ? tool.asString() : text(tool, "name"));
        }
        return new SystemMessage(node.path("content").asString(""), sections, added, removed, time(node));
    }

    private static AssistantMessage decodeAssistant(JsonNode node) {
        var content = new ArrayList<AssistantContent>();
        for (JsonNode block : node.path("content")) {
            String type = text(block, "type");
            switch (type) {
                case "text" -> content.add(new TextContent(text(block, "text"), optionalText(block, "textSignature")));
                case "thinking" -> content.add(new ThinkingContent(text(block, "thinking"),
                        optionalText(block, "thinkingSignature"), block.path("redacted").asBoolean(false)));
                case "toolCall" -> content.add(new ToolCall(text(block, "id"), text(block, "name"),
                        block.get("arguments") instanceof ObjectNode args ? args.deepCopy() : NODES.objectNode(),
                        optionalText(block, "argumentsError"), optionalText(block, "thoughtSignature")));
                default -> throw new IllegalArgumentException("unknown assistant content type " + type);
            }
        }
        String apiId = text(node, "api");
        Api api = Api.fromId(apiId).orElseThrow(() -> new IllegalArgumentException("unknown api " + apiId));
        return new AssistantMessage(content, api, text(node, "provider"), text(node, "model"),
                decodeUsage(node.path("usage")), decodeStopReason(node.path("stopReason").asString("stop")),
                optionalText(node, "errorMessage"), time(node));
    }

    private static Usage decodeUsage(JsonNode node) {
        JsonNode cost = node.path("cost");
        return new Usage(node.path("input").asLong(0), node.path("output").asLong(0),
                node.path("cacheRead").asLong(0), node.path("cacheWrite").asLong(0),
                node.path("totalTokens").asLong(0),
                new UsageCost(cost.path("input").asDouble(0), cost.path("output").asDouble(0),
                        cost.path("cacheRead").asDouble(0), cost.path("cacheWrite").asDouble(0),
                        cost.path("total").asDouble(0)));
    }

    private static StopReason decodeStopReason(String name) {
        return switch (name) {
            case "length" -> StopReason.LENGTH;
            case "toolUse" -> StopReason.TOOL_USE;
            case "error" -> StopReason.ERROR;
            case "aborted" -> StopReason.ABORTED;
            default -> StopReason.STOP;
        };
    }

    /**
     * Decodes user content, such as a tool result's: a plain string or an array of text and image blocks.
     *
     * @param node the JSON value; {@code null} or JSON null stands for no content
     * @return the content blocks
     * @throws IllegalArgumentException if a block is not text or an image
     */
    public static List<UserContent> userContents(@Nullable JsonNode node) {
        if (node == null || node.isNull()) {
            return List.of();
        }
        if (node.isString()) {
            return List.of(new TextContent(node.asString()));
        }
        var content = new ArrayList<UserContent>();
        for (JsonNode block : node) {
            String type = text(block, "type");
            switch (type) {
                case "text" -> content.add(new TextContent(text(block, "text")));
                case "image" -> content.add(new ImageContent(text(block, "mimeType"), text(block, "data")));
                default -> throw new IllegalArgumentException("unknown user content type " + type);
            }
        }
        return content;
    }

    static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || !value.isString()) {
            throw new IllegalArgumentException("missing string field " + field);
        }
        return value.asString();
    }

    static @Nullable String optionalText(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.isString() ? value.asString() : null;
    }

    static @Nullable JsonNode optionalNode(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() || value.isMissingNode() ? null : value.deepCopy();
    }

    private static Instant time(JsonNode node) {
        return Instant.ofEpochMilli(node.path("timestamp").asLong(0));
    }
}
