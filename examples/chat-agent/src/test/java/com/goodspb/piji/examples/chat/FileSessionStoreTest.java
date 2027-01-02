package com.goodspb.piji.examples.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.goodspb.piji.session.Session;
import com.goodspb.piji.session.SessionException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FileSessionStoreTest {

    @TempDir
    Path dir;

    @Test
    void readsBackWhatWasWritten() {
        var store = new FileSessionStore(dir.resolve("chats"));
        assertThat(store.load("a")).isEmpty();
        var session = Session.open(store, "a");
        session.appendModelChange("faux", "one");
        session.appendModelChange("faux", "two");

        assertThat(new FileSessionStore(dir.resolve("chats")).load("a")).isEqualTo(session.entries()).hasSize(2);
        assertThat(store.load("b")).isEmpty();
    }

    @Test
    void rejectsAWriterThatMissedAnEntry() {
        var store = new FileSessionStore(dir);
        var first = Session.open(store, "a");
        var second = Session.open(store, "a");
        first.appendModelChange("faux", "one");

        assertThatThrownBy(() -> second.appendModelChange("faux", "two")).isInstanceOf(SessionException.class)
                .hasMessageContaining("continued elsewhere");
        assertThatThrownBy(() -> store.append("a", 5, List.of())).isInstanceOf(SessionException.class);
        assertThat(store.load("a")).isEqualTo(first.entries());
    }

    @Test
    void dropsALineACrashCutShort() throws IOException {
        var store = new FileSessionStore(dir);
        Session.open(store, "a").appendModelChange("faux", "one");
        Files.writeString(dir.resolve("a.jsonl"), "{\"type\":\"mod", StandardOpenOption.APPEND);

        var reopened = Session.open(store, "a");
        reopened.appendModelChange("faux", "two");

        assertThat(store.load("a")).isEqualTo(reopened.entries()).hasSize(2);
    }

    @Test
    void anIdCannotLeaveTheDirectory() {
        var store = new FileSessionStore(dir);
        for (String id : List.of("../a", "a/b", "", "a.b")) {
            assertThatThrownBy(() -> store.load(id)).isInstanceOf(IllegalArgumentException.class);
        }
    }
}
