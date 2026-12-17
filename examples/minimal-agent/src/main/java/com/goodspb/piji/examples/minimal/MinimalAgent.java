package com.goodspb.piji.examples.minimal;

import com.goodspb.piji.ai.AssistantEvent;
import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.Context;
import com.goodspb.piji.ai.Message;
import com.goodspb.piji.ai.Model;
import com.goodspb.piji.ai.ModelRegistry;
import com.goodspb.piji.ai.PijiAi;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.StreamOptions;
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.Tool;
import com.goodspb.piji.ai.ToolCall;
import com.goodspb.piji.ai.ToolResultMessage;
import com.goodspb.piji.ai.UserMessage;
import com.goodspb.piji.ai.provider.FauxProvider;
import com.goodspb.piji.ai.schema.Schema;
import com.goodspb.piji.ai.schema.SchemaValidator;
import com.goodspb.piji.ai.schema.ValidationError;
import java.io.PrintStream;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The smallest useful agent: send the transcript, run the tool calls the model asks for, send the results
 * back, and stop when the model answers without calling a tool.
 *
 * <p>Run it with {@code ./gradlew :examples:minimal-agent:run} to use a scripted faux model, or pass a model
 * reference and a prompt, such as {@code --args="anthropic/claude-sonnet-5-5 'What is 2.5 + 4?'"}, to use a
 * real one; its API key comes from the environment, such as {@code ANTHROPIC_API_KEY}.
 */
public final class MinimalAgent {

    static final String SYSTEM_PROMPT =
            "You are a helpful assistant. Use the add tool for arithmetic instead of computing in your head.";

    static final String DEFAULT_PROMPT = "What is 2.5 + 4? Use the add tool.";

    static final Tool ADD = new Tool(
            "add",
            "Add two numbers and return the sum.",
            Schema.object()
                    .prop("a", Schema.number().desc("The first number"))
                    .prop("b", Schema.number().desc("The second number"))
                    .required("a", "b")
                    .build());

    /** Stops a model that keeps calling tools forever. */
    private static final int MAX_TURNS = 10;

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private MinimalAgent() {}

    /**
     * Runs the agent once and prints the conversation.
     *
     * @param args an optional model reference such as {@code anthropic/claude-sonnet-5-5}, then an optional
     *     prompt
     */
    public static void main(String[] args) {
        String prompt = args.length > 1 ? args[1] : DEFAULT_PROMPT;
        PijiAi ai;
        Model model;
        if (args.length == 0) {
            ai = PijiAi.builder().builtIns().provider(scriptedFaux()).build();
            model = FauxProvider.SCRIPTED;
        } else {
            ai = PijiAi.defaults();
            model = ModelRegistry.builtIn()
                    .find(args[0])
                    .orElseThrow(() -> new IllegalArgumentException("Unknown model: " + args[0]));
        }
        List<Message> transcript = run(ai, model, prompt, System.out);
        boolean failed = transcript.getLast() instanceof AssistantMessage last && isFailure(last);
        System.exit(failed ? 1 : 0);
    }

    /**
     * Runs the loop until the model answers without calling a tool.
     *
     * @param ai the client
     * @param model the model to call
     * @param prompt the user's request
     * @param out where to print the conversation
     * @return the whole transcript, starting with the user message
     */
    static List<Message> run(PijiAi ai, Model model, String prompt, PrintStream out) {
        List<Message> messages = new ArrayList<>();
        messages.add(UserMessage.of(prompt));
        out.println("user: " + prompt);

        for (int turn = 0; turn < MAX_TURNS; turn++) {
            AssistantMessage reply = streamReply(ai, model, messages, out);
            messages.add(reply);
            if (isFailure(reply)) {
                out.println("error: " + reply.errorMessage());
                return messages;
            }
            if (reply.toolCalls().isEmpty()) {
                return messages;
            }
            // Tools run one after another, in the order the model asked for them.
            for (ToolCall call : reply.toolCalls()) {
                ToolResultMessage result = execute(call);
                out.println("tool " + call.name() + call.arguments() + " -> " + text(result));
                messages.add(result);
            }
        }
        out.println("error: stopped after " + MAX_TURNS + " turns");
        return messages;
    }

    private static AssistantMessage streamReply(PijiAi ai, Model model, List<Message> messages, PrintStream out) {
        Context context = Context.of(SYSTEM_PROMPT, List.of(ADD), messages);
        boolean printing = false;
        try (var stream = ai.stream(model, context, StreamOptions.defaults())) {
            for (AssistantEvent event : stream) {
                if (event instanceof AssistantEvent.TextDelta delta) {
                    if (!printing) {
                        out.print("assistant: ");
                        printing = true;
                    }
                    out.print(delta.delta());
                }
            }
            if (printing) {
                out.println();
            }
            return stream.result();
        }
    }

    private static boolean isFailure(AssistantMessage message) {
        return message.stopReason() == StopReason.ERROR || message.stopReason() == StopReason.ABORTED;
    }

    /** Checks the arguments against the tool's schema, then runs it; problems go back to the model. */
    static ToolResultMessage execute(ToolCall call) {
        if (!call.name().equals(ADD.name())) {
            return result(call, "Unknown tool: " + call.name(), true);
        }
        if (call.argumentsError() != null) {
            return result(call, "Invalid arguments for tool \"" + call.name() + "\": " + call.argumentsError(), true);
        }
        var validation = SchemaValidator.parse(ADD.parameters(), call.arguments());
        if (!validation.ok()) {
            String errors = validation.errors().stream()
                    .map(ValidationError::toString)
                    .collect(Collectors.joining("\n  - ", "\n  - ", ""));
            return result(call, "Validation failed for tool \"" + call.name() + "\":" + errors, true);
        }
        JsonNode arguments = validation.value();
        BigDecimal sum = arguments.get("a").decimalValue().add(arguments.get("b").decimalValue());
        return result(call, sum.stripTrailingZeros().toPlainString(), false);
    }

    private static ToolResultMessage result(ToolCall call, String text, boolean isError) {
        return new ToolResultMessage(
                call.id(), call.name(), List.of(new TextContent(text)), null, isError, Instant.now());
    }

    private static String text(ToolResultMessage result) {
        return result.content().stream()
                .map(block -> block instanceof TextContent t ? t.text() : "[image]")
                .collect(Collectors.joining("\n"));
    }

    /** A faux model that calls the tool once, then answers with the tool's result. */
    static FauxProvider scriptedFaux() {
        var arguments = JSON.createObjectNode().put("a", 2.5).put("b", 4);
        return new FauxProvider().enqueue(
                (context, model) -> FauxProvider.reply(
                        StopReason.TOOL_USE, FauxProvider.toolCall(ADD.name(), arguments)),
                (context, model) -> FauxProvider.text("2.5 + 4 = " + lastToolResult(context) + "."));
    }

    private static String lastToolResult(Context context) {
        for (Message message : context.messages().reversed()) {
            if (message instanceof ToolResultMessage result) {
                return text(result);
            }
        }
        return "?";
    }
}
