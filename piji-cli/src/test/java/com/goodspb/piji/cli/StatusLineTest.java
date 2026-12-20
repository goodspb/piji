package com.goodspb.piji.cli;

import static org.assertj.core.api.Assertions.assertThat;

import com.goodspb.piji.agent.AgentMessage;
import com.goodspb.piji.ai.Api;
import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.InputType;
import com.goodspb.piji.ai.Model;
import com.goodspb.piji.ai.ModelCost;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.ThinkingLevel;
import com.goodspb.piji.ai.Usage;
import com.goodspb.piji.ai.UsageCost;
import com.goodspb.piji.ai.UserMessage;
import com.goodspb.piji.ai.provider.FauxProvider;
import com.goodspb.piji.coding.session.SessionEntry;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class StatusLineTest {

    private static final Path HOME = Path.of("/home/me");
    private static final Model PLAIN = new Model("plain", "Plain", "p", Api.FAUX, "http://localhost:0", false,
            Set.of(InputType.TEXT), 10_000, 100, ModelCost.FREE, Map.of());

    private static AgentMessage answer(StopReason reason, Usage usage) {
        return AgentMessage.of(new AssistantMessage(List.of(new TextContent("ok")), Api.FAUX, "p", "m", usage,
                reason, null, Instant.EPOCH));
    }

    private static SessionEntry entry(AgentMessage message) {
        return new SessionEntry.MessageEntry("id", null, Instant.EPOCH, message);
    }

    private static StatusLine.Snapshot snapshot(Model model, List<AgentMessage> messages) {
        return snapshotOf(model, messages.stream().map(StatusLineTest::entry).toList());
    }

    private static StatusLine.Snapshot snapshotOf(Model model, List<SessionEntry> entries) {
        return new StatusLine.Snapshot(HOME.resolve("src/app"), HOME, "main", model, ThinkingLevel.LOW, false,
                entries, entries);
    }

    @Test
    void tokensAreFormattedAsPiDoes() {
        assertThat(List.of(999L, 1_234L, 45_600L, 1_500_000L, 12_400_000L)).map(StatusLine::tokens)
                .containsExactly("999", "1.2k", "46k", "1.5M", "12M");
    }

    @Test
    void theDirectoryIsShownUnderTheHomeDirectory() {
        assertThat(StatusLine.cwd(HOME, HOME)).isEqualTo("~");
        assertThat(StatusLine.cwd(HOME.resolve("a/b"), HOME)).isEqualTo("~/a/b");
        assertThat(StatusLine.cwd(Path.of("/srv/x"), HOME)).isEqualTo("/srv/x");
    }

    @Test
    void totalsCountEveryAnswerAndContextUseTheLastOneThatSucceeded() {
        var first = new Usage(1_000, 200, 3_000, 500, 4_700, new UsageCost(0, 0, 0, 0, 0.0123));
        var second = new Usage(1_000, 300, 0, 0, 0, new UsageCost(0, 0, 0, 0, 0.001));
        var failed = new Usage(9_000, 0, 0, 0, 9_000, UsageCost.ZERO);
        var messages = List.of(answer(StopReason.STOP, first), answer(StopReason.STOP, second),
                answer(StopReason.ERROR, failed));

        List<String> lines = new StatusLine(Theme.PLAIN).render(snapshot(FauxProvider.SCRIPTED, messages), 80);

        assertThat(lines.get(0)).isEqualTo("~/src/app (main)");
        // The cache hit rate is the last answer's; the context is 1,300 of 128k tokens, plus one for the "ok" after.
        assertThat(lines.get(1)).startsWith("↑11k ↓500 R3.0k W500 CH0.0% $0.013 1.0%/128k ")
                .endsWith("faux-1 • low").hasSize(80);
    }

    @Test
    void contextUseIsEstimatedBeforeAnAnswerAndColoredWhenNearlyFull() {
        assertThat(new StatusLine(Theme.PLAIN).render(snapshot(PLAIN, List.of()), 40).get(1))
                .isEqualTo("0.0%/10k" + " ".repeat(27) + "plain");
        // 400 characters without usage: an estimate of 100 tokens.
        var unanswered = List.of(AgentMessage.of(UserMessage.of("u".repeat(400))));
        assertThat(new StatusLine(Theme.PLAIN).render(snapshot(PLAIN, unanswered), 40).get(1))
                .startsWith("1.0%/10k");
        var full = List.of(answer(StopReason.STOP, new Usage(9_500, 0, 0, 0, 9_500, UsageCost.ZERO)));
        assertThat(new StatusLine(Theme.ANSI).render(snapshot(PLAIN, full), 40).get(1))
                .contains("\u001b[38;5;174m95.0%/10k\u001b[39m");
    }

    @Test
    void contextUseIsUnknownAfterACompactionUntilTheNextAnswer() {
        var usage = new Usage(9_000, 0, 0, 0, 9_000, UsageCost.ZERO);
        SessionEntry answer = new SessionEntry.MessageEntry("a", null, Instant.EPOCH, answer(StopReason.STOP, usage));
        SessionEntry compaction = new SessionEntry.CompactionEntry("c", "a", Instant.EPOCH, "summary", "a", 9_000,
                null, null);
        assertThat(new StatusLine(Theme.PLAIN).render(snapshotOf(PLAIN, List.of(answer, compaction)), 40).get(1))
                .contains(" ?/10k");

        var after = new Usage(2_000, 0, 0, 0, 2_000, UsageCost.ZERO);
        SessionEntry next = new SessionEntry.MessageEntry("n", "c", Instant.EPOCH.plusSeconds(1),
                answer(StopReason.STOP, after));
        assertThat(new StatusLine(Theme.PLAIN).render(snapshotOf(PLAIN, List.of(answer, compaction, next)), 40)
                .get(1)).contains(" 20.0%/10k");
    }

    @Test
    void theProviderIsShownWhenThereIsRoomAndTheModelIsCutWhenThereIsNot() {
        var withProvider = new StatusLine.Snapshot(HOME, HOME, null, PLAIN, ThinkingLevel.OFF, true, List.of(),
                List.of());

        assertThat(new StatusLine(Theme.PLAIN).render(withProvider, 30).get(1)).endsWith("(p) plain");
        assertThat(new StatusLine(Theme.PLAIN).render(withProvider, 13).get(1)).isEqualTo("0.0%/10k  pla");
    }
}
