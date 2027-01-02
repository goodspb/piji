package com.goodspb.piji.session;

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
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SessionTest {

    private static final Instant TIME = Instant.ofEpochMilli(1_700_000_000_123L);

    /** A store that keeps JSON text, as a database would. */
    private static final class JsonStore implements SessionStore {

        private final Map<String, List<String>> rows = new HashMap<>();

        @Override
        public List<SessionEntry> load(String sessionId) {
            return rows.getOrDefault(sessionId, List.of()).stream().map(SessionEntryCodec.DEFAULT::read).toList();
        }

        @Override
        public void append(String sessionId, int position, List<SessionEntry> entries) {
            List<String> session = rows.computeIfAbsent(sessionId, id -> new ArrayList<>());
            if (session.size() != position) {
                throw new SessionException("conflict at " + position);
            }
            entries.forEach(entry -> session.add(SessionEntryCodec.DEFAULT.write(entry)));
        }
    }

    private static AgentMessage user(String text) {
        return AgentMessage.of(new UserMessage(List.of(new TextContent(text)), TIME));
    }

    private static AgentMessage assistant(String text) {
        return AgentMessage.of(new AssistantMessage(List.of(new TextContent(text)), Api.FAUX, "faux", "model-a",
                Usage.EMPTY, StopReason.STOP, null, TIME));
    }

    @Test
    void reopensFromStoredJsonToTheSameTree() {
        var store = new JsonStore();
        var session = Session.open(store, "chat-1");
        assertThat(session.entries()).isEmpty();
        session.appendThinkingLevelChange(ThinkingLevel.HIGH);
        session.appendMessage(user("one"));
        String reply = session.appendMessage(assistant("two"));
        session.appendMessage(user("dead end"));
        session.branchWithSummary(reply, "tried something");
        session.appendLabelChange(reply, "good");
        session.appendCompaction("summary", reply, 99,
                new SystemMessage("prompt", new LinkedHashMap<>(), List.of(), List.of(), TIME));
        session.appendMessage(user("three"));

        var reopened = Session.open(store, "chat-1");

        assertThat(reopened.entries()).isEqualTo(session.entries());
        assertThat(reopened.leafId()).isEqualTo(session.leafId());
        assertThat(reopened.tree()).isEqualTo(session.tree());
        assertThat(reopened.label(reply)).contains("good");
        assertThat(reopened.buildContext()).isEqualTo(session.buildContext());
        assertThat(reopened.buildContext().thinkingLevel()).isEqualTo(ThinkingLevel.HIGH);
        assertThat(reopened.buildContext().messages()).endsWith(user("three")).contains(assistant("two"))
                .doesNotContain(user("one"), user("dead end"));
    }

    @Test
    void aSecondWriterFailsInsteadOfForkingTheConversation() {
        var store = new InMemorySessionStore();
        Session.open(store, "chat-1").appendMessage(user("one"));
        var first = Session.open(store, "chat-1");
        var second = Session.open(store, "chat-1");
        first.appendMessage(assistant("two"));
        var before = second.entries();

        assertThatThrownBy(() -> second.appendMessage(assistant("also two"))).isInstanceOf(SessionException.class)
                .hasMessageContaining("chat-1").hasMessageContaining("another writer");

        assertThat(second.entries()).isEqualTo(before);
        assertThat(second.leafId()).isEqualTo(before.getLast().id());
        assertThat(store.load("chat-1")).isEqualTo(first.entries());
    }

    @Test
    void aFailedWriteLeavesTheSessionUnchanged() {
        var failing = new boolean[1];
        var store = new SessionStore() {
            private final InMemorySessionStore memory = new InMemorySessionStore();

            @Override
            public List<SessionEntry> load(String sessionId) {
                return memory.load(sessionId);
            }

            @Override
            public void append(String sessionId, int position, List<SessionEntry> entries) {
                if (failing[0]) {
                    throw new IllegalStateException("database is down");
                }
                memory.append(sessionId, position, entries);
            }
        };
        var session = Session.open(store, "chat-1");
        String root = session.appendMessage(user("one"));
        String leaf = session.appendMessage(assistant("two"));
        failing[0] = true;

        assertThatThrownBy(() -> session.appendMessage(user("lost"))).hasMessage("database is down");
        assertThatThrownBy(() -> session.appendLabelChange(root, "lost")).hasMessage("database is down");
        assertThatThrownBy(() -> session.branchWithSummary(root, "lost")).hasMessage("database is down");

        assertThat(session.entries()).hasSize(2);
        assertThat(session.leafId()).isEqualTo(leaf);
        assertThat(session.label(root)).isEmpty();
        failing[0] = false;
        String next = session.appendMessage(user("three"));
        assertThat(session.entry(next)).get().extracting(SessionEntry::parentId).isEqualTo(leaf);
    }

    @Test
    void aForkIsANewSessionHoldingOneBranch() {
        var store = new InMemorySessionStore();
        var session = Session.open(store, "chat-1");
        String one = session.appendMessage(user("one"));
        session.appendLabelChange(one, "start");
        String two = session.appendMessage(assistant("two"));
        session.appendMessage(user("three"));
        var before = session.entries();

        var fork = session.fork(two, "chat-2");
        fork.appendMessage(user("other three"));

        assertThat(fork.id()).isEqualTo("chat-2");
        assertThat(fork.label(one)).contains("start");
        assertThat(fork.buildContext().messages())
                .containsExactly(user("one"), assistant("two"), user("other three"));
        assertThat(Session.open(store, "chat-2").entries()).isEqualTo(fork.entries());
        assertThat(session.entries()).isEqualTo(before).isEqualTo(store.load("chat-1"));
        assertThatThrownBy(() -> session.fork(two, "chat-2")).isInstanceOf(SessionException.class);
        assertThatThrownBy(() -> session.fork("nope", "chat-3")).isInstanceOf(IllegalArgumentException.class);
    }
}
