package com.goodspb.piji.coding;

import static org.assertj.core.api.Assertions.assertThat;

import com.goodspb.piji.agent.AgentMessage;
import com.goodspb.piji.agent.LlmMessage;
import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.Context;
import com.goodspb.piji.ai.Message;
import com.goodspb.piji.ai.PijiAi;
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.UserMessage;
import com.goodspb.piji.ai.provider.FauxProvider;
import com.goodspb.piji.coding.session.SessionManager;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

@Timeout(value = 30, unit = TimeUnit.SECONDS)
class AgentSessionBashTest {

    @TempDir
    Path dir;

    private final FauxProvider faux = new FauxProvider();
    private final List<Context> requests = new CopyOnWriteArrayList<>();
    private final SessionManager sessions = SessionManager.inMemory(Path.of("/unused"));

    private AgentSession session() {
        return AgentSession.create(SessionOptions.builder(FauxProvider.SCRIPTED)
                .ai(PijiAi.builder().provider(faux).build())
                .cwd(dir)
                .sessionManager(sessions)
                .build());
    }

    private void enqueue(AssistantMessage reply) {
        faux.enqueue((context, model) -> {
            requests.add(context);
            return reply;
        });
    }

    private static List<String> userTexts(Context context) {
        return context.messages().stream().filter(UserMessage.class::isInstance)
                .map(m -> ((TextContent) ((UserMessage) m).content().getFirst()).text()).toList();
    }

    private static List<AgentMessage> bashMessages(List<AgentMessage> messages) {
        return messages.stream().filter(CodingMessage.BashExecution.class::isInstance).toList();
    }

    @Test
    void aCommandRunsInTheWorkingDirectoryAndTheModelSeesItNextTime() throws Exception {
        var session = session();
        var streamed = new StringBuilder();

        BashResult result = session.executeBash("echo out; echo err >&2", false, streamed::append);

        assertThat(result).isEqualTo(new BashResult("out\nerr\n", 0, false, false, null, null));
        assertThat(streamed.toString()).isEqualTo("out\nerr\n");
        assertThat(session.isBashRunning()).isFalse();
        var recorded = (CodingMessage.BashExecution) session.state().messages().getLast();
        assertThat(recorded.command()).isEqualTo("echo out; echo err >&2");
        assertThat(recorded.exitCode()).isZero();
        assertThat(bashMessages(sessions.buildContext().messages())).containsExactly(recorded);

        enqueue(FauxProvider.text("ok"));
        session.prompt("what happened?").join();

        assertThat(userTexts(requests.getFirst())).containsExactly(
                "Ran `echo out; echo err >&2`\n```\nout\nerr\n\n```", "what happened?");
    }

    @Test
    void theCommandRunsInTheSessionsWorkingDirectory() throws Exception {
        BashResult result = session().executeBash("pwd -P", false, text -> { });

        assertThat(result.output().strip()).isEqualTo(dir.toRealPath().toString());
    }

    @Test
    void anExcludedCommandIsRecordedButNotSent() throws Exception {
        var session = session();

        BashResult result = session.executeBash("exit 3", true, text -> { });
        enqueue(FauxProvider.text("ok"));
        session.prompt("hi").join();

        assertThat(result.exitCode()).isEqualTo(3);
        assertThat(bashMessages(session.state().messages())).hasSize(1);
        assertThat(userTexts(requests.getFirst())).containsExactly("hi");
    }

    @Test
    void abortingCancelsTheCommandAndKeepsItsOutput() throws Exception {
        var session = session();
        var started = new CountDownLatch(1);
        var running = CompletableFuture.supplyAsync(() -> {
            try {
                return session.executeBash("echo begun; sleep 30", false, text -> started.countDown());
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(session.isBashRunning()).isTrue();

        session.abortBash();
        BashResult result = running.join();

        assertThat(result.cancelled()).isTrue();
        assertThat(result.exitCode()).isNull();
        assertThat(result.output()).isEqualTo("begun\n");
        var recorded = (CodingMessage.BashExecution) session.state().messages().getLast();
        assertThat(recorded.cancelled()).isTrue();
    }

    @Test
    void aResultDuringARunIsRecordedWhenTheRunEnds() throws Exception {
        var session = session();
        var release = new CountDownLatch(1);
        var replying = new CountDownLatch(1);
        faux.enqueue((context, model) -> {
            replying.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return FauxProvider.text("done");
        });
        CompletableFuture<Void> run = session.prompt("work");
        assertThat(replying.await(10, TimeUnit.SECONDS)).isTrue();

        session.executeBash("echo during", false, text -> { });

        assertThat(bashMessages(session.state().messages())).isEmpty();
        release.countDown();
        run.join();
        session.waitForIdle();

        List<AgentMessage> messages = session.state().messages();
        assertThat(messages.getLast()).isInstanceOf(CodingMessage.BashExecution.class);
        Message before = ((LlmMessage) messages.get(messages.size() - 2)).message();
        assertThat(before).isInstanceOf(AssistantMessage.class);
        assertThat(bashMessages(sessions.buildContext().messages())).hasSize(1);
    }
}
