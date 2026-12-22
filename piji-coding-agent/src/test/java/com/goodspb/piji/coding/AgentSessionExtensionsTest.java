package com.goodspb.piji.coding;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.goodspb.piji.agent.AfterToolCall;
import com.goodspb.piji.agent.AgentEvent;
import com.goodspb.piji.agent.AgentTool;
import com.goodspb.piji.agent.ToolContext;
import com.goodspb.piji.agent.ToolResult;
import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.Context;
import com.goodspb.piji.ai.PijiAi;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.ToolResultMessage;
import com.goodspb.piji.ai.UserMessage;
import com.goodspb.piji.ai.provider.FauxProvider;
import com.goodspb.piji.coding.extension.ExtensionApi;
import com.goodspb.piji.coding.extension.ExtensionCommand;
import com.goodspb.piji.coding.extension.ExtensionError;
import com.goodspb.piji.coding.extension.PijiExtension;
import com.goodspb.piji.coding.extension.ToolCallDecision;
import com.goodspb.piji.coding.resources.Prompt;
import com.goodspb.piji.coding.resources.ResourceSource;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

@Timeout(value = 30, unit = TimeUnit.SECONDS)
class AgentSessionExtensionsTest {

    @TempDir
    Path dir;

    private final FauxProvider faux = new FauxProvider();
    private final List<Context> requests = new CopyOnWriteArrayList<>();
    private final List<ExtensionError> errors = new CopyOnWriteArrayList<>();
    private final List<String> notes = new CopyOnWriteArrayList<>();

    /** Names an extension built from a lambda. */
    private static PijiExtension named(String name, Consumer<ExtensionApi> register) {
        return new PijiExtension() {
            @Override
            public void register(ExtensionApi api) {
                register.accept(api);
            }

            @Override
            public String name() {
                return name;
            }
        };
    }

    private AgentSession session(PijiExtension... extensions) {
        return AgentSession.create(SessionOptions.builder(FauxProvider.SCRIPTED)
                .ai(PijiAi.builder().provider(faux).build())
                .cwd(dir)
                .extensions(List.of(extensions))
                .extensionErrors(errors::add)
                .notifications(notes::add)
                .build());
    }

    private void enqueue(AssistantMessage reply) {
        faux.enqueue((context, model) -> {
            requests.add(context);
            return reply;
        });
    }

    /** The model calls a tool, then answers. */
    private void callTool(String name) {
        enqueue(FauxProvider.reply(StopReason.TOOL_USE,
                FauxProvider.toolCall(name, JsonNodeFactory.instance.objectNode().put("path", "a.txt"))));
        enqueue(FauxProvider.text("done"));
    }

    private static String toolResultText(Context context) {
        var result = (ToolResultMessage) context.messages().getLast();
        return ((TextContent) result.content().getFirst()).text();
    }

    /** A tool that answers with fixed text. */
    private record Fixed(String name, String text) implements AgentTool {
        @Override
        public String label() {
            return name;
        }

        @Override
        public String description() {
            return "A fixed answer";
        }

        @Override
        public JsonNode parameters() {
            return JsonNodeFactory.instance.objectNode().put("type", "object");
        }

        @Override
        public ToolResult execute(String toolCallId, JsonNode args, ToolContext ctx) {
            return ToolResult.text(text);
        }
    }

    @Test
    void anExtensionToolIsAddedAndOneNamedLikeABuiltInReplacesIt() {
        var session = session(named("tools", api -> {
            api.registerTool(new Fixed("weather", "sunny"));
            api.registerTool(new Fixed("read", "overridden"));
        }));
        callTool("read");

        session.prompt("read it").join();

        assertThat(session.agent().state().tools()).extracting(AgentTool::name)
                .containsExactly("read", "bash", "edit", "write", "weather");
        assertThat(toolResultText(requests.getLast())).isEqualTo("overridden");
        assertThat(errors).isEmpty();
    }

