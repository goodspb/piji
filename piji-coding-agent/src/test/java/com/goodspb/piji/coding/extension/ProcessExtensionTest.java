package com.goodspb.piji.coding.extension;

import static org.assertj.core.api.Assertions.assertThat;

import com.goodspb.piji.agent.AgentEvent;
import com.goodspb.piji.agent.AgentTool;
import com.goodspb.piji.agent.ToolResult;
import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.Context;
import com.goodspb.piji.ai.PijiAi;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.SystemMessage;
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.ToolResultMessage;
import com.goodspb.piji.ai.UserMessage;
import com.goodspb.piji.ai.provider.FauxProvider;
import com.goodspb.piji.coding.AgentSession;
import com.goodspb.piji.coding.SessionOptions;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.node.JsonNodeFactory;

@Timeout(value = 60, unit = TimeUnit.SECONDS)
class ProcessExtensionTest {

    @TempDir
    Path dir;

    private final FauxProvider faux = new FauxProvider();
    private final List<Context> requests = new CopyOnWriteArrayList<>();
    private final List<ExtensionError> errors = new CopyOnWriteArrayList<>();
    private final List<String> notes = new CopyOnWriteArrayList<>();
    private final List<ProcessExtension> started = new CopyOnWriteArrayList<>();

    @AfterEach
    void stopProcesses() {
        started.forEach(ProcessExtension::close);
    }

    private ProcessExtension extension(String mode) throws Exception {
        return extension(mode, ProcessExtension.DEFAULT_INITIALIZE_TIMEOUT);
    }

    private ProcessExtension extension(String mode, Duration timeout) throws Exception {
        var extension = new ProcessExtension(FakeExtensions.config(dir, mode), dir, timeout);
        started.add(extension);
        return extension;
    }

    private AgentSession session(PijiExtension extension) {
        return AgentSession.create(SessionOptions.builder(FauxProvider.SCRIPTED)
                .ai(PijiAi.builder().provider(faux).build())
                .cwd(dir)
                .extensions(List.of(extension))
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

    private void callTool(String name, String text) {
        enqueue(FauxProvider.reply(StopReason.TOOL_USE,
                FauxProvider.toolCall(name, JsonNodeFactory.instance.objectNode().put("text", text))));
        enqueue(FauxProvider.text("done"));
    }

    private ToolResultMessage lastToolResult() {
        return (ToolResultMessage) requests.getLast().messages().getLast();
    }

    private static String text(ToolResultMessage result) {
        return ((TextContent) result.content().getFirst()).text();
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }

    @Test
    void theDeclaredToolsRunInTheProcessAndItsHooksSeeEveryCall() throws Exception {
        var session = session(extension("normal"));
        var updates = new CopyOnWriteArrayList<ToolResult>();
        session.subscribe(event -> {
            if (event instanceof AgentEvent.ToolExecutionUpdate update) {
                updates.add(update.partial());
            }
        });
        callTool("shout", "hi");

        session.prompt("shout").join();

        assertThat(session.agent().state().tools()).extracting(AgentTool::name).contains("shout", "wait");
        var system = (SystemMessage) requests.getFirst().messages().getFirst();
        String systemPrompt = system.content() + String.join("\n", system.sections().values());
        assertThat(systemPrompt).contains("- shout: Upper-case text").contains("Shout only when asked.");
        ToolResultMessage result = lastToolResult();
        assertThat(text(result)).isEqualTo("HI!");
        assertThat(result.details()).isNotNull();
        assertThat(result.details().path("length").asInt()).isEqualTo(2);
        assertThat(updates).extracting(ToolResult::text).containsExactly("...");
        await(() -> notes.contains("events agent_start,agent_end"));

        callTool("shout", "forbidden");
        session.prompt("again").join();

        assertThat(lastToolResult().isError()).isTrue();
        assertThat(text(lastToolResult())).isEqualTo("no forbidden text");
        assertThat(errors).isEmpty();
    }

    @Test
    void commandsRunInTheProcessAndMayUseTheSession() throws Exception {
        var session = session(extension("normal"));
        enqueue(FauxProvider.text("answer"));

        session.prompt("/hello world").join();
        session.prompt("/where").join();
        session.prompt("/ask what is up").join();

        assertThat(session.extensionCommands()).extracting(ExtensionCommand::name)
                .containsExactly("hello", "ask", "where");
        assertThat(notes).contains("hello world", "model " + FauxProvider.SCRIPTED.id() + " idle true");
        assertThat(requests).hasSize(1);
        var question = (UserMessage) requests.getFirst().messages().getLast();
        assertThat(((TextContent) question.content().getFirst()).text()).isEqualTo("what is up");
        assertThat(errors).isEmpty();
    }

    @Test
    void laterSessionsReuseTheProcess() throws Exception {
        ProcessExtension extension = extension("normal");

        session(extension).prompt("/hello one").join();
        session(extension).prompt("/hello two").join();

        assertThat(notes).containsExactly("hello one", "hello two");
        assertThat(errors).isEmpty();
    }

    @Test
    void anAbortStopsWaitingForATool() throws Exception {
        var session = session(extension("normal"));
        session.subscribe(event -> {
            if (event instanceof AgentEvent.ToolExecutionStart) {
                session.abort();
            }
        });
        callTool("wait", "");

        session.prompt("wait").join();

        assertThat(session.state().isStreaming()).isFalse();
    }

    @Test
    void aProcessThatExitsFailsItsToolWithItsLastOutput() throws Exception {
        var session = session(extension("crash"));
        callTool("shout", "hi");

        session.prompt("shout").join();

        ToolResultMessage result = lastToolResult();
        assertThat(result.isError()).isTrue();
        assertThat(text(result)).contains("exited with code 3").contains("boom: shout");
    }

    @Test
    void aProcessThatDoesNotStartProperlyIsSkippedWithAnError() throws Exception {
        session(extension("silent", Duration.ofSeconds(3)));
        session(extension("bad"));
        var broken = new ProcessExtension(new ProcessExtension.Config(List.of(dir.resolve("nope").toString()), dir),
                dir);
        started.add(broken);
        session(broken);
        session(broken);

        assertThat(errors).extracting(ExtensionError::where).containsOnly("register");
        assertThat(errors).extracting(ExtensionError::message).satisfiesExactly(
                silent -> assertThat(silent).contains("No answer to initialize within 3s"),
                bad -> assertThat(bad).contains("tools must be a list"),
                first -> assertThat(first).contains("Cannot start the process"),
                again -> assertThat(again).contains("Cannot start the process"));
    }
}
