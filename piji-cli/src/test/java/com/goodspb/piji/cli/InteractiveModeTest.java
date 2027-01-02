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
import java.nio.file.Files;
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

    /** A dumb terminal unless a test needs one that redraws. */
    private String terminalType = Terminal.TYPE_DUMB;
    private FauxProvider faux = new FauxProvider();
    private final List<Context> requests = new CopyOnWriteArrayList<>();
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();
    private final Keyboard keyboard = new Keyboard();
    private final List<String> copied = new CopyOnWriteArrayList<>();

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
                () -> TerminalBuilder.builder().system(false).type(terminalType).attributes(attributes())
                        .streams(keyboard, out).build(),
                (command, input) -> {
                    copied.add(input);
                    return true;
                },
                // Fixed, so /copy takes the same route everywhere: on Linux without DISPLAY it would use OSC 52.
                "Mac OS X");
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

    @Test
    void forkStartsBeforeAMessageWithItInTheEditorAndCopyTakesTheLastReply() throws Exception {
        CompletableFuture<Integer> code = start("--model", "faux/echo", "--no-session", "one", "two");
        await(() -> statusCount() == 2);
        keyboard.type("/copy\n");
        await(() -> copied.size() == 1);
        keyboard.type("/fork\n");
        await(() -> output().contains("Type /fork <number>"));
        assertThat(output()).contains("  1. one\n", "  2. two\n");

        keyboard.type("/fork 2\n");
        await(() -> output().contains("Forked to new session"));
        // The history is printed again with its status line, then Enter sends the message put back in the editor.
        assertThat(statusCount()).isEqualTo(3);
        keyboard.type("\n");
        await(() -> statusCount() == 4);
        keyboard.type("/tree\n");
        await(() -> output().contains("Type /tree <id>"));
        keyboard.type("/quit\n");

        assertThat(code.get()).isZero();
        assertThat(copied).containsExactly("two");
        String output = output();
        // The switch names the session and prints the history before the selected message.
        String afterFork = output.substring(output.lastIndexOf("Type /fork"));
        assertThat(afterFork).containsPattern("session \\(not saved\\)\n> one\none\n\n.*\n.*\n"
                + "Forked to new session\n> two\ntwo\n");
        String tree = output.substring(output.lastIndexOf("Forked to new session"));
        assertThat(tree).containsPattern("• \\w{8} user: one\n• \\w{8} assistant: one\n• \\w{8} user: two\n"
                + "• \\w{8} assistant: two ← current\n");
    }

    @Test
    void treeContinuesFromAnEarlierMessageOnANewBranch() throws Exception {
        CompletableFuture<Integer> code = start("--model", "faux/echo", "one", "two");
        await(() -> statusCount() == 2);
        keyboard.type("/tree\n");
        await(() -> output().contains("Type /tree <id>"));
        Matcher two = Pattern.compile("(\\w{8}) user: two").matcher(output());
        assertThat(two.find()).isTrue();

        keyboard.type("/tree " + two.group(1).substring(0, 6) + "\n");
        await(() -> output().contains("Navigated to selected point"));
        assertThat(statusCount()).isEqualTo(3);
        // The selected message is back in the editor; sending it again starts a second branch.
        keyboard.type("\n");
        await(() -> statusCount() == 4);
        keyboard.type("/tree\n");
        await(() -> output().split("Type /tree <id>", -1).length == 3);
        keyboard.type("/tree nothing\n/copy\n/quit\n");

        assertThat(code.get()).isZero();
        String tree = output().substring(output().lastIndexOf("Navigated to selected point"));
        assertThat(tree).startsWith("Navigated to selected point\n> two\ntwo\n");
        assertThat(tree).containsPattern("\n• \\w{8} user: one\n• \\w{8} assistant: one\n"
                + "├─   \\w{8} user: two\n│    \\w{8} assistant: two\n"
                + "└─ • \\w{8} user: two\n   • \\w{8} assistant: two ← current\n");
        assertThat(tree).contains("No entry matches 'nothing'");
        assertThat(copied).containsExactly("two");
    }

    @Test
    void resumeAtStartupPicksASessionAndShowsItsHistory() throws Exception {
        CompletableFuture<Integer> first = start("--model", "faux/echo", "hello");
        await(() -> statusCount() == 1);
        keyboard.type("/quit\n");
        assertThat(first.get()).isZero();
        out.reset();

        CompletableFuture<Integer> code = start("--model", "faux/echo", "-r");
        await(() -> output().contains("Type /resume <number|id> to switch."));
        assertThat(output()).containsPattern("  1\\. just now · \\d+ messages? · hello\n");
        keyboard.type("1\n");
        await(() -> output().contains("Resumed session"));
        keyboard.type("/resume 1\n/resume 7\n/quit\n");

        assertThat(code.get()).isZero();
        assertThat(output()).contains("> hello\nhello\n", "Already in this session",
                "No session 7; type /resume to list them");
    }

    @Test
    void resumeWithoutSessionsExitsAndCopyNeedsAReply() throws Exception {
        assertThat(start("--model", "faux/echo", "-r").get()).isZero();
        assertThat(output()).contains("No sessions found", "No session selected");
        out.reset();

        CompletableFuture<Integer> code = start("--model", "faux/echo", "--no-session");
        keyboard.type("/copy\n/fork\n/quit\n");

        assertThat(code.get()).isZero();
        assertThat(output()).contains("No agent messages to copy yet.", "No messages to fork from");
        assertThat(copied).isEmpty();
    }

    @Test
    void compactCommandSummarizesAndSendsWhatWasTypedMeanwhile() throws Exception {
        // Keep the newest 2 tokens: the cut lands on "second".
        Files.createDirectories(home.resolve(".piji"));
        Files.writeString(home.resolve(".piji/settings.json"), """
                {"compaction": {"keepRecentTokens": 2}}""");
        reply("one");
        reply("two");
        var started = new CountDownLatch(1);
        CountDownLatch release = blockingReply("SUMMARY", started);
        reply("answer after");
        CompletableFuture<Integer> code = start("--model", "faux/faux-1", "--no-session", "first");
        await(() -> statusCount() == 1);
        keyboard.type("second\n");
        await(() -> statusCount() == 2);

        keyboard.type("/compact the tests\n");
        assertThat(started.await(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
        keyboard.type("after\n");
        await(() -> output().contains("Steering: after"));
        release.countDown();
        await(() -> statusCount() == 4);
        keyboard.type("/compact\n");
        await(() -> output().contains("Compaction failed: Summarization failed: No more faux responses queued"));
        keyboard.type("/quit\n");

        assertThat(code.get()).isZero();
        assertThat(userText(requests.get(2).messages().getLast())).endsWith("Additional focus: the tests");
        assertThat(userText(requests.get(3).messages().getLast())).isEqualTo("after");
        assertThat(output()).contains("Compacting context... (Esc to cancel)\nSteering: after\n\n[compaction]\n\n"
                + "Compacted from ", " tokens (Ctrl+O to expand)\n\n", "?/128k", "> after\nanswer after\n");
    }

    @Test
    void theIndicatorSpinsWhileARunIsInProgress() throws Exception {
        terminalType = "xterm";
        var started = new CountDownLatch(1);
        CountDownLatch release = blockingReply("the answer", started);
        CompletableFuture<Integer> code = start("--model", "faux/faux-1", "--no-session", "go");

        await(() -> output().contains("Working (Esc to interrupt)"));
        // Later frames redraw only the spinner.
        await(() -> output().contains("⠋") && output().contains("⠙") && output().contains("⠹"));
        release.countDown();
        await(() -> statusCount() == 1);
        keyboard.type("/quit\r");

        assertThat(code.get()).isZero();
        assertThat(output()).contains("the answer");
    }

    @Test
    void aDumbTerminalGetsNoIndicator() throws Exception {
        CompletableFuture<Integer> code = start("--model", "faux/echo", "--no-session", "go");
        await(() -> statusCount() == 1);
        keyboard.type("/quit\n");

        assertThat(code.get()).isZero();
        assertThat(output()).doesNotContain("Working");
    }

    @Test
    void thinkingSessionNewAndHelpCommands() throws Exception {
        CompletableFuture<Integer> code = start("--model", "faux/faux-1", "hello");
        reply("hi there");
        await(() -> statusCount() == 1);
        keyboard.type("/thinking\n/thinking HIGH\n/thinking max\n/session\n/help\n");
        await(() -> output().contains("Show commands and keyboard shortcuts"));
        keyboard.type("/new\n");
        await(() -> output().contains("New session started"));
        keyboard.type("/session\n/quit\n");

        assertThat(code.get()).isZero();
        String output = output();
        assertThat(output).contains("  off\n  minimal\n  low\n→ medium\n  high\nType /thinking <level> to set it.\n",
                "Thinking level: high\n",
                "Unknown thinking level \"max\". Available levels: off, minimal, low, medium, high.\n");
        assertThat(output).containsPattern("Session Info\n\nFile: .*\\.jsonl\nID: \\S+\n\nMessages\nTotal: 2\n"
                + "User: 1\nAssistant: 1\nTools: 0 calls, 0 results\n");
        assertThat(output).containsPattern("Commands\n  /model \\[provider/model] +Select model");
        assertThat(output).contains("  Ctrl+O      Toggle tool output\n");
        // The new session has no messages, and its file differs from the first one.
        String afterNew = output.substring(output.indexOf("New session started"));
        assertThat(afterNew).contains("Total: 0\n");
        assertThat(output.split("File: ")[1].lines().findFirst())
                .isNotEqualTo(afterNew.split("File: ")[1].lines().findFirst());
    }

    @Test
    void skillCommandsAreListedInHelpAndSendTheSkill() throws Exception {
        Path skill = cwd.resolve(".piji/skills/haiku/SKILL.md");
        Files.createDirectories(skill.getParent());
        Files.writeString(skill, "---\nname: haiku\ndescription: >\n  Write a haiku.\n  Use for poems.\n---\n"
                + "Three lines.\n");
        CompletableFuture<Integer> code = start("--model", "faux/faux-1");
        await(() -> output().contains("Esc abort"));
        keyboard.type("/help\n");
        await(() -> output().contains("Show commands and keyboard shortcuts"));
        reply("A haiku.");
        keyboard.type("/skill:haiku about Java\n");
        await(() -> statusCount() == 1);
        keyboard.type("/quit\n");

        assertThat(code.get()).isZero();
        String output = output();
        assertThat(output).containsPattern("Skills\n  /skill:haiku \\[request] +Write a haiku. Use for poems.\n");
        assertThat(output).contains("[skill] haiku (Ctrl+O to expand)\n\nA haiku.");
        String sent = userText(requests.getFirst().messages().getLast());
        assertThat(sent).startsWith("<skill name=\"haiku\" location=\"" + skill + "\">")
                .contains("Three lines.\n</skill>\n\nabout Java");
    }

    @Test
    void promptsAreListedInHelpAndExpandWhenTyped() throws Exception {
        Path prompts = cwd.resolve(".piji/prompts");
        Files.createDirectories(prompts);
        Files.writeString(prompts.resolve("review.md"), "---\nargument-hint: \"[focus]\"\n---\n"
                + "Review the staged changes. Focus: ${1:-bugs}.\n");
        Files.writeString(prompts.resolve("help.md"), "A prompt shadowed by the built-in /help.\n");
        CompletableFuture<Integer> code = start("--model", "faux/faux-1");
        await(() -> output().contains("Esc abort"));
        keyboard.type("/help\n");
        await(() -> output().contains("Show commands and keyboard shortcuts"));
        reply("Reviewed.");
        keyboard.type("/review security\n");
        await(() -> statusCount() == 1);
        keyboard.type("/quit\n");

        assertThat(code.get()).isZero();
        String output = output();
        assertThat(output).containsPattern("Prompts\n  /review \\[focus] +Review the staged changes. Focus: \\$\\{1:-bugs}.\n")
                .doesNotContain("A prompt shadowed");
        assertThat(userText(requests.getFirst().messages().getLast()))
                .isEqualTo("Review the staged changes. Focus: security.");
    }

    @Test
    @Timeout(60)
    void extensionCommandsAreListedRunAndMayStartARun() throws Exception {
        Path jar = TestJars.greeter(home, home.resolve("greeter.jar"));
        Path prompts = cwd.resolve(".piji/prompts");
        Files.createDirectories(prompts);
        Files.writeString(prompts.resolve("hello.md"), "A prompt shadowed by the extension's /hello.\n");
        CompletableFuture<Integer> code = start("--model", "faux/faux-1", "-e", jar.toString());
        await(() -> output().contains("Esc abort"));
        keyboard.type("/help\n");
        await(() -> output().contains("Show commands and keyboard shortcuts"));
        keyboard.type("/hello world\n");
        await(() -> output().contains("hello world"));
        reply("Forty-two.");
        keyboard.type("/ask the answer\n");
        await(() -> statusCount() == 1);
        keyboard.type("/quit\n");

        assertThat(code.get()).isZero();
        String output = output();
        assertThat(output).contains("Warning: Extension command /new from greeter conflicts with a built-in "
                + "command and is skipped");
        assertThat(output).containsPattern("Extensions\n  /hello +Say hello\n  /ask +Ask the model\n")
                .doesNotContain("Shadowed by the built-in").doesNotContain("A prompt shadowed");
        assertThat(output).contains("Forty-two.");
        assertThat(userText(requests.getFirst().messages().getLast())).isEqualTo("the answer");
    }

    @Test
    void bangRunsAShellCommandThatTheModelSeesUnlessDoubled() throws Exception {
        reply("noted");
        CompletableFuture<Integer> code = start("--model", "faux/faux-1");
        await(() -> output().contains("Esc abort"));

        keyboard.type("!echo visible\n");
        await(() -> output().contains("$ echo visible\n  Running... (Esc to cancel)\n  visible\n"));
        keyboard.type("!!echo hidden; exit 3\n");
        await(() -> output().contains("  hidden\n  (exit 3)\n"));
        keyboard.type("what ran?\n");
        await(() -> statusCount() == 1);
        keyboard.type("/quit\n");
        assertThat(code.get()).isZero();

        List<String> sent = requests.getFirst().messages().stream().map(InteractiveModeTest::userText)
                .filter(text -> !text.isEmpty()).toList();
        // The output keeps its final newline, as Pi's does.
        assertThat(sent).containsExactly("Ran `echo visible`\n```\nvisible\n\n```", "what ran?");

        // Resuming shows both commands again, the excluded one too.
        out.reset();
        CompletableFuture<Integer> resumed = start("--model", "faux/faux-1", "-r");
        await(() -> output().contains("Type /resume <number|id> to switch."));
        keyboard.type("1\n");
        await(() -> output().contains("Resumed session"));
        keyboard.type("/quit\n");
        assertThat(resumed.get()).isZero();
        assertThat(output()).contains("$ echo visible\n  visible\n\n$ echo hidden; exit 3\n  hidden\n  (exit 3)\n");
    }

    @Test
    void oneShellCommandRunsAtATimeAndEscCancelsIt() throws Exception {
        CompletableFuture<Integer> code = start("--model", "faux/faux-1", "--no-session");
        await(() -> output().contains("Esc abort"));

        keyboard.type("!sleep 30\n");
        await(() -> output().contains("$ sleep 30\n  Running... (Esc to cancel)\n"));
        keyboard.type("!echo next\n");
        await(() -> output().contains("A bash command is already running. Press Esc to cancel it first."));
        keyboard.type("\u001b");
        await(() -> output().contains("  (cancelled)\n"));
        // The refused command went back to the editor; Enter runs it now.
        keyboard.type("\n");
        await(() -> output().contains("$ echo next\n  Running... (Esc to cancel)\n  next\n"));
        keyboard.type("! \n/quit\n");

        assertThat(code.get()).isZero();
        assertThat(requests).isEmpty();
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
