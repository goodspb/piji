package com.goodspb.piji.coding.compaction;

import static com.goodspb.piji.coding.compaction.Messages.assistant;
import static com.goodspb.piji.coding.compaction.Messages.call;
import static com.goodspb.piji.coding.compaction.Messages.result;
import static com.goodspb.piji.coding.compaction.Messages.toolCalls;
import static com.goodspb.piji.coding.compaction.Messages.user;
import static org.assertj.core.api.Assertions.assertThat;

import com.goodspb.piji.agent.AgentMessage;
import com.goodspb.piji.ai.SystemMessage;
import com.goodspb.piji.coding.session.SessionManager;
import com.goodspb.piji.session.compaction.CompactionPreparation;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CompactionPreparationTest {

    @TempDir
    Path dir;

    private CompactionPreparation prepare(SessionManager session, int keepRecentTokens) {
        return CompactionPreparation.prepare(session.branchPath(), keepRecentTokens).orElseThrow();
    }

    private static FileOperations files(CompactionPreparation preparation) {
        var messages = new ArrayList<>(preparation.messagesToSummarize());
        messages.addAll(preparation.turnPrefixMessages());
        return FileOperations.of(messages, preparation.previousDetails());
    }

    @Test
    void keepsTheNewestTurnsAndSummarizesTheRest() {
        var session = SessionManager.inMemory(dir);
        AgentMessage u1 = user(100);
        AgentMessage a1 = assistant(100);
        session.appendMessage(u1);
        session.appendMessage(a1);
        String u2 = session.appendMessage(user(100));
        session.appendMessage(assistant(100));

        var preparation = prepare(session, 150);

        assertThat(preparation.firstKeptEntryId()).isEqualTo(u2);
        assertThat(preparation.messagesToSummarize()).containsExactly(u1, a1);
        assertThat(preparation.splitTurn()).isFalse();
        assertThat(preparation.turnPrefixMessages()).isEmpty();
        assertThat(preparation.tokensBefore()).isEqualTo(400);
        assertThat(preparation.previousSummary()).isNull();
    }

    @Test
    void cutsInsideALongTurnAndSummarizesItsStartSeparately() {
        var session = SessionManager.inMemory(dir);
        AgentMessage u0 = user(50);
        session.appendMessage(u0);
        session.appendMessage(assistant(50));
        AgentMessage u1 = user(100);
        AgentMessage calls = toolCalls(call("c1", "read", "a.txt"));
        AgentMessage read = result("c1", 300);
        session.appendMessage(u1);
        session.appendMessage(calls);
        session.appendMessage(read);
        String reply = session.appendMessage(assistant(100));

        var preparation = prepare(session, 350);

        // The tool result alone passes the budget, so the cut moves forward to the reply, never onto the result.
        assertThat(preparation.firstKeptEntryId()).isEqualTo(reply);
        assertThat(preparation.splitTurn()).isTrue();
        assertThat(preparation.turnPrefixMessages()).containsExactly(u1, calls, read);
        assertThat(preparation.messagesToSummarize()).hasSize(2).first().isEqualTo(u0);
        assertThat(files(preparation).readFiles()).containsExactly("a.txt");
    }

    @Test
    void neverCutsOnAToolResult() {
        var session = SessionManager.inMemory(dir);
        session.appendMessage(user(10));
        String calls = session.appendMessage(toolCalls(call("c1", "read", "a.txt")));
        session.appendMessage(result("c1", 100));

        var preparation = prepare(session, 50);

        assertThat(preparation.firstKeptEntryId()).isEqualTo(calls);
        assertThat(preparation.splitTurn()).isTrue();
    }

    @Test
    void stateEntriesJustBeforeTheCutStayWithTheKeptPart() {
        var session = SessionManager.inMemory(dir);
        session.appendMessage(user(100));
        session.appendMessage(assistant(100));
        String change = session.appendModelChange("faux", "other");
        session.appendMessage(user(100));
        session.appendMessage(assistant(100));

        assertThat(prepare(session, 150).firstKeptEntryId()).isEqualTo(change);
    }

    @Test
    void nothingToDoWhenEverythingFits() {
        var session = SessionManager.inMemory(dir);
        session.appendMessage(user(10));
        session.appendMessage(assistant(10));

        assertThat(CompactionPreparation.prepare(session.branchPath(), 1000)).isEmpty();
        assertThat(CompactionPreparation.prepare(List.of(), 1000)).isEmpty();
    }

    @Test
    void nothingToDoRightAfterACompaction() {
        var session = SessionManager.inMemory(dir);
        String u1 = session.appendMessage(user(100));
        session.appendMessage(assistant(100));
        session.appendCompaction("summary", u1, 200, null);

        assertThat(CompactionPreparation.prepare(session.branchPath(), 10)).isEmpty();
    }

    @Test
    void aLaterCompactionUpdatesThePreviousSummaryAndCarriesItsFiles() {
        var session = SessionManager.inMemory(dir);
        session.appendMessage(user(100));
        session.appendMessage(assistant(100));
        String kept = session.appendMessage(user(100));
        AgentMessage keptReply = assistant(100);
        session.appendMessage(keptReply);
        var details = new FileOperations(List.of("old.txt"), List.of()).details();
        session.appendCompaction("first summary", kept, 400, null, details);
        String newest = session.appendMessage(user(100));
        session.appendMessage(assistant(100));

        var preparation = prepare(session, 150);

        assertThat(preparation.previousSummary()).isEqualTo("first summary");
        assertThat(preparation.firstKeptEntryId()).isEqualTo(newest);
        // Only what the first compaction kept is summarized again; its summary is the previous summary.
        assertThat(preparation.messagesToSummarize()).hasSize(2).last().isEqualTo(keptReply);
        assertThat(files(preparation).readFiles()).containsExactly("old.txt");
    }

    @Test
    void measuresTheContextWithTheNewestUsage() {
        var session = SessionManager.inMemory(dir);
        session.appendMessage(AgentMessage.of(SystemMessage.of("s".repeat(400))));
        session.appendMessage(user(100));
        session.appendMessage(assistant("a".repeat(400), 5000));
        session.appendMessage(user(100));
        session.appendMessage(assistant(100));

        var preparation = prepare(session, 150);

        assertThat(preparation.tokensBefore()).isEqualTo(5200);
        assertThat(preparation.messagesToSummarize()).noneMatch(m -> m.equals(AgentMessage.of(
                SystemMessage.of("s".repeat(400)))));
    }

    @Test
    void ignoresUsageFromBeforeTheLastCompaction() {
        var session = SessionManager.inMemory(dir);
        session.appendMessage(user(100));
        String kept = session.appendMessage(assistant("a".repeat(400), 5000));
        session.appendCompaction("s".repeat(40), kept, 5000, SystemMessage.of("p".repeat(80)));
        session.appendMessage(user(100));
        session.appendMessage(assistant(100));

        var preparation = prepare(session, 150);

        // system 20 + summary 10 + kept reply 100 + user 100 + reply 100
        assertThat(preparation.tokensBefore()).isEqualTo(330);
    }

    @Test
    void anOlderCompactionInTheKeptRangeTakesNoRoom() {
        var session = SessionManager.inMemory(dir);
        String kept = session.appendMessage(user(100));
        String reply = session.appendMessage(assistant(100));
        session.appendCompaction("first", kept, 200, SystemMessage.of("p".repeat(1600)));
        session.appendMessage(user(100));
        session.appendCompaction("second", kept, 300, null);
        session.appendMessage(user(100));
        session.appendMessage(assistant(100));

        // The three newest messages take 300; the first compaction between them and the reply is not in the context.
        assertThat(prepare(session, 350).firstKeptEntryId()).isEqualTo(reply);
    }
}
