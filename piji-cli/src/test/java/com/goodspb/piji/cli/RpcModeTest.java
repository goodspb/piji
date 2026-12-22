package com.goodspb.piji.cli;

import static org.assertj.core.api.Assertions.assertThat;

import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.Context;
import com.goodspb.piji.ai.PijiAi;
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.UserMessage;
import com.goodspb.piji.ai.provider.FauxProvider;
import com.goodspb.piji.coding.AgentSession;
import com.goodspb.piji.coding.SessionOptions;
import com.goodspb.piji.coding.session.SessionManager;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Timeout(10)
class RpcModeTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @TempDir
    Path cwd;

    private final FauxProvider faux = new FauxProvider();
    private final List<Context> requests = new CopyOnWriteArrayList<>();
    private final BlockingQueue<JsonNode> records = new LinkedBlockingQueue<>();
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();
    private PipedOutputStream commands;
    private CompletableFuture<Integer> exit;

    @BeforeEach
    void setUp() throws Exception {
        commands = new PipedOutputStream();
        var stdin = new PipedInputStream(commands, 1 << 16);
        var extensionOutput = new ExtensionOutput(new PrintStream(err, true, StandardCharsets.UTF_8));
        InteractiveMode.SessionFactory factory = manager -> AgentSession.create(
                SessionOptions.builder(FauxProvider.SCRIPTED)
                        .ai(PijiAi.builder().provider(faux).build())
                        .cwd(cwd)
                        .sessionManager(manager)
                        .extensions(List.of(api -> {
                            api.registerCommand("hello", "Say hello", (args, ctx) -> ctx.notify("hello " + args));
                            api.registerCommand("boom", "Fail", (args, ctx) -> {
                                throw new IllegalStateException("broken");
                            });
                        }))
                        .extensionErrors(extensionOutput::error)
                        .notifications(extensionOutput::notify)
                        .build());
        var mode = new RpcMode(factory.create(SessionManager.inMemory(cwd)), factory,
                List.of(FauxProvider.SCRIPTED, FauxProvider.ECHO), cwd.resolve("sessions"), stdin,
                new PrintStream(new LineSink(), true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8), extensionOutput);
        exit = CompletableFuture.supplyAsync(mode::run, runnable -> Thread.ofVirtual().start(runnable));
    }

    @AfterEach
    void tearDown() throws IOException {
        commands.close();
    }

    /** Collects stdout and hands each complete line to the test as JSON. */
    private final class LineSink extends OutputStream {
        private final ByteArrayOutputStream line = new ByteArrayOutputStream();

        @Override
        public synchronized void write(int b) {
            if (b == '\n') {
                records.add(JSON.readTree(line.toString(StandardCharsets.UTF_8)));
                line.reset();
            } else {
                line.write(b);
            }
        }
    }

    private void send(String command) throws IOException {
        commands.write((command + "\n").getBytes(StandardCharsets.UTF_8));
        commands.flush();
    }

    /** Waits for the next record that matches, skipping the others. */
    private JsonNode next(Predicate<JsonNode> matches) throws InterruptedException {
        while (true) {
            JsonNode record = records.poll(5, TimeUnit.SECONDS);
            assertThat(record).as("a matching record").isNotNull();
            if (matches.test(record)) {
                return record;
            }
        }
    }

    private JsonNode response(String command) throws InterruptedException {
        return next(r -> r.path("type").asString().equals("response") && r.path("command").asString().equals(command));
    }

    private JsonNode event(String type) throws InterruptedException {
        return next(r -> r.path("type").asString().equals(type));
    }

    private void enqueue(AssistantMessage reply) {
        faux.enqueue((context, model) -> {
            requests.add(context);
            return reply;
        });
    }

    /** Queues a reply that waits for the latch, so the run stays active. */
    private CountDownLatch enqueueHeld(AssistantMessage reply) {
        var release = new CountDownLatch(1);
        faux.enqueue((context, model) -> {
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return reply;
        });
        return release;
    }

    @Test
    void aPromptStartsARunAndStreamsItsEvents() throws Exception {
        enqueue(FauxProvider.text("Hello back"));

        send("{\"id\":\"req-1\",\"type\":\"prompt\",\"message\":\"Hello\"}");

        assertThat(response("prompt")).isEqualTo(JSON.readTree("""
                {"id":"req-1","type":"response","command":"prompt","success":true,
                 "data":{"disposition":"started"}}"""));
        JsonNode end = event("agent_end");
        assertThat(end.at("/messages/1/content/0/text").asString()).isEqualTo("Hello back");
    }

    @Test
    void stateAndMessagesDescribeTheSession() throws Exception {
        enqueue(FauxProvider.text("Hi"));
        send("{\"type\":\"prompt\",\"message\":\"Hello\"}");
        event("agent_end");

        // agent_end reaches listeners before the run ends, so the state may still say streaming for a moment.
        JsonNode state;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        do {
            send("{\"id\":\"s\",\"type\":\"get_state\"}");
            state = response("get_state").path("data");
        } while (state.path("isStreaming").asBoolean() && System.nanoTime() < deadline);
        send("{\"type\":\"get_messages\"}");
        JsonNode messages = response("get_messages").at("/data/messages");

        assertThat(state.at("/model/id").asString()).isEqualTo(FauxProvider.SCRIPTED.id());
        assertThat(state.at("/model/provider").asString()).isEqualTo(FauxProvider.SCRIPTED.provider());
        assertThat(state.path("isStreaming").asBoolean()).isFalse();
        assertThat(state.path("sessionId").asString()).isNotEmpty();
        assertThat(state.has("sessionFile")).isFalse();
        assertThat(state.path("messageCount").asInt()).isEqualTo(messages.size());
        assertThat(messages.get(messages.size() - 1).at("/content/0/text").asString()).isEqualTo("Hi");
    }

    @Test
    void aPromptDuringARunMustSayHowToQueue() throws Exception {
        CountDownLatch release = enqueueHeld(FauxProvider.text("first"));
        enqueue(FauxProvider.text("second"));
        send("{\"type\":\"prompt\",\"message\":\"one\"}");
        response("prompt");
        event("message_start");

        send("{\"id\":\"2\",\"type\":\"prompt\",\"message\":\"two\"}");
        JsonNode busy = response("prompt");
        send("{\"id\":\"3\",\"type\":\"prompt\",\"message\":\"two\",\"streamingBehavior\":\"followUp\"}");
        JsonNode queued = response("prompt");
        send("{\"type\":\"get_state\"}");
        JsonNode state = response("get_state").path("data");
        release.countDown();
        event("agent_end");

        assertThat(busy.path("success").asBoolean()).isFalse();
        assertThat(busy.path("error").asString()).isEqualTo(RpcMode.BUSY);
        assertThat(queued.at("/data/disposition").asString()).isEqualTo("queued");
        assertThat(state.path("isStreaming").asBoolean()).isTrue();
        assertThat(state.path("pendingMessageCount").asInt()).isEqualTo(1);
    }

    @Test
    void abortStopsTheRun() throws Exception {
        CountDownLatch release = enqueueHeld(FauxProvider.text("too late"));
        send("{\"type\":\"prompt\",\"message\":\"one\"}");
        response("prompt");
        event("message_start");

        send("{\"id\":\"a\",\"type\":\"abort\"}");
        release.countDown();

        assertThat(response("abort").path("success").asBoolean()).isTrue();
        send("{\"type\":\"get_state\"}");
        assertThat(response("get_state").at("/data/isStreaming").asBoolean()).isFalse();
    }

    @Test
    void modelsAndThinkingLevelsCanBeChanged() throws Exception {
        send("{\"type\":\"set_model\",\"provider\":\"faux\",\"modelId\":\"echo\"}");
        JsonNode set = response("set_model");
        send("{\"type\":\"set_model\",\"provider\":\"faux\",\"modelId\":\"gone\"}");
        JsonNode missing = response("set_model");
        send("{\"type\":\"set_thinking_level\",\"level\":\"huge\"}");
        JsonNode invalid = response("set_thinking_level");
        send("{\"type\":\"get_state\"}");
        JsonNode state = response("get_state").path("data");

        assertThat(set.at("/data/id").asString()).isEqualTo("echo");
        assertThat(missing.path("error").asString()).isEqualTo("Model not found: faux/gone");
        assertThat(invalid.path("error").asString()).isEqualTo("Invalid thinking level: huge");
        assertThat(state.at("/model/id").asString()).isEqualTo("echo");
    }

    @Test
    void aNewSessionStartsEmpty() throws Exception {
        enqueue(FauxProvider.text("Hi"));
        send("{\"type\":\"prompt\",\"message\":\"Hello\"}");
        event("agent_end");
        send("{\"type\":\"get_state\"}");
        JsonNode old = response("get_state").path("data");
        String before = old.path("sessionId").asString();
        assertThat(old.path("messageCount").asInt()).isEqualTo(3);

        send("{\"id\":\"n\",\"type\":\"new_session\"}");
        JsonNode created = response("new_session");
        send("{\"type\":\"get_state\"}");
        JsonNode state = response("get_state").path("data");

        assertThat(created.at("/data/cancelled").asBoolean(true)).isFalse();
        assertThat(state.path("sessionId").asString()).isNotEqualTo(before);
        // Only the system prompt is left.
        assertThat(state.path("messageCount").asInt()).isEqualTo(1);
    }

    @Test
    void compactingAnEmptySessionFails() throws Exception {
        send("{\"id\":\"c\",\"type\":\"compact\"}");

        JsonNode response = response("compact");
        assertThat(response.path("id").asString()).isEqualTo("c");
        assertThat(response.path("success").asBoolean()).isFalse();
    }

    @Test
    void badInputGetsAnErrorResponse() throws Exception {
        send("not json");
        JsonNode parse = response("parse");
        send("{\"id\":\"u\",\"type\":\"nope\"}");
        JsonNode unknown = response("nope");
        send("{\"type\":\"prompt\"}");
        JsonNode missing = response("prompt");

        assertThat(parse.has("id")).isFalse();
        assertThat(parse.path("success").asBoolean()).isFalse();
        assertThat(parse.path("error").asString()).startsWith("Failed to parse command: ");
        assertThat(unknown.path("error").asString()).isEqualTo("Unknown command: nope");
        assertThat(missing.path("error").asString()).isEqualTo("Missing string field: message");
    }

    @Test
    void closingStdinWaitsForTheRun() throws Exception {
        CountDownLatch release = enqueueHeld(FauxProvider.text("done"));
        send("{\"type\":\"prompt\",\"message\":\"one\"}");
        response("prompt");
        commands.close();

        Thread.sleep(100);
        assertThat(exit).isNotDone();
        release.countDown();

        assertThat(exit.get(5, TimeUnit.SECONDS)).isZero();
        event("agent_end");
    }

    @Test
    void bashStreamsItsOutputAndTheModelSeesItNextTime() throws Exception {
        send("{\"id\":\"b\",\"type\":\"bash\",\"command\":\"echo hello\"}");
        JsonNode update = event("bash_execution_update");
        JsonNode result = response("bash");
        enqueue(FauxProvider.text("ok"));
        send("{\"type\":\"prompt\",\"message\":\"and?\"}");
        event("agent_end");

        assertThat(update.path("id").asString()).isEqualTo("b");
        assertThat(update.path("delta").asString()).isEqualTo("hello\n");
        assertThat(result.path("id").asString()).isEqualTo("b");
        assertThat(result.path("data").toString())
                .isEqualTo("{\"output\":\"hello\\n\",\"exitCode\":0,\"cancelled\":false,\"truncated\":false}");
        var users = requests.getFirst().messages().stream().filter(UserMessage.class::isInstance).toList();
        assertThat(((TextContent) ((UserMessage) users.getFirst()).content().getFirst()).text())
                .isEqualTo("Ran `echo hello`\n```\nhello\n\n```");
    }

    @Test
    void abortBashCancelsTheCommand() throws Exception {
        send("{\"type\":\"bash\",\"command\":\"echo begun; sleep 30\",\"excludeFromContext\":true}");
        JsonNode update = event("bash_execution_update");
        send("{\"id\":\"a\",\"type\":\"abort_bash\"}");
        JsonNode aborted = response("abort_bash");
        JsonNode result = response("bash");
        send("{\"type\":\"get_messages\"}");
        JsonNode recorded = response("get_messages").at("/data/messages").get(1);

        assertThat(update.has("id")).isFalse();
        assertThat(aborted.path("success").asBoolean()).isTrue();
        assertThat(result.path("data").toString())
                .isEqualTo("{\"output\":\"begun\\n\",\"cancelled\":true,\"truncated\":false}");
        assertThat(recorded.path("role").asString()).isEqualTo("bashExecution");
        assertThat(recorded.path("excludeFromContext").asBoolean()).isTrue();
    }

    @Test
    void extensionCommandsAreListedAndRunFromPrompts() throws Exception {
        send("{\"id\":\"c\",\"type\":\"get_commands\"}");
        JsonNode listed = response("get_commands");
        send("{\"id\":\"h\",\"type\":\"prompt\",\"message\":\"/hello world\"}");
        JsonNode notice = event("extension_ui_request");
        JsonNode handled = response("prompt");
        send("{\"type\":\"prompt\",\"message\":\"/boom\"}");
        JsonNode failure = event("extension_error");

        assertThat(listed.at("/data/commands").toString()).isEqualTo("[{\"name\":\"hello\",\"description\":"
                + "\"Say hello\",\"source\":\"extension\"},{\"name\":\"boom\",\"description\":\"Fail\","
                + "\"source\":\"extension\"}]");
        assertThat(notice.path("method").asString()).isEqualTo("notify");
        assertThat(notice.path("message").asString()).isEqualTo("hello world");
        assertThat(notice.path("notifyType").asString()).isEqualTo("info");
        assertThat(notice.path("id").asString()).isNotEmpty();
        assertThat(handled.path("id").asString()).isEqualTo("h");
        assertThat(handled.at("/data/disposition").asString()).isEqualTo("handled");
        assertThat(failure.path("event").asString()).isEqualTo("command /boom");
        assertThat(failure.path("error").asString()).isEqualTo("broken");
        assertThat(requests).isEmpty();
    }
}
