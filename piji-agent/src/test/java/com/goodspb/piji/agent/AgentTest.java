package com.goodspb.piji.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.Message;
import com.goodspb.piji.ai.PijiAi;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.SystemMessage;
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.ToolResultMessage;
import com.goodspb.piji.ai.UserMessage;
import com.goodspb.piji.ai.provider.FauxProvider;
import com.goodspb.piji.ai.schema.Schema;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Timeout(10)
class AgentTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final FauxProvider faux = new FauxProvider();

    /** A tool that blocks until released or cancelled. */
    static final class GateTool implements AgentTool {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        @Override
        public String name() {
            return "gate";
        }

        @Override
        public String label() {
            return "Gate";
        }

        @Override
        public String description() {
            return "Wait at the gate.";
        }

        @Override
        public JsonNode parameters() {
            return Schema.object().build();
        }

        @Override
        public ToolResult execute(String toolCallId, JsonNode args, ToolContext ctx) throws Exception {
            var registration = ctx.cancel().onCancel(release::countDown);
            try {
                entered.countDown();
                release.await();
            } finally {
                registration.close();
            }
            return ctx.cancel().isCancelled() ? ToolResult.error("gate cancelled") : ToolResult.text("passed");
        }
    }

    private final GateTool gate = new GateTool();

    private AgentOptions.Builder options() {
        return AgentOptions.builder(FauxProvider.SCRIPTED)
                .ai(PijiAi.builder().provider(faux).build())
                .tools(List.of(gate));
    }

    private void enqueueGateCall() {
        faux.enqueue(FauxProvider.reply(StopReason.TOOL_USE, FauxProvider.toolCall("gate", JSON.createObjectNode())));
    }

    private static List<Message> llm(Agent agent) {
        return AgentMessage.llmMessages(agent.state().messages());
    }

    private static List<String> kinds(Agent agent) {
        return llm(agent).stream().map(m -> m.getClass().getSimpleName()).toList();
    }

    private static String userText(Message message) {
        return ((TextContent) ((UserMessage) message).content().getFirst()).text();
    }

    private static void await(CountDownLatch latch) throws InterruptedException {
        assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void startsWithTheSystemPromptAndToolsDeclared() {
        var agent = new Agent(options().systemPrompt("You are terse.").build());

        AgentState state = agent.state();
        assertThat(state.systemPrompt()).isEqualTo("You are terse.");
        assertThat(((SystemMessage) llm(agent).getFirst()).toolsAdded()).extracting(t -> t.name())
                .containsExactly("gate");
        assertThat(state.isStreaming()).isFalse();
    }

    @Test
    void promptRunsAndRecordsTheTranscript() {
        faux.enqueue(FauxProvider.text("hello"));
        var agent = new Agent(options().systemPrompt("Be nice.").build());
        var events = new CopyOnWriteArrayList<AgentEvent>();
        agent.subscribe(events::add);

        agent.prompt("hi").join();

        assertThat(kinds(agent)).containsExactly("SystemMessage", "UserMessage", "AssistantMessage");
        assertThat(((AssistantMessage) llm(agent).getLast()).text()).isEqualTo("hello");
        assertThat(events.getFirst()).isInstanceOf(AgentEvent.AgentStart.class);
        assertThat(events.getLast()).isInstanceOf(AgentEvent.AgentEnd.class);
        assertThat(agent.state().isStreaming()).isFalse();
        assertThat(agent.state().errorMessage()).isNull();
    }

    @Test
    void onlyOneRunAtATime() throws Exception {
        enqueueGateCall();
        faux.enqueue(FauxProvider.text("done"));
        var agent = new Agent(options().build());

        var run = agent.prompt("go");
        await(gate.entered);
        AgentState running = agent.state();

        assertThat(running.isStreaming()).isTrue();
        assertThat(running.pendingToolCalls()).hasSize(1);
        assertThat(agent.prompt("again")).failsWithin(1, TimeUnit.SECONDS).withThrowableThat()
                .havingCause().isInstanceOf(IllegalStateException.class).withMessageContaining("steer()");
        assertThatThrownBy(() -> agent.replaceMessages(List.of())).isInstanceOf(IllegalStateException.class);

        gate.release.countDown();
        run.join();
        assertThat(agent.state().pendingToolCalls()).isEmpty();
    }

    @Test
    void steeringLandsAfterTheToolBatchAndFollowUpsAfterTheAnswer() throws Exception {
        enqueueGateCall();
        faux.enqueue(FauxProvider.text("steered"), FauxProvider.text("followed"));
        var agent = new Agent(options().build());

        var run = agent.prompt("go");
        await(gate.entered);
        agent.followUp("later");
        agent.steer("now");
        assertThat(agent.hasQueuedMessages()).isTrue();
        gate.release.countDown();
        run.join();

        assertThat(kinds(agent)).containsExactly("SystemMessage", "UserMessage", "AssistantMessage",
                "ToolResultMessage", "UserMessage", "AssistantMessage", "UserMessage", "AssistantMessage");
        assertThat(userText(llm(agent).get(4))).isEqualTo("now");
        assertThat(userText(llm(agent).get(6))).isEqualTo("later");
        assertThat(agent.hasQueuedMessages()).isFalse();
    }

    @Test
    void clearingTheQueuesReturnsTheDroppedMessages() {
        var agent = new Agent(options().build());
        agent.steer("now");
        agent.followUp("later");
        agent.followUp("much later");
        assertThat(agent.queuedMessageCount()).isEqualTo(3);

        QueuedMessages dropped = agent.clearQueues();
        assertThat(agent.queuedMessageCount()).isZero();

        assertThat(dropped.steering()).extracting(m -> userText(((LlmMessage) m).message())).containsExactly("now");
        assertThat(dropped.followUps()).extracting(m -> userText(((LlmMessage) m).message()))
                .containsExactly("later", "much later");
        assertThat(agent.hasQueuedMessages()).isFalse();
        assertThat(agent.clearQueues().isEmpty()).isTrue();
    }

    @Test
    void abortCancelsTheRunningToolAndEndsTheRun() throws Exception {
        enqueueGateCall();
        var agent = new Agent(options().build());

        var run = agent.prompt("go");
        await(gate.entered);
        agent.abort();
        run.join();

        List<Message> messages = llm(agent);
        var result = (ToolResultMessage) messages.get(messages.size() - 2);
        assertThat(result.isError()).isTrue();
        assertThat(((AssistantMessage) messages.getLast()).stopReason()).isEqualTo(StopReason.ABORTED);
        assertThat(agent.state().errorMessage()).isEqualTo("Operation aborted");
        assertThat(agent.state().isStreaming()).isFalse();
    }

    @Test
    void continueRunRetriesAndUsesQueuedMessages() {
        faux.enqueue(FauxProvider.failure(StopReason.ERROR, "overloaded"));
        var agent = new Agent(options().build());
        agent.prompt("hi").join();
        assertThat(agent.state().errorMessage()).isEqualTo("overloaded");

        assertThat(agent.continueRun()).failsWithin(1, TimeUnit.SECONDS);

        List<AgentMessage> withoutError = agent.state().messages().subList(0, agent.state().messages().size() - 1);
        agent.replaceMessages(withoutError);
        faux.enqueue(FauxProvider.text("recovered"), FauxProvider.text("queued answer"));
        agent.continueRun().join();
        assertThat(((AssistantMessage) llm(agent).getLast()).text()).isEqualTo("recovered");
        assertThat(agent.state().errorMessage()).isNull();

        agent.followUp("one more");
        agent.continueRun().join();
        assertThat(userText(llm(agent).get(llm(agent).size() - 2))).isEqualTo("one more");
        assertThat(((AssistantMessage) llm(agent).getLast()).text()).isEqualTo("queued answer");
    }

    @Test
    void continueRunNeedsAMessage() {
        var agent = new Agent(options().systemPrompt("Hi.").build());

        assertThat(agent.continueRun()).failsWithin(1, TimeUnit.SECONDS).withThrowableThat()
                .havingCause().withMessage("No messages to continue from");
    }

    @Test
    void aListenerFailureEndsTheRunWithAnErrorMessage() {
        faux.enqueue(FauxProvider.text("never sent"), FauxProvider.text("two"));
        var agent = new Agent(options().build());
        var failed = new AtomicBoolean();
        agent.subscribe(event -> {
            if (event instanceof AgentEvent.MessageEnd && failed.compareAndSet(false, true)) {
                throw new IllegalStateException("disk full");
            }
        });

        agent.prompt("first").join();

        var last = (AssistantMessage) llm(agent).getLast();
        assertThat(last.stopReason()).isEqualTo(StopReason.ERROR);
        assertThat(last.errorMessage()).isEqualTo("disk full");
        assertThat(agent.state().errorMessage()).isEqualTo("disk full");
        assertThat(agent.state().isStreaming()).isFalse();
    }

    @Test
    void aListenerThatAlsoFailsOnTheErrorFailsTheRunAndSubscriptionsClose() {
        faux.enqueue(FauxProvider.text("one"), FauxProvider.text("two"));
        var agent = new Agent(options().build());
        Subscription broken = agent.subscribe(event -> {
            throw new IllegalStateException("disk full");
        });

        var run = agent.prompt("first");
        agent.waitForIdle();

        assertThat(run).failsWithin(1, TimeUnit.SECONDS).withThrowableThat()
                .havingCause().withMessage("disk full");
        broken.close();
        agent.prompt("second").join();
        assertThat(((AssistantMessage) llm(agent).getLast()).text()).isEqualTo("one");
    }

    @Test
    void newToolsAreDeclaredOnTheNextRun() {
        faux.enqueue(FauxProvider.text("a"), FauxProvider.text("b"));
        var agent = new Agent(options().build());
        agent.prompt("first").join();

        agent.setTools(List.of());
        agent.prompt("second").join();

        List<Message> messages = llm(agent);
        var removal = (SystemMessage) messages.get(3);
        assertThat(removal.toolsRemoved()).containsExactly("gate");
        assertThatThrownBy(() -> agent.setTools(List.of(gate, gate))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void stateFollowsATranscriptReplacedBetweenTurns() {
        enqueueGateCall();
        faux.enqueue(FauxProvider.text("after compaction"));
        gate.release.countDown();
        var summary = AgentMessage.of(UserMessage.of("summary"));
        var agent = new Agent(options()
                .prepareNextTurn(turn -> new PrepareNextTurn.Update(List.of(summary), null, null, null))
                .build());

        agent.prompt("go").join();

        // The replacement dropped the tool declaration, so the loop declares the tools again.
        assertThat(kinds(agent)).containsExactly("UserMessage", "SystemMessage", "AssistantMessage");
        assertThat(userText(llm(agent).getFirst())).isEqualTo("summary");
    }

    @Test
    void waitForIdleReturnsAfterTheRun() throws Exception {
        enqueueGateCall();
        faux.enqueue(FauxProvider.text("done"));
        var agent = new Agent(options().build());
        agent.waitForIdle();

        var run = agent.prompt("go");
        await(gate.entered);
        gate.release.countDown();
        agent.waitForIdle();

        assertThat(run).isCompleted();
    }
}
