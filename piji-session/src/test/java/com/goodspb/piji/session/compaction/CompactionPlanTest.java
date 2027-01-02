package com.goodspb.piji.session.compaction;

import static com.goodspb.piji.session.compaction.Messages.assistant;
import static com.goodspb.piji.session.compaction.Messages.call;
import static com.goodspb.piji.session.compaction.Messages.result;
import static com.goodspb.piji.session.compaction.Messages.toolCalls;
import static com.goodspb.piji.session.compaction.Messages.user;
import static org.assertj.core.api.Assertions.assertThat;

import com.goodspb.piji.agent.AgentMessage;
import com.goodspb.piji.agent.LlmMessage;
import com.goodspb.piji.ai.Message;
import com.goodspb.piji.ai.SystemMessage;
import com.goodspb.piji.ai.UserMessage;
import com.goodspb.piji.session.ContextMessage;
import com.goodspb.piji.session.SessionMessage.CompactionSummary;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class CompactionPlanTest {

    private static final Instant LATER = Messages.TIME.plusSeconds(60);

    /** A message kind of an application, such as an order shown in a chat. */
    private record Order(String text) implements ContextMessage {

        @Override
        public String kind() {
            return "order";
        }

        @Override
        public List<Message> toLlm() {
            return List.of(UserMessage.of(text));
        }
    }

    private static AgentMessage system(String text) {
        return AgentMessage.of(SystemMessage.of(text));
    }

    private static CompactionPlan plan(List<AgentMessage> messages, int keepRecentTokens) {
        return CompactionPlan.of(messages, keepRecentTokens).orElseThrow();
    }

    @Test
    void keepsTheNewestTurnsAndSummarizesTheRest() {
        var messages = List.of(system("s"), user(100), assistant(100), user(100), assistant(100));

        var plan = plan(messages, 150);

        assertThat(plan.firstKept()).isEqualTo(3);
        assertThat(plan.messagesToSummarize()).isEqualTo(messages.subList(1, 3));
        assertThat(plan.splitTurn()).isFalse();
        assertThat(plan.previousSummary()).isNull();
        assertThat(plan.tokensBefore()).isEqualTo(401);
    }

    @Test
    void splitsATurnThatIsTooLongButNeverBeforeAToolResult() {
        var messages = List.of(user(50), assistant(50), user(100), toolCalls(call("c1", "read", "a.txt")),
                result("c1", 300), assistant(100));

        var plan = plan(messages, 350);

        assertThat(plan.firstKept()).isEqualTo(5);
        assertThat(plan.splitTurn()).isTrue();
        assertThat(plan.messagesToSummarize()).isEqualTo(messages.subList(0, 2));
        assertThat(plan.turnPrefixMessages()).isEqualTo(messages.subList(2, 5));
    }

    @Test
    void anApplicationsOwnMessageStartsATurnAndCountsWhatTheModelSees() {
        var order = new Order("o".repeat(400));
        assertThat(ContextTokens.estimate(order)).isEqualTo(100);

        var plan = plan(List.of(user(100), assistant(100), order, assistant(100)), 150);

        assertThat(plan.firstKept()).isEqualTo(2);
        assertThat(plan.splitTurn()).isFalse();
    }

    @Test
    void nothingToDoWhenEverythingFits() {
        assertThat(CompactionPlan.of(List.of(), 1000)).isEmpty();
        assertThat(CompactionPlan.of(List.of(system("s")), 0)).isEmpty();
        assertThat(CompactionPlan.of(List.of(user(10), assistant(10)), 1000)).isEmpty();
    }

    @Test
    void replacesTheOldPartWithTheSummaryAndMergesTheSystemMessages() {
        var messages = List.of(system("old"), user(100), assistant(100), user(100), system("new"), assistant(100));

        List<AgentMessage> compacted = plan(messages, 150).apply(messages, "summary", LATER);

        assertThat(compacted).hasSize(4);
        assertThat(compacted.getFirst()).isInstanceOfSatisfying(LlmMessage.class, first ->
                assertThat(((SystemMessage) first.message()).content()).isEqualTo("old\n\nnew"));
        assertThat(compacted.get(1)).isEqualTo(new CompactionSummary("summary", 402, LATER));
        assertThat(compacted.subList(2, 4)).containsExactly(messages.get(3), messages.get(5));
        // The same budget leaves nothing more to do.
        assertThat(CompactionPlan.of(compacted, 150)).isEmpty();
    }

    @Test
    void messagesAddedSinceThePlanAreKept() {
        var messages = List.of(user(100), assistant(100), user(100), assistant(100));
        var plan = plan(messages, 150);
        var added = user("one more");
        var grown = new ArrayList<>(messages);
        grown.add(added);

        assertThat(plan.apply(grown, "summary", LATER)).hasSize(4).last().isEqualTo(added);
    }

    @Test
    void theNextCompactionUpdatesThePreviousSummary() {
        var summary = new CompactionSummary("first", 400, LATER);
        var messages = List.of(system("s"), summary, user(100), assistant(100), user(100), assistant(100));

        var plan = plan(messages, 150);

        assertThat(plan.previousSummary()).isEqualTo("first");
        assertThat(plan.messagesToSummarize()).isEqualTo(messages.subList(2, 4));
        assertThat(plan.firstKept()).isEqualTo(4);
    }

    @Test
    void usageFromBeforeTheSummaryDoesNotMeasureTheContext() {
        var kept = assistant("a".repeat(400), 5000);

        assertThat(ContextTokens.contextSize(List.of(user(100), kept, user(10)))).isEqualTo(5010);
        assertThat(ContextTokens.contextSize(
                List.of(new CompactionSummary("s".repeat(40), 5000, LATER), kept, user(10)))).isEqualTo(120);
        assertThat(ContextTokens.contextSize(List.of(
                new CompactionSummary("s", 5000, Messages.TIME.minusSeconds(1)), kept, user(10)))).isEqualTo(5010);
    }
}
