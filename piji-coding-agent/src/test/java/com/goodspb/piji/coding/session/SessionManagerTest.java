package com.goodspb.piji.coding.session;

import com.goodspb.piji.session.SessionContext;
import com.goodspb.piji.session.SessionEntry;
import com.goodspb.piji.session.SessionException;
import com.goodspb.piji.session.SessionTreeNode;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.goodspb.piji.agent.AgentMessage;
import com.goodspb.piji.ai.Api;
import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.SystemMessage;
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.ThinkingLevel;
import com.goodspb.piji.ai.Usage;
import com.goodspb.piji.ai.UserMessage;
import com.goodspb.piji.session.SessionContext.ModelRef;
import com.goodspb.piji.session.SessionEntry.CompactionEntry;
import com.goodspb.piji.session.SessionEntry.LabelEntry;
import com.goodspb.piji.session.SessionEntry.MessageEntry;
import com.goodspb.piji.session.SessionEntry.UnknownEntry;
import com.goodspb.piji.session.SessionMessage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.node.JsonNodeFactory;

class SessionManagerTest {

    @TempDir
    Path dir;

    private int clock;

    @Test
    void fileAppearsWithTheFirstUserMessageAndReopensToTheSameTree() throws IOException {
        var session = SessionManager.create(dir.resolve("project"), dir.resolve("sessions"));
        session.appendModelChange("faux", "echo");
        session.appendThinkingLevelChange(ThinkingLevel.HIGH);
        Path file = session.sessionFile();
        assertThat(file).isNotNull();
        assertThat(file).doesNotExist();

        String u1 = session.appendMessage(user("hello"));
        assertThat(file).exists();
        session.appendMessage(assistant("hi"));
        assertThat(Files.readAllLines(file)).hasSize(5);
        assertThat(file.getFileName().toString()).matches("\\d{4}-\\d\\d-\\d\\dT\\d\\d-\\d\\d-\\d\\d-\\d{3}Z_"
                + session.sessionId() + "\\.jsonl");

        var reopened = SessionManager.open(file, dir, dir.resolve("sessions"));
        assertThat(reopened.header()).isEqualTo(session.header());
        assertThat(reopened.entries()).isEqualTo(session.entries());
        assertThat(reopened.leafId()).isEqualTo(session.leafId());
        SessionContext context = reopened.buildContext();
        assertThat(context).isEqualTo(session.buildContext());
        assertThat(context.messages()).extracting(SessionManagerTest::text).containsExactly("hello", "hi");
        assertThat(context.thinkingLevel()).isEqualTo(ThinkingLevel.HIGH);
        assertThat(context.model()).isEqualTo(new ModelRef("faux", "model-a"));
        assertThat(reopened.header().version()).isEqualTo(3);
        assertThat(reopened.cwd()).isEqualTo(dir.resolve("project").toString());
        assertThat(reopened.entry(u1)).isPresent();
    }

    @Test
    void branchingStartsANewPathInTheSameFile() {
        var session = SessionManager.create(dir, dir.resolve("sessions"));
        String u1 = session.appendMessage(user("one"));
        String a1 = session.appendMessage(assistant("two"));
        session.appendMessage(user("three"));
        session.appendMessage(assistant("four"));

        session.branch(a1);
        String u3 = session.appendMessage(user("five"));

        assertThat(session.buildContext().messages()).extracting(SessionManagerTest::text)
                .containsExactly("one", "two", "five");
        assertThat(session.children(a1)).hasSize(2);
        List<SessionTreeNode> roots = session.tree();
        assertThat(roots).singleElement().satisfies(root -> {
            assertThat(root.entry().id()).isEqualTo(u1);
            SessionTreeNode second = root.children().getFirst();
            assertThat(second.children()).extracting(node -> text(node.entry())).containsExactly("three", "five");
        });
        assertThat(session.branchPath()).extracting(SessionEntry::id).containsExactly(u1, a1, u3);

        var reopened = SessionManager.open(session.sessionFile(), dir, dir.resolve("sessions"));
        assertThat(reopened.leafId()).isEqualTo(u3);
        assertThat(reopened.buildContext()).isEqualTo(session.buildContext());

        session.resetLeaf();
        assertThat(session.buildContext().messages()).isEmpty();
    }

