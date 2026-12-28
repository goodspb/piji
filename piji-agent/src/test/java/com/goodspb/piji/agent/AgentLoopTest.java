package com.goodspb.piji.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.CancellationToken;
import com.goodspb.piji.ai.Context;
import com.goodspb.piji.ai.Message;
import com.goodspb.piji.ai.PijiAi;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.SystemMessage;
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.ThinkingLevel;
import com.goodspb.piji.ai.ToolCall;
import com.goodspb.piji.ai.ToolResultMessage;
import com.goodspb.piji.ai.UserMessage;
import com.goodspb.piji.ai.provider.FauxProvider;
import com.goodspb.piji.ai.schema.Schema;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

class AgentLoopTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final FauxProvider faux = new FauxProvider();
    private final List<AgentEvent> events = new CopyOnWriteArrayList<>();
    private final CancellationToken cancel = CancellationToken.create();
    private final AtomicInteger executions = new AtomicInteger();

    /** A tool whose behavior is a lambda. */
    record FnTool(String name, String description, Body body) implements AgentTool {
        FnTool(String name, Body body) {
            this(name, "Test tool " + name + ".", body);
        }

        interface Body {
            ToolResult run(JsonNode args, ToolContext ctx) throws Exception;
        }

        @Override
        public String label() {
            return name;
        }

        @Override
        public JsonNode parameters() {
            return Schema.object().prop("text", Schema.string()).required("text").build();
        }

        @Override
        public ToolResult execute(String toolCallId, JsonNode args, ToolContext ctx) throws Exception {
            return body.run(args, ctx);
        }
    }

    private final FnTool echo = new FnTool("echo", (args, ctx) -> {
        executions.incrementAndGet();
        return ToolResult.text("echo: " + args.get("text").asString());
    });

    private AgentOptions.Builder options(AgentTool... tools) {
        return AgentOptions.builder(FauxProvider.SCRIPTED)
                .ai(PijiAi.builder().provider(faux).build())
                .tools(List.of(tools));
    }

    private List<AgentMessage> run(AgentOptions options, LoopQueues queues, String prompt) {
        var loop = new AgentLoop(options, queues, cancel, events::add);
        var context = new AgentContext(List.of(), options.tools());
        return loop.run(List.of(user(prompt)), context);
    }

    private List<AgentMessage> run(AgentOptions options, String prompt) {
        return run(options, LoopQueues.NONE, prompt);
    }

    private static AgentMessage user(String text) {
        return AgentMessage.of(UserMessage.of(text));
    }

    private static ObjectNode args(String text) {
        return JSON.createObjectNode().put("text", text);
    }

    private static AssistantMessage callTools(ToolCall... calls) {
        return FauxProvider.reply(StopReason.TOOL_USE, calls);
    }

    private static List<Message> llm(List<AgentMessage> messages) {
        return AgentMessage.llmMessages(messages);
    }

    private static String text(ToolResultMessage result) {
        return ((TextContent) result.content().getFirst()).text();
    }

    private static List<ToolResultMessage> toolResults(List<AgentMessage> messages) {
        return llm(messages).stream()
                .filter(ToolResultMessage.class::isInstance)
                .map(ToolResultMessage.class::cast)
                .toList();
    }

    private static @Nullable String lastToolResult(Context context) {
        String found = null;
        for (Message message : context.messages()) {
            if (message instanceof ToolResultMessage result) {
                found = text(result);
            }
        }
        return found;
    }

    private List<String> eventNames() {
        return events.stream()
                .filter(e -> !(e instanceof AgentEvent.MessageUpdate))
                .map(e -> e.getClass().getSimpleName())
                .toList();
    }

    @Test
    void textOnlyRunEmitsEventsInOrder() {
        faux.enqueue(FauxProvider.text("hello there"));

        List<AgentMessage> added = run(options().build(), "hi");

        assertThat(eventNames()).containsExactly(
                "AgentStart", "TurnStart", "MessageStart", "MessageEnd", "MessageStart", "MessageEnd", "TurnEnd",
                "AgentEnd");
        assertThat(events).anyMatch(AgentEvent.MessageUpdate.class::isInstance);
        assertThat(llm(added)).hasSize(2);
        assertThat(((AssistantMessage) llm(added).get(1)).text()).isEqualTo("hello there");
        assertThat(((AgentEvent.AgentEnd) events.getLast()).newMessages()).isEqualTo(added);
    }

    @Test
    void runsToolCallsAndFeedsTheResultsBack() {
        faux.enqueue(
                (context, model) -> callTools(FauxProvider.toolCall("echo", args("ping"))),
                (context, model) -> FauxProvider.text("got " + lastToolResult(context)));

        List<AgentMessage> added = run(options(echo).build(), "go");

        List<Message> messages = llm(added);
        assertThat(messages).hasSize(5);
        var declaration = (SystemMessage) messages.get(0);
        assertThat(declaration.toolsAdded()).extracting(t -> t.name()).containsExactly("echo");
        assertThat(messages.get(1)).isInstanceOf(UserMessage.class);
        assertThat(text((ToolResultMessage) messages.get(3))).isEqualTo("echo: ping");
        assertThat(((AssistantMessage) messages.get(4)).text()).isEqualTo("got echo: ping");
        assertThat(eventNames()).containsSubsequence(
                "TurnStart", "ToolExecutionStart", "ToolExecutionEnd", "MessageStart", "MessageEnd", "TurnEnd",
                "TurnStart", "MessageStart", "MessageEnd", "TurnEnd", "AgentEnd");
    }

    @Test
    void declaresToolsOnlyWhenTheyChange() {
        var declared = new SystemMessage("", new java.util.LinkedHashMap<>(), List.of(echo.definition()), List.of(),
                java.time.Instant.now());
        List<AgentMessage> transcript = List.of(AgentMessage.of(declared));
        List<AgentMessage> pending = List.of(user("hi"));

        assertThat(ToolDeclarations.declare(transcript, List.of(echo), pending)).isSameAs(pending);

        List<AgentMessage> removal = ToolDeclarations.declare(transcript, List.of(), pending);
        assertThat(((SystemMessage) llm(removal).getFirst()).toolsRemoved()).containsExactly("echo");

        var changed = new FnTool("echo", "Changed.", echo.body());
        var update = (SystemMessage) llm(ToolDeclarations.declare(transcript, List.of(changed), pending)).getFirst();
        assertThat(update.toolsRemoved()).containsExactly("echo");
        assertThat(update.toolsAdded()).extracting(t -> t.description()).containsExactly("Changed.");
    }

    @Test
    void mergesToolChangesIntoAPendingSystemMessage() {
        List<AgentMessage> pending = List.of(user("hi"), AgentMessage.of(SystemMessage.of("Be brief.")));

        List<Message> result = llm(ToolDeclarations.declare(List.of(), List.of(echo), pending));

        assertThat(result).hasSize(2);
        var system = (SystemMessage) result.get(1);
        assertThat(system.content()).isEqualTo("Be brief.");
        assertThat(system.toolsAdded()).extracting(t -> t.name()).containsExactly("echo");
    }

    @Test
    void invalidCallsGetErrorResults() {
        faux.enqueue(
                (context, model) -> callTools(
                        FauxProvider.toolCall("nope", args("x")),
                        FauxProvider.toolCall("echo", JSON.createObjectNode())),
                (context, model) -> FauxProvider.text("done"));

        List<ToolResultMessage> results = toolResults(run(options(echo).build(), "go"));

        assertThat(results).allMatch(ToolResultMessage::isError);
        assertThat(text(results.get(0))).isEqualTo("Tool nope not found");
        assertThat(text(results.get(1)))
                .startsWith("Validation failed for tool \"echo\":\n  - /text: ")
                .contains("\n\nReceived arguments:\n{ }");
        assertThat(executions).hasValue(0);
    }

    @Test
    void toolsCanRepairArgumentsBeforeTheyAreChecked() {
        var lenient = new AgentTool() {
            @Override
            public String name() {
                return "echo";
            }

            @Override
            public String label() {
                return "echo";
            }

            @Override
            public String description() {
                return "Echoes.";
            }

            @Override
            public JsonNode parameters() {
                return echo.parameters();
            }

            @Override
            public JsonNode prepareArguments(JsonNode args) {
                return args.has("message") ? args(args.get("message").asString()) : args;
            }

            @Override
            public ToolResult execute(String toolCallId, JsonNode args, ToolContext ctx) {
                return ToolResult.text(args.toString());
            }
        };
        ObjectNode sent = JSON.createObjectNode().put("message", "hi");
        faux.enqueue(
                (context, model) -> callTools(FauxProvider.toolCall("echo", sent),
                        FauxProvider.toolCall("echo", JSON.createObjectNode().put("other", "hi"))),
                (context, model) -> FauxProvider.text("done"));

        List<ToolResultMessage> results = toolResults(run(options(lenient).build(), "go"));

        assertThat(text(results.get(0))).isEqualTo("{\"text\":\"hi\"}");
        assertThat(text(results.get(1))).startsWith("Validation failed for tool \"echo\"").contains("\"other\"");
        assertThat(sent.has("message")).isTrue();
    }

    @Test
    void unparsableArgumentsGetTheParseError() {
        var call = new ToolCall("c1", "echo", JSON.createObjectNode(), "Unexpected end of input");
        var runner = new ToolRunner(options(echo).build(), cancel, events::add);

        List<ToolResultMessage> results = runner.runAll(
                callTools(call), List.of(echo), () -> new AgentContext(List.of(), List.of(echo)));

        assertThat(results).singleElement().satisfies(result -> {
            assertThat(result.isError()).isTrue();
            assertThat(text(result)).isEqualTo("Invalid arguments for tool \"echo\": Unexpected end of input");
        });
        assertThat(executions).hasValue(0);
    }

    @Test
    void truncatedResponsesDoNotRunTheirToolCalls() {
        faux.enqueue(
                (context, model) -> FauxProvider.reply(StopReason.LENGTH, FauxProvider.toolCall("echo", args("a"))),
                (context, model) -> FauxProvider.text("retry later"));

        List<ToolResultMessage> results = toolResults(run(options(echo).build(), "go"));

        assertThat(executions).hasValue(0);
        assertThat(results).singleElement().satisfies(result -> {
            assertThat(result.isError()).isTrue();
            assertThat(text(result)).contains("hit the output token limit");
        });
    }

    @Test
    void hooksCanBlockAndReplaceResults() {
        faux.enqueue(
                (context, model) -> callTools(
                        FauxProvider.toolCall("echo", args("secret")), FauxProvider.toolCall("echo", args("ok"))),
                (context, model) -> FauxProvider.text("done"));
        AgentOptions options = options(echo)
                .beforeToolCall(call -> call.args().get("text").asString().equals("secret")
                        ? new BeforeToolCall.Decision.Block("Not allowed")
                        : BeforeToolCall.Decision.ALLOW)
                .afterToolCall(call -> new AfterToolCall.Replacement(
                        List.of(new TextContent("replaced")), JSON.createObjectNode().put("n", 1), null))
                .build();

        List<ToolResultMessage> results = toolResults(run(options, "go"));

        assertThat(text(results.get(0))).isEqualTo("Not allowed");
        assertThat(results.get(0).isError()).isTrue();
        assertThat(text(results.get(1))).isEqualTo("replaced");
        assertThat(results.get(1).isError()).isFalse();
        assertThat(results.get(1).details()).isNotNull();
        assertThat(executions).hasValue(1);
    }

    @Test
    void toolExceptionsAndHookExceptionsBecomeErrorResults() {
        var broken = new FnTool("broken", (args, ctx) -> {
            throw new IllegalStateException("disk full");
        });
        faux.enqueue(
                (context, model) -> callTools(
                        FauxProvider.toolCall("broken", args("x")), FauxProvider.toolCall("echo", args("y"))),
                (context, model) -> FauxProvider.text("done"));
        AgentOptions options = options(broken, echo)
                .beforeToolCall(call -> {
                    if (call.toolCall().name().equals("echo")) {
                        throw new IllegalArgumentException("hook bug");
                    }
                    return BeforeToolCall.Decision.ALLOW;
                })
                .build();

        List<ToolResultMessage> results = toolResults(run(options, "go"));

        assertThat(results).extracting(AgentLoopTest::text).containsExactly("disk full", "hook bug");
        assertThat(results).allMatch(ToolResultMessage::isError);
    }

    @Test
    void failedResponsesEndTheRun() {
        faux.enqueue(FauxProvider.failure(StopReason.ERROR, "overloaded", FauxProvider.toolCall("echo", args("a"))));

        List<AgentMessage> added = run(options(echo).build(), "go");

        var last = (AssistantMessage) llm(added).getLast();
        assertThat(last.stopReason()).isEqualTo(StopReason.ERROR);
        assertThat(last.errorMessage()).isEqualTo("overloaded");
        assertThat(executions).hasValue(0);
        assertThat(eventNames()).endsWith("TurnEnd", "AgentEnd");
    }

    @Test
    void loopExceptionsBecomeAnErrorMessage() {
        faux.enqueue(
                (context, model) -> callTools(FauxProvider.toolCall("echo", args("a"))),
                (context, model) -> FauxProvider.text("unreachable"));
        AgentOptions options = options(echo)
                .prepareNextTurn(turn -> {
                    throw new IllegalStateException("compaction failed");
                })
                .build();

        List<AgentMessage> added = run(options, "go");

        var last = (AssistantMessage) llm(added).getLast();
        assertThat(last.stopReason()).isEqualTo(StopReason.ERROR);
        assertThat(last.errorMessage()).isEqualTo("compaction failed");
        assertThat(faux.callCount()).isEqualTo(1);
        assertThat(eventNames()).endsWith("MessageStart", "MessageEnd", "TurnEnd", "AgentEnd");
    }

    @Test
    void steeringWaitsForTheToolBatchAndFollowUpsExtendTheRun() {
        Deque<List<AgentMessage>> steering = new ArrayDeque<>(List.of(List.of(), List.of(user("steer"))));
        Deque<List<AgentMessage>> followUps = new ArrayDeque<>(List.of(List.of(user("follow"))));
        var queues = new LoopQueues() {
            @Override
            public List<AgentMessage> takeSteering() {
                return steering.isEmpty() ? List.of() : steering.poll();
            }

            @Override
            public List<AgentMessage> takeFollowUps() {
                return followUps.isEmpty() ? List.of() : followUps.poll();
            }
        };
        faux.enqueue(
                (context, model) -> callTools(
                        FauxProvider.toolCall("echo", args("1")), FauxProvider.toolCall("echo", args("2"))),
                (context, model) -> FauxProvider.text("after steer"),
                (context, model) -> FauxProvider.text("after follow"));

        List<Message> messages = llm(run(options(echo).build(), queues, "go"));

        assertThat(messages.stream().map(m -> m.getClass().getSimpleName()).toList()).containsExactly(
                "SystemMessage", "UserMessage", "AssistantMessage", "ToolResultMessage", "ToolResultMessage",
                "UserMessage", "AssistantMessage", "UserMessage", "AssistantMessage");
        assertThat(((UserMessage) messages.get(5)).content()).containsExactly(new TextContent("steer"));
        assertThat(((UserMessage) messages.get(7)).content()).containsExactly(new TextContent("follow"));
    }

    @Test
    void abortGivesEveryRemainingCallAResultAndStops() {
        var aborting = new FnTool("abort", (args, ctx) -> {
            ctx.cancel().cancel();
            return ToolResult.text("cancelled the run");
        });
        faux.enqueue(
                (context, model) -> callTools(
                        FauxProvider.toolCall("abort", args("x")), FauxProvider.toolCall("echo", args("y"))),
                (context, model) -> FauxProvider.text("unreachable"));

        List<AgentMessage> added = run(options(aborting, echo).build(), "go");

        List<ToolResultMessage> results = toolResults(added);
        assertThat(results).extracting(AgentLoopTest::text).containsExactly("cancelled the run", "Operation aborted");
        assertThat(executions).hasValue(0);
        assertThat(((AssistantMessage) llm(added).getLast()).stopReason()).isEqualTo(StopReason.ABORTED);
        assertThat(faux.callCount()).isEqualTo(1);
    }

    @Test
    void prepareNextTurnCanSwitchTheModelAndAppendMessages() {
        var seenModels = new ArrayList<String>();
        faux.enqueue(
                (context, model) -> {
                    seenModels.add(model.id());
                    return callTools(FauxProvider.toolCall("echo", args("a")));
                },
                (context, model) -> {
                    seenModels.add(model.id());
                    return FauxProvider.text("done");
                });
        AgentOptions options = options(echo)
                .prepareNextTurn(turn -> new PrepareNextTurn.Update(
                        null, List.of(user("note")), FauxProvider.ECHO, ThinkingLevel.HIGH))
                .build();

        List<Message> messages = llm(run(options, "go"));

        assertThat(seenModels).containsExactly("faux-1", "echo");
        assertThat(((UserMessage) messages.get(4)).content()).containsExactly(new TextContent("note"));
    }

    @Test
    void toolUpdatesAreEmittedWhileTheToolRuns() {
        var leaked = new ArrayList<ToolContext>();
        var streaming = new FnTool("stream", (args, ctx) -> {
            ctx.update(ToolResult.text("half"));
            leaked.add(ctx);
            return ToolResult.text("full");
        });
        faux.enqueue(
                (context, model) -> callTools(FauxProvider.toolCall("stream", args("x"))),
                (context, model) -> FauxProvider.text("done"));

        run(options(streaming).build(), "go");
        leaked.getFirst().update(ToolResult.text("late"));

        assertThat(events.stream().filter(AgentEvent.ToolExecutionUpdate.class::isInstance).toList())
                .singleElement()
                .satisfies(e -> assertThat(((AgentEvent.ToolExecutionUpdate) e).partial().content())
                        .containsExactly(new TextContent("half")));
    }

    @Test
    void continueRunRejectsATranscriptEndingWithTheAssistant() {
        var loop = new AgentLoop(options().build(), LoopQueues.NONE, cancel, events::add);
        var ended = new AgentContext(List.of(user("hi"), AgentMessage.of(FauxProvider.text("hello"))), List.of());

        assertThatThrownBy(() -> loop.continueRun(ended)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> loop.continueRun(new AgentContext(List.of(), List.of())))
                .isInstanceOf(IllegalStateException.class);
        assertThat(events).isEmpty();
    }

    @Test
    void continueRunAnswersAWaitingUserMessage() {
        faux.enqueue(FauxProvider.text("answer"));
        var loop = new AgentLoop(options().build(), LoopQueues.NONE, cancel, events::add);

        List<AgentMessage> added = loop.continueRun(new AgentContext(List.of(user("question")), List.of()));

        assertThat(llm(added)).singleElement().isInstanceOf(AssistantMessage.class);
    }
}
