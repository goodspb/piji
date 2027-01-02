package com.goodspb.piji.examples.chat;

import static org.assertj.core.api.Assertions.assertThat;

import com.goodspb.piji.agent.LlmMessage;
import com.goodspb.piji.ai.PijiAi;
import com.goodspb.piji.ai.SystemMessage;
import com.goodspb.piji.session.Session;
import com.goodspb.piji.session.SessionAgent;
import com.goodspb.piji.session.SessionEntry.CompactionEntry;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

@Timeout(value = 30, unit = TimeUnit.SECONDS)
class ChatAgentTest {

    private static final Clock FRIDAY = Clock.fixed(Instant.parse("2027-01-01T12:00:00Z"), ZoneOffset.UTC);
    private static final Clock SATURDAY = Clock.fixed(Instant.parse("2027-01-02T12:00:00Z"), ZoneOffset.UTC);

    @TempDir
    Path dir;

    /** A new store each time, as after a restart. */
    private SessionAgent open(Clock clock) {
        return ChatAgent.open(PijiAi.builder().provider(OfflineModel.provider()).build(), OfflineModel.MODEL,
                OfflineModel.COMPACTION, Session.open(new FileSessionStore(dir), "chat-1"), "Ann", clock);
    }

    private static String say(SessionAgent agent, boolean ends, String... lines) throws IOException {
        var printed = new ByteArrayOutputStream();
        boolean ended = ChatAgent.chat(agent, new BufferedReader(new StringReader(String.join("\n", lines))),
                new PrintStream(printed, true, StandardCharsets.UTF_8));
        assertThat(ended).isEqualTo(ends);
        return printed.toString(StandardCharsets.UTF_8);
    }

    @Test
    void goesOnAfterARestart() throws IOException {
        String first = say(open(FRIDAY), true, "Where is order 1001?", "", "/quit", "not read");
        assertThat(first).contains("[order_status {\"order\":\"1001\"}]", "Order 1001: shipped yesterday")
                .doesNotContain("earlier message");

        SessionAgent restarted = open(SATURDAY);
        assertThat(say(restarted, true, "Thanks")).contains("I see 1 earlier message(s)");

        // Only the date changed, so only the date was sent again.
        var system = restarted.state().messages().stream()
                .filter(message -> message instanceof LlmMessage(SystemMessage s))
                .map(message -> (SystemMessage) ((LlmMessage) message).message()).toList();
        assertThat(system).hasSize(2);
        assertThat(system.getFirst().sections()).containsOnlyKeys("role", "customer", "today");
        assertThat(system.getLast().sections()).containsOnlyKeys("today")
                .containsEntry("today", "<today>\n2027-01-02\n</today>");
    }

    @Test
    void aChatLongerThanTheWindowIsSummarizedAndGoesOn() throws IOException {
        SessionAgent agent = open(FRIDAY);
        String printed = say(agent, true, "Where is order 1001?", "And order 1003?");
        printed += say(agent, true, Collections.nCopies(30, "I have another question about delivery times")
                .toArray(String[]::new));

        assertThat(printed).contains("[summarized the chat so far:", "## Orders looked up\n1001, 1003",
                "I see a summary and ").doesNotContain("error:");
        var compactions = agent.session().entries().stream().filter(CompactionEntry.class::isInstance).toList();
        assertThat(compactions).hasSizeGreaterThan(1);
        // The orders come from code, so the last summary still has them.
        assertThat(((CompactionEntry) compactions.getLast()).summary()).endsWith("1001, 1003");

        assertThat(say(open(FRIDAY), true, "Still there?")).contains("I see a summary and ");
    }

    @Test
    void summarizesOnRequest() throws IOException {
        SessionAgent agent = open(FRIDAY);
        assertThat(say(agent, true, "/compact")).contains("[Compaction failed: Nothing to compact");
        say(agent, true, "x".repeat(400), "y".repeat(400));
        assertThat(say(agent, true, "/compact")).contains("[summarized the chat so far:");
    }

    @Test
    void stopsWhenTheChatWasContinuedElsewhere() throws IOException {
        SessionAgent here = open(FRIDAY);
        say(open(FRIDAY), true, "From my phone");

        assertThat(say(here, false, "From my laptop", "not read"))
                .contains("The chat could not be stored: Chat chat-1 was continued elsewhere");
        assertThat(say(open(FRIDAY), true, "From my laptop")).contains("I see 1 earlier message(s)");
    }
}