    @Test
    void compactionReplacesOlderHistoryWithItsSummary() {
        var session = SessionManager.inMemory(dir);
        session.appendMessage(AgentMessage.of(system("old prompt")));
        session.appendMessage(user("one"));
        session.appendMessage(assistant("two"));
        String kept = session.appendMessage(user("three"));
        session.appendMessage(AgentMessage.of(system("prompt change")));
        session.appendMessage(assistant("four"));
        session.appendCompaction("summary of one and two", kept, 1234, system("whole prompt"));
        session.appendMessage(user("five"));

        List<AgentMessage> messages = session.buildContext().messages();
        assertThat(messages).extracting(SessionManagerTest::text)
                .containsExactly("whole prompt", "summary of one and two", "three", "four", "five");
        assertThat(messages.get(1)).isInstanceOf(SessionMessage.CompactionSummary.class);
        assertThat(SessionMessage.convertToLlm(messages).get(1)).isInstanceOfSatisfying(UserMessage.class,
                user -> assertThat(((TextContent) user.content().getFirst()).text())
                        .isEqualTo(SessionMessage.COMPACTION_SUMMARY_PREFIX + "summary of one and two"
                                + SessionMessage.COMPACTION_SUMMARY_SUFFIX));

        String newerKept = session.leafId();
        session.appendCompaction("second summary", newerKept, 99, null);
        assertThat(session.buildContext().messages()).extracting(SessionManagerTest::text)
                .containsExactly("second summary", "five");
    }

    @Test
    void compactionDetailsSurviveReopening() {
        var session = SessionManager.create(dir, dir.resolve("sessions"));
        String kept = session.appendMessage(user("one"));
        session.appendMessage(assistant("two"));
        var details = JsonNodeFactory.instance.objectNode();
        details.putArray("readFiles").add("a.txt");
        details.putArray("modifiedFiles").add("b.txt");
        String compaction = session.appendCompaction("summary", kept, 10, null, details);
        String withoutDetails = session.appendCompaction("again", kept, 10, null);

        var reopened = SessionManager.open(session.sessionFile(), dir, dir.resolve("sessions"));
        assertThat(reopened.entry(compaction)).get()
                .isInstanceOfSatisfying(CompactionEntry.class,
                        entry -> assertThat(entry.details()).isEqualTo(details));
        assertThat(reopened.entry(withoutDetails)).get()
                .isInstanceOfSatisfying(CompactionEntry.class,
                        entry -> assertThat(entry.details()).isNull());
    }

