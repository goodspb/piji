package com.goodspb.piji.cli;

import static org.assertj.core.api.Assertions.assertThat;

import com.goodspb.piji.ai.Context;
import com.goodspb.piji.ai.Message;
import com.goodspb.piji.ai.ModelRegistry;
import com.goodspb.piji.ai.PijiAi;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.UserMessage;
import com.goodspb.piji.ai.provider.FauxProvider;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jline.terminal.Attributes;
import org.jline.terminal.Terminal;
import org.jline.terminal.TerminalBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

/**
 * Drives interactive mode on a dumb terminal: the test types into the terminal while the mode runs on another
 * thread, waiting for output before each next key, since prompts now run while the editor stays open.
 */
@Timeout(30)
class InteractiveModeTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    /** The context use on the second status line, printed once at the end of every prompt. */
    private static final Pattern STATUS = Pattern.compile("(\\d+\\.\\d%|\\?)/\\d");
    private static final Duration WAIT = Duration.ofSeconds(10);

    @TempDir
    Path cwd;

    @TempDir
    Path home;

    private FauxProvider faux = new FauxProvider();
    private final List<Context> requests = new CopyOnWriteArrayList<>();
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();
    private final Keyboard keyboard = new Keyboard();

    private CompletableFuture<Integer> start(String... args) {
        var environment = new Cli.Environment(
                cwd,
                home,
                Map.of("FAUX_API_KEY", "key")::get,
                new ByteArrayInputStream(new byte[0]),
                true,
                true,
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8),
                lookup -> PijiAi.builder().provider(faux).build(),
                ModelRegistry.empty().withModels(List.of(FauxProvider.SCRIPTED, FauxProvider.ECHO)),
                () -> TerminalBuilder.builder().system(false).type(Terminal.TYPE_DUMB).attributes(attributes())
                        .streams(keyboard, out).build());
        return CompletableFuture.supplyAsync(() -> new Cli(environment).run(args));
    }

    /** No echo, so typed keys do not show up in the output; Ctrl+C raises an interrupt as on a real tty. */
    private static Attributes attributes() {
        var attributes = new Attributes();
        attributes.setLocalFlag(Attributes.LocalFlag.ECHO, false);
        attributes.setLocalFlag(Attributes.LocalFlag.ISIG, true);
        attributes.setControlChar(Attributes.ControlChar.VINTR, 3);
        return attributes;
    }

    private void reply(String text) {
        faux.enqueue((context, model) -> {
            requests.add(context);
            return FauxProvider.text(text);
        });
    }

    /** A reply that waits for the latch, so the test can type while the run is in progress. */
    private CountDownLatch blockingReply(String text, CountDownLatch started) {
        var release = new CountDownLatch(1);
        faux.enqueue((context, model) -> {
            requests.add(context);
            started.countDown();
            try {
                release.await(WAIT.toSeconds(), TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return FauxProvider.text(text);
        });
        return release;
    }

    /**
     * The output without the dumb terminal's leftovers: it cannot erase the prompt, so each line printed above
     * it starts with the prompt and two spaces.
     */
    private String output() {
        return out.toString(StandardCharsets.UTF_8).replace("\r", "").replace("\n>   ", "\n");
    }

    private int statusCount() {
        Matcher matcher = STATUS.matcher(output());
        int count = 0;
        while (matcher.find()) {
            count++;
        }
        return count;
    }

    private void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as("condition reached in time; output:%n%s", output())
                    .isLessThan(deadline);
            Thread.sleep(10);
        }
    }

    private static String userText(Message message) {
        return message instanceof UserMessage user && user.content().getFirst() instanceof TextContent text
                ? text.text() : "";
    }

    @Test
    void initialPromptsRunThenTypedOnesUntilQuit() throws Exception {
        CompletableFuture<Integer> code = start("--model", "faux/echo", "first line");
        await(() -> statusCount() == 1);
        keyboard.type("second line\n");
        await(() -> statusCount() == 2);
        keyboard.type("\n/quit\nnever sent\n");

        assertThat(code.get()).isZero();
        String output = output();
        assertThat(output).contains("piji ", "model faux/echo", "session " + home.resolve(".piji/sessions"),
                "Esc abort");
        // The initial prompt is shown like typed input, then echoed back by the model.
        assertThat(output).contains("> first line\nfirst line\n");
        assertThat(output).contains("second line\n").doesNotContain("never sent").doesNotContain("\u001b[3");
        assertThat(err.toString(StandardCharsets.UTF_8)).isEmpty();
    }

    @Test
    void toolCallsAndErrorsAreShownAndEndOfInputExits() throws Exception {
        var args = JSON.createObjectNode().put("path", "a.txt").put("content", "x");
        faux.enqueue(FauxProvider.reply(StopReason.TOOL_USE, FauxProvider.toolCall("write", args)),
                FauxProvider.text("Wrote a.txt."), FauxProvider.failure(StopReason.ERROR, "server exploded"));
        CompletableFuture<Integer> code = start("--model", "faux/faux-1", "--no-session", "write it");
        await(() -> statusCount() == 1);
        keyboard.type("break it\n");
        await(() -> statusCount() == 2);
        keyboard.close();

        assertThat(code.get()).isZero();
        assertThat(output()).contains("> write it\n● write  a.txt\n  x\n\nWrote a.txt.\n", "Error: server exploded",
                "session (not saved)");
        assertThat(cwd.resolve("a.txt")).hasContent("x");
    }

    @Test
    void enterWhileRunningSteersAndTheMessageIsShownWhenDelivered() throws Exception {
        var started = new CountDownLatch(1);
        CountDownLatch release = blockingReply("first answer", started);
        reply("steered answer");
        CompletableFuture<Integer> code = start("--model", "faux/faux-1", "--no-session", "go");
        assertThat(started.await(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();

        keyboard.type("look here\n");
        await(() -> output().contains("Steering: look here"));
        release.countDown();
        await(() -> statusCount() == 1);
        keyboard.type("/quit\n");

        assertThat(code.get()).isZero();
        assertThat(requests).hasSize(2);
        assertThat(userText(requests.get(1).messages().getLast())).isEqualTo("look here");
        assertThat(output()).contains("first answer\n\n> look here\n\nsteered answer\n");
    }

    @Test
    void altEnterQueuesAFollowUp() throws Exception {
        var started = new CountDownLatch(1);
        CountDownLatch release = blockingReply("first answer", started);
        reply("follow-up answer");
        CompletableFuture<Integer> code = start("--model", "faux/faux-1", "--no-session", "go");
        assertThat(started.await(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();

        keyboard.type("and then\u001b\r");
        await(() -> output().contains("Follow-up: and then"));
        release.countDown();
        await(() -> statusCount() == 1);
        keyboard.type("/quit\n");

        assertThat(code.get()).isZero();
        assertThat(userText(requests.get(1).messages().getLast())).isEqualTo("and then");
    }

    @Test
    void escapeAbortsAndPutsQueuedMessagesBackInTheEditor() throws Exception {
        // Replies stream slowly, so a run is in progress and, like a real request, ends as soon as it is aborted.
        faux = new FauxProvider(new FauxProvider.Options(3, 5, 0, Duration.ofSeconds(30)));
        reply("never finished");
        reply("never finished either");
        CompletableFuture<Integer> code = start("--model", "faux/faux-1", "--no-session", "go");
        await(() -> requests.size() == 1);

        keyboard.type("wait\n");
        await(() -> output().contains("Steering: wait"));
        keyboard.type("\u001b");
        await(() -> output().contains("Operation aborted"));
        await(() -> statusCount() == 1);
        // The steering message is back in the editor; Enter sends it as a new prompt.
        keyboard.type("\n");
        await(() -> requests.size() == 2);
        keyboard.type("/quit\n");

        assertThat(code.get()).isZero();
        assertThat(userText(requests.get(1).messages().getLast())).isEqualTo("wait");
    }

    @Test
    void shiftTabCtrlPAndModelCommandSwitchThinkingAndModel() throws Exception {
        CompletableFuture<Integer> code = start("--model", "faux/echo", "--no-session", "--thinking", "medium");
        await(() -> output().contains("Ctrl+T thinking"));

        keyboard.type("\u001b[Z");
        await(() -> output().contains("Thinking level: high"));
        keyboard.type("\u0010");
        await(() -> output().contains("Switched to Faux (scripted) (thinking: high)"));
        keyboard.type("/model\n");
        await(() -> output().contains("→ faux/faux-1\n  faux/echo\n"));
        keyboard.type("/model echo\n");
        await(() -> output().contains("Switched to Faux (echo)"));
        keyboard.type("hi\n");
        await(() -> statusCount() == 1);
        // Ctrl+C clears the draft; a second one within half a second exits. The pause lets the reader start
        // reading again, as it would between two key presses.
        keyboard.type("draft\u0003");
        Thread.sleep(50);
        keyboard.type("\u0003");

        assertThat(code.get()).isZero();
        assertThat(output()).contains("echo • high");
        assertThat(faux.callCount()).isEqualTo(1);
    }

    /** Keys typed by the test; reads block until there are some, and {@link #close()} ends the input. */
    private static final class Keyboard extends InputStream {

        private static final int END = -1;
        private final BlockingQueue<Integer> bytes = new LinkedBlockingQueue<>();

        void type(String keys) {
            for (byte b : keys.getBytes(StandardCharsets.UTF_8)) {
                bytes.add(b & 0xff);
            }
        }

        @Override
        public void close() {
            bytes.add(END);
        }

        @Override
        public int read() throws InterruptedIOException {
            try {
                int b = bytes.take();
                if (b == END) {
                    bytes.add(END);
                }
                return b;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException();
            }
        }

        /** Returns what is there after the first byte, instead of blocking until the buffer is full. */
        @Override
        public int read(byte[] buffer, int offset, int length) throws InterruptedIOException {
            if (length == 0) {
                return 0;
            }
            int first = read();
            if (first == END) {
                return END;
            }
            buffer[offset] = (byte) first;
            int count = 1;
            while (count < length && bytes.peek() != null && bytes.peek() != END) {
                buffer[offset + count++] = (byte) (int) bytes.poll();
            }
            return count;
        }
    }
}