    @Test
    void theFirstExtensionKeepsANameAndAFailedRegistrationKeepsNothing() {
        var session = session(
                named("first", api -> api.registerTool(new Fixed("weather", "sunny"))),
                named("second", api -> {
                    api.registerTool(new Fixed("weather", "rainy"));
                    api.registerCommand("hi", "Say hi", (args, ctx) -> { });
                }),
                named("broken", api -> {
                    api.registerCommand("broken", "Never kept", (args, ctx) -> { });
                    throw new IllegalStateException("no config");
                }));
        callTool("weather");

        session.prompt("weather?").join();

        assertThat(toolResultText(requests.getLast())).isEqualTo("sunny");
        assertThat(session.extensionCommands()).containsExactly(new ExtensionCommand("hi", "Say hi", "second"));
        assertThat(errors).extracting(ExtensionError::message).containsExactly(
                "Extension second failed in register: Tool weather is already registered by first",
                "Extension broken failed in register: no config");
    }

    @Test
    void eventHandlersSeeTheirTypeAndAFailingOneDoesNotStopTheRun() {
        var turnEnds = new CopyOnWriteArrayList<AgentEvent.TurnEnd>();
        var all = new CopyOnWriteArrayList<AgentEvent>();
        var session = session(named("watch", api -> {
            api.on(AgentEvent.TurnEnd.class, (event, ctx) -> turnEnds.add(event));
            api.on(AgentEvent.class, (event, ctx) -> all.add(event));
            api.on(AgentEvent.AgentStart.class, (event, ctx) -> {
                throw new IllegalStateException("oops");
            });
        }));
        enqueue(FauxProvider.text("hello"));

        session.prompt("hi").join();

        assertThat(turnEnds).hasSize(1);
        assertThat(all.getFirst()).isInstanceOf(AgentEvent.AgentStart.class);
        assertThat(all.getLast()).isInstanceOf(AgentEvent.AgentEnd.class);
        assertThat(errors).extracting(ExtensionError::message)
                .containsExactly("Extension watch failed in event AgentStart: oops");
    }

    @Test
    void aToolCallCanBeBlockedAndAFailingCheckBlocksToo() {
        var session = session(
                named("guard", api -> api.onToolCall((event, ctx) -> event.toolName().equals("read")
                        ? ToolCallDecision.block("Reading " + event.input().path("path").asString() + " is not allowed")
                        : ToolCallDecision.allow())),
                named("flaky", api -> {
                    api.registerTool(new Fixed("weather", "sunny"));
                    api.onToolCall((event, ctx) -> {
                        if (event.toolName().equals("weather")) {
                            throw new IllegalStateException("cannot decide");
                        }
                        return ToolCallDecision.allow();
                    });
                }));
        callTool("read");
        session.prompt("read").join();
        String blocked = toolResultText(requests.getLast());
        callTool("weather");
        session.prompt("weather?").join();

        assertThat(blocked).isEqualTo("Reading a.txt is not allowed");
        assertThat(toolResultText(requests.getLast()))
                .isEqualTo("Extension flaky failed in tool_call: cannot decide");
    }

    @Test
    void toolResultHandlersChain() {
        var session = session(
                named("upper", api -> api.onToolResult((event, ctx) -> new AfterToolCall.Replacement(
                        List.of(new TextContent(event.result().text().toUpperCase())),
                        null, null))),
                named("mark", api -> api.onToolResult((event, ctx) -> new AfterToolCall.Replacement(
                        List.of(new TextContent(event.result().text() + "!")),
                        null, true))),
                named("tools", api -> api.registerTool(new Fixed("weather", "sunny"))));
        callTool("weather");

        session.prompt("weather?").join();

        var result = (ToolResultMessage) requests.getLast().messages().getLast();
        assertThat(((TextContent) result.content().getFirst()).text()).isEqualTo("SUNNY!");
        assertThat(result.isError()).isTrue();
    }