    @Test
    void branchSummaryJoinsTheContextAfterTheBranchPoint() {
        var session = SessionManager.inMemory(dir);
        String u1 = session.appendMessage(user("one"));
        session.appendMessage(assistant("two"));
        String left = session.leafId();

        session.branchWithSummary(u1, "tried something");

        SessionContext context = session.buildContext();
        assertThat(context.messages()).extracting(SessionManagerTest::text).containsExactly("one", "tried something");
        assertThat(context.messages().getLast()).isEqualTo(new SessionMessage.BranchSummary(
                "tried something", left, session.entry(session.leafId()).orElseThrow().timestamp()));
        assertThatThrownBy(() -> session.appendMessage(context.messages().getLast()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void forkKeepsOneBranchAndItsLabelsInANewFile() throws IOException {
        var session = SessionManager.create(dir, dir.resolve("sessions"));
        String u1 = session.appendMessage(user("one"));
        session.appendLabelChange(u1, "start");
        String a1 = session.appendMessage(assistant("two"));
        session.appendMessage(user("three"));
        Path original = session.sessionFile();
        List<String> originalLines = Files.readAllLines(original);

        Path forked = session.fork(a1);

        assertThat(forked).isNotEqualTo(original).exists();
        assertThat(Files.readAllLines(original)).isEqualTo(originalLines);
        assertThat(session.header().parentSession()).isEqualTo(original.toString());
        assertThat(session.entries()).hasSize(3);
        assertThat(session.entries().get(1).parentId()).isEqualTo(u1);
        assertThat(session.entries().get(2)).isInstanceOfSatisfying(LabelEntry.class, label -> {
            assertThat(label.targetId()).isEqualTo(u1);
            assertThat(label.parentId()).isEqualTo(a1);
        });
        assertThat(session.label(u1)).contains("start");
        assertThat(session.buildContext().messages()).extracting(SessionManagerTest::text)
                .containsExactly("one", "two");

        var reopened = SessionManager.open(forked, dir, dir.resolve("sessions"));
        assertThat(reopened.entries()).isEqualTo(session.entries());
        assertThat(SessionManager.list(dir.resolve("sessions"))).hasSize(2);
    }

    @Test
    void labelsCanBeClearedAndNeedAnExistingEntry() {
        var session = SessionManager.inMemory(dir);
        String u1 = session.appendMessage(user("one"));
        session.appendLabelChange(u1, "mark");
        assertThat(session.tree().getFirst().label()).isEqualTo("mark");
        session.appendLabelChange(u1, "");
        assertThat(session.label(u1)).isEmpty();
        assertThatThrownBy(() -> session.appendLabelChange("nope", "x"))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("Entry nope not found");
        assertThatThrownBy(() -> session.branch("nope")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void unknownEntriesAndMalformedLinesAreToleratedAndPreserved() throws IOException {
        Path file = dir.resolve("pi.jsonl");
        Files.writeString(file, String.join("\n",
                "{\"type\":\"session\",\"version\":3,\"id\":\"s1\",\"timestamp\":\"2026-01-02T03:04:05.006Z\","
                        + "\"cwd\":\"/work\"}",
                "{\"type\":\"message\",\"id\":\"a\",\"parentId\":null,\"timestamp\":\"2026-01-02T03:04:06.000Z\","
                        + "\"message\":{\"role\":\"user\",\"content\":\"plain text\",\"timestamp\":5}}",
                "not json",
                "",
                "{\"type\":\"usage\",\"id\":\"b\",\"parentId\":\"a\",\"timestamp\":\"2026-01-02T03:04:07.000Z\","
                        + "\"kind\":\"cache_warm\"}",
                "{\"type\":\"message\",\"id\":\"c\",\"parentId\":\"b\",\"timestamp\":\"2026-01-02T03:04:08.000Z\","
                        + "\"message\":{\"role\":\"hookMessage\",\"command\":\"ls\"}}"));

        var session = SessionManager.open(file, dir, dir.resolve("sessions"));

        assertThat(session.cwd()).isEqualTo("/work");
        assertThat(session.entries()).extracting(SessionEntry::id).containsExactly("a", "b", "c");
        assertThat(session.entries().get(1)).isInstanceOf(UnknownEntry.class);
        assertThat(session.entries().get(2)).isInstanceOf(UnknownEntry.class);
        assertThat(session.buildContext().messages()).extracting(SessionManagerTest::text)
                .containsExactly("plain text");
        assertThat(Files.readString(file)).endsWith("\n");

        session.appendMessage(user("next"));
        List<String> lines = Files.readAllLines(file);
        assertThat(lines.get(4)).contains("\"kind\":\"cache_warm\"");
        assertThat(lines.getLast()).contains("\"parentId\":\"c\"");

        session.fork("c");
        assertThat(session.entries().get(1)).isInstanceOfSatisfying(UnknownEntry.class,
                unknown -> assertThat(unknown.raw().get("kind").asString()).isEqualTo("cache_warm"));
    }

    @Test
    void openRejectsOtherFilesAndOlderFormatsButInitializesEmptyOnes() throws IOException {
        Path notSession = Files.writeString(dir.resolve("notes.jsonl"), "{\"hello\":1}\n");
        assertThatThrownBy(() -> SessionManager.open(notSession, dir, dir))
                .isInstanceOf(SessionException.class).hasMessageContaining("not a valid piji session");

        Path old = Files.writeString(dir.resolve("old.jsonl"),
                "{\"type\":\"session\",\"id\":\"x\",\"timestamp\":\"2025-01-01T00:00:00.000Z\",\"cwd\":\"/w\"}\n");
        assertThatThrownBy(() -> SessionManager.open(old, dir, dir))
                .isInstanceOf(SessionException.class).hasMessageContaining("version 1");

        Path empty = Files.createFile(dir.resolve("empty.jsonl"));
        var session = SessionManager.open(empty, dir.resolve("project"), dir);
        assertThat(Files.readAllLines(empty)).singleElement().asString()
                .contains("\"type\":\"session\"", "\"version\":3", session.sessionId());

        Path missing = dir.resolve("new/explicit.jsonl");
        var fresh = SessionManager.open(missing, dir, dir);
        assertThat(fresh.sessionFile()).isEqualTo(missing);
        fresh.appendMessage(user("hi"));
        assertThat(missing).exists();
    }

    @Test
    void listAndContinueRecentFindTheSessionsOfADirectory() throws IOException {
        Path sessions = dir.resolve("sessions");
        assertThat(SessionManager.list(sessions)).isEmpty();

        var first = SessionManager.create(dir, sessions);
        first.appendMessage(user("first question"));
        first.appendMessage(assistant("first answer"));
        var second = SessionManager.create(dir, sessions);
        second.appendMessage(user("second question"));
        Files.setLastModifiedTime(first.sessionFile(), java.nio.file.attribute.FileTime.fromMillis(1_000));
        Files.writeString(sessions.resolve("junk.jsonl"), "garbage\n");
        SessionManager.create(dir, sessions).appendThinkingLevelChange(ThinkingLevel.LOW);

        List<SessionInfo> infos = SessionManager.list(sessions);
        assertThat(infos).extracting(SessionInfo::firstMessage).containsExactly("second question", "first question");
        SessionInfo info = infos.get(1);
        assertThat(info.messageCount()).isEqualTo(2);
        assertThat(info.allMessagesText()).isEqualTo("first question first answer");
        assertThat(info.modified()).isEqualTo(Instant.ofEpochMilli(2_000));
        assertThat(info.cwd()).isEqualTo(dir.toString());

        var continued = SessionManager.continueRecent(dir, sessions);
        assertThat(continued.sessionId()).isEqualTo(second.sessionId());

        var none = SessionManager.continueRecent(dir, dir.resolve("other"));
        assertThat(none.entries()).isEmpty();
    }

    @Test
    void inMemorySessionsNeverTouchTheDisk() {
        var session = SessionManager.inMemory(dir);
        session.appendMessage(user("hi"));
        String id = session.appendMessage(assistant("hello"));
        assertThat(session.isPersisted()).isFalse();
        assertThat(session.sessionFile()).isNull();
        assertThat(session.fork(id)).isNull();
        assertThat(session.entries()).hasSize(2);
        assertThat(dir).isEmptyDirectory();
    }

    @Test
    void defaultSessionDirEncodesTheWorkingDirectoryLikePi() {
        assertThat(SessionManager.defaultSessionDir(Path.of("/home/u/.piji"), Path.of("/work/my-app")))
                .isEqualTo(Path.of("/home/u/.piji/sessions/--work-my-app--"));
    }

    private AgentMessage user(String text) {
        return AgentMessage.of(new UserMessage(List.of(new TextContent(text)), tick()));
    }

    private AgentMessage assistant(String text) {
        return AgentMessage.of(new AssistantMessage(List.of(new TextContent(text)), Api.FAUX, "faux", "model-a",
                Usage.EMPTY, StopReason.STOP, null, tick()));
    }

    private static SystemMessage system(String preamble) {
        var sections = new LinkedHashMap<String, String>();
        sections.put("preamble", preamble);
        return new SystemMessage("", sections, List.of(), List.of(), Instant.EPOCH);
    }

    private Instant tick() {
        return Instant.ofEpochMilli(++clock * 1000L);
    }

    private static String text(SessionEntry entry) {
        return text(((MessageEntry) entry).message());
    }

    private static String text(AgentMessage message) {
        return switch (message) {
            case SessionMessage.CompactionSummary summary -> summary.summary();
            case SessionMessage.BranchSummary summary -> summary.summary();
            default -> {
                var llm = SessionMessage.convertToLlm(List.of(message)).getFirst();
                yield switch (llm) {
                    case UserMessage user -> ((TextContent) user.content().getFirst()).text();
                    case AssistantMessage assistant -> assistant.text();
                    case SystemMessage system -> system.sections().get("preamble");
                    default -> throw new AssertionError(llm);
                };
            }
        };
    }
}
