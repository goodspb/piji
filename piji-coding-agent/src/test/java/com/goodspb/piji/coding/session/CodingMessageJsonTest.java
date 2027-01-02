package com.goodspb.piji.coding.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.goodspb.piji.agent.AgentMessage;
import com.goodspb.piji.agent.AppMessage;
import com.goodspb.piji.agent.LlmMessage;
import com.goodspb.piji.ai.Api;
import com.goodspb.piji.ai.AssistantMessage;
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
import com.goodspb.piji.ai.UserMessage;
import com.goodspb.piji.coding.CodingMessage;
import com.goodspb.piji.session.SessionMessage;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.JsonNodeFactory;

class CodingMessageJsonTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;
    private static final Instant TIME = Instant.ofEpochMilli(1_700_000_000_123L);

    @Test
    void everyMessageKindSurvivesARoundTripThroughText() {
        var sections = new LinkedHashMap<String, @Nullable String>();
        sections.put("preamble", "You are helpful.");
        sections.put("rules", null);
        var arguments = NODES.objectNode().put("path", "a.txt");
        List<AgentMessage> messages = List.of(
                AgentMessage.of(new SystemMessage("", sections,
                        List.of(new Tool("read", "Read a file", NODES.objectNode().put("type", "object"))),
                        List.of("bash"), Instant.EPOCH)),
                AgentMessage.of(new UserMessage(List.of(new TextContent("look"), new ImageContent("image/png", "AAAA")),
                        TIME)),
                AgentMessage.of(new AssistantMessage(List.of(new ThinkingContent("hmm", "sig", false),
                        new ThinkingContent("", null, true), new TextContent("reading"), new TextContent("signed", "msg_1"),
                        new ToolCall("call-1", "read", arguments, null),
                        new ToolCall("call-2", "read", NODES.objectNode(), "bad json"),
                        new ToolCall("call-3", "read", NODES.objectNode(), null, "c2ln")),
                        Api.ANTHROPIC_MESSAGES, "anthropic", "claude", new Usage(10, 20, 3, 4, 37,
                        new UsageCost(0.1, 0.2, 0.03, 0.04, 0.37)), StopReason.TOOL_USE, null, TIME)),
                AgentMessage.of(new AssistantMessage(List.of(), Api.FAUX, "faux", "echo", Usage.EMPTY,
                        StopReason.ERROR, "boom", TIME)),
                AgentMessage.of(new ToolResultMessage("call-1", "read", List.of(new TextContent("contents")),
                        NODES.objectNode().put("lines", 3), true, TIME)),
                new SessionMessage.CustomMessage("note", List.of(new TextContent("fyi")), false,
                        NODES.objectNode().put("k", 1), TIME),
                new CodingMessage.BashExecution("ls", "a.txt", 0, false, false, null, null, false, TIME),
                new CodingMessage.BashExecution("yes", "y", null, true, true, "/tmp/piji-bash.log", null, true, TIME),
                new CodingMessage.BashExecution("big", "z", 1, false, true, null, "disk full", false, TIME),
                new SessionMessage.BranchSummary("went elsewhere", "abcd1234", TIME),
                new SessionMessage.CompactionSummary("earlier work", 5000, TIME));

        for (AgentMessage message : messages) {
            JsonNode parsed = MAPPER.readTree(MAPPER.writeValueAsString(CodingMessageJson.encode(message)));
            assertThat(CodingMessageJson.decode(parsed)).isEqualTo(message);
        }
    }

    @Test
    void piShapesDecode() {
        AgentMessage user = CodingMessageJson.decode(MAPPER.readTree(
                "{\"role\":\"user\",\"content\":\"plain\",\"timestamp\":7}"));
        assertThat(user).isEqualTo(AgentMessage.of(
                new UserMessage(List.of(new TextContent("plain")), Instant.ofEpochMilli(7))));

        AgentMessage custom = CodingMessageJson.decode(MAPPER.readTree(
                "{\"role\":\"custom\",\"customType\":\"ext\",\"content\":\"hello\",\"display\":true,\"timestamp\":1}"));
        assertThat(custom).isEqualTo(new SessionMessage.CustomMessage(
                "ext", List.of(new TextContent("hello")), true, null, Instant.ofEpochMilli(1)));

        AgentMessage assistant = CodingMessageJson.decode(MAPPER.readTree("{\"role\":\"assistant\",\"content\":["
                + "{\"type\":\"text\",\"text\":\"a\",\"textSignature\":\"msg_1\"},{\"type\":\"text\",\"text\":\"b\"}],"
                + "\"api\":\"openai-responses\",\"provider\":\"openai\",\"model\":\"m\",\"timestamp\":1}"));
        assertThat(((AssistantMessage) ((LlmMessage) assistant).message()).content()).containsExactly(new TextContent("a", "msg_1"), new TextContent("b"));

        AgentMessage bash = CodingMessageJson.decode(MAPPER.readTree("{\"role\":\"bashExecution\",\"command\":\"ls\","
                + "\"output\":\"\",\"cancelled\":true,\"truncated\":false,\"timestamp\":1}"));
        assertThat(bash).isEqualTo(new CodingMessage.BashExecution(
                "ls", "", null, true, false, null, null, false, Instant.ofEpochMilli(1)));
        assertThat(CodingMessageJson.encode(bash).has("exitCode")).isFalse();
        assertThat(CodingMessageJson.encode(bash).has("excludeFromContext")).isFalse();

        assertThatThrownBy(() -> CodingMessageJson.decode(MAPPER.readTree("{\"role\":\"hookMessage\"}")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CodingMessageJson.decode(MAPPER.readTree("{\"role\":\"assistant\",\"content\":[],"
                + "\"api\":\"nope\",\"provider\":\"p\",\"model\":\"m\"}")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("unknown api");
    }

    @Test
    void convertToLlmTurnsCodingMessagesIntoUserMessages() {
        AppMessage other = () -> "notice";
        var custom = new SessionMessage.CustomMessage("ext", List.of(new TextContent("extra")), true, null, TIME);
        var branch = new SessionMessage.BranchSummary("side quest", "root", TIME);
        var user = AgentMessage.of(UserMessage.of("hi"));

        List<Message> converted = SessionMessage.convertToLlm(List.of(user, custom, other, branch));

        assertThat(converted).hasSize(3);
        assertThat(converted.get(1)).isEqualTo(new UserMessage(List.of(new TextContent("extra")), TIME));
        assertThat(converted.get(2)).isEqualTo(new UserMessage(List.of(new TextContent(
                "The following is a summary of a branch that this conversation came back from:\n\n<summary>\n"
                        + "side quest</summary>")), TIME));
    }

    @Test
    void bashExecutionsReadAsPiWritesThemAndExcludedOnesAreDropped() {
        var ran = new CodingMessage.BashExecution("ls", "a.txt\nb.txt", 0, false, false, null, null, false, TIME);
        var empty = new CodingMessage.BashExecution("true", "", 0, false, false, null, null, false, TIME);
        var failed = new CodingMessage.BashExecution("false", "", 1, false, false, null, null, false, TIME);
        var cancelled = new CodingMessage.BashExecution("sleep 9", "", null, true, false, null, null, false, TIME);
        var cut = new CodingMessage.BashExecution("yes", "y", 0, false, true, "/tmp/out.log", null, false, TIME);
        var lost = new CodingMessage.BashExecution("yes", "y", 0, false, true, null, "disk full", false, TIME);
        var hidden = new CodingMessage.BashExecution("env", "SECRET=1", 0, false, false, null, null, true, TIME);

        List<Message> converted = SessionMessage.convertToLlm(List.of(ran, empty, failed, cancelled, cut, lost, hidden));

        assertThat(converted).extracting(m -> ((TextContent) ((UserMessage) m).content().getFirst()).text())
                .containsExactly(
                        "Ran `ls`\n```\na.txt\nb.txt\n```",
                        "Ran `true`\n(no output)",
                        "Ran `false`\n(no output)\n\nCommand exited with code 1",
                        "Ran `sleep 9`\n(no output)\n\n(command cancelled)",
                        "Ran `yes`\n```\ny\n```\n\n[Output truncated. Full output: /tmp/out.log]",
                        "Ran `yes`\n```\ny\n```\n\n[Output truncated. Could not save the full output: disk full]");
    }
}