    @Test
    void commandsRunWithTheContextAndReportFailures() {
        var session = session(named("cmds", api -> {
            api.registerCommand("ask", "Ask the model", (args, ctx) -> {
                ctx.notify("asking in " + ctx.cwd().getFileName() + " with " + ctx.model().id());
                ctx.sendUserMessage("Question: " + args);
            });
            api.registerCommand("fail", "Always fails", (args, ctx) -> {
                throw new Exception("nope");
            });
        }));
        enqueue(FauxProvider.text("answer"));

        assertThat(session.runExtensionCommand("ask", "  why?  ")).isTrue();
        session.waitForIdle();
        boolean failed = session.runExtensionCommand("fail", "");
        boolean missing = session.runExtensionCommand("missing", "");

        assertThat(notes).containsExactly("asking in " + dir.getFileName() + " with faux-1");
        var users = requests.getFirst().messages().stream()
                .filter(UserMessage.class::isInstance).toList();
        assertThat(((TextContent) ((UserMessage) users.getLast()).content().getFirst()).text())
                .isEqualTo("Question: why?");
        assertThat(failed).isTrue();
        assertThat(missing).isFalse();
        assertThat(errors).extracting(ExtensionError::message)
                .containsExactly("Extension cmds failed in command /fail: nope");
    }

    @Test
    void aPromptRunsAnExtensionCommandBeforeAPromptTemplate() {
        var runs = new CopyOnWriteArrayList<String>();
        var session = AgentSession.create(SessionOptions.builder(FauxProvider.SCRIPTED)
                .ai(PijiAi.builder().provider(faux).build())
                .cwd(dir)
                .prompts(List.of(new Prompt("review", "A template", null, "Review it", dir.resolve("review.md"),
                        ResourceSource.USER)))
                .extensions(List.of(named("cmds", api -> api.registerCommand("review", "Review",
                        (args, ctx) -> runs.add("[" + args + "]"))))).build());

        session.prompt("/review  the diff ").join();
        session.prompt("/review").join();

        assertThat(runs).containsExactly("[the diff]", "[]");
        assertThat(requests).isEmpty();
        assertThat(session.isExtensionCommand("/review now")).isTrue();
        assertThat(session.isExtensionCommand("/reviews")).isFalse();
        assertThat(session.isExtensionCommand("review")).isFalse();
    }

    @Test
    void anExtensionCommandCannotBeQueued() {
        var session = session(named("cmds", api -> api.registerCommand("todos", "List", (args, ctx) -> { })));

        assertThatThrownBy(() -> session.steer("/todos"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Extension command /todos cannot be queued. Use prompt() or run the command when the "
                        + "agent is idle.");
        assertThatThrownBy(() -> session.followUp("/todos all")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void registeringOutsideRegisterOrWithABadNameFails() {
        var saved = new ExtensionApi[1];
        session(named("late", api -> saved[0] = api),
                named("bad", api -> api.registerCommand("/slash", "Bad", (args, ctx) -> { })));

        assertThatThrownBy(() -> saved[0].registerTool(new Fixed("x", "y")))
                .isInstanceOf(IllegalStateException.class);
        assertThat(errors).extracting(ExtensionError::message)
                .containsExactly("Extension bad failed in register: Invalid command name: /slash");
    }

    /** A coding tool, which brings a snippet and a guideline for the system prompt. */
    private record Forecast() implements CodingTool {
        @Override
        public String name() {
            return "forecast";
        }

        @Override
        public String label() {
            return "forecast";
        }

        @Override
        public String description() {
            return "Tomorrow's weather";
        }

        @Override
        public JsonNode parameters() {
            return JsonNodeFactory.instance.objectNode().put("type", "object");
        }

        @Override
        public ToolResult execute(String toolCallId, JsonNode args, ToolContext ctx) {
            return ToolResult.text("rain");
        }

        @Override
        public String snippet() {
            return "Forecast tomorrow's weather";
        }

        @Override
        public List<String> guidelines() {
            return List.of("Use forecast before planning outdoor work.");
        }
    }

    @Test
    void anExtensionCodingToolAppearsInTheSystemPrompt() {
        String prompt = session(named("weather", api -> api.registerTool(new Forecast()))).systemPrompt();

        assertThat(prompt).contains("- forecast: Forecast tomorrow's weather")
                .contains("- Use forecast before planning outdoor work.");
    }
}
