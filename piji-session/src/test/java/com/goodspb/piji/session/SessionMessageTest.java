package com.goodspb.piji.session;

import static org.assertj.core.api.Assertions.assertThat;

import com.goodspb.piji.agent.AgentMessage;
import com.goodspb.piji.agent.AppMessage;
import com.goodspb.piji.ai.Message;
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.UserMessage;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class SessionMessageTest {

    private static final Instant TIME = Instant.parse("2027-01-02T03:04:05Z");

    /** A message of an application, which decides itself what the model sees. */
    private record Note(String text, boolean hidden) implements ContextMessage {
        @Override
        public String kind() {
            return "note";
        }

        @Override
        public List<Message> toLlm() {
            return hidden ? List.of() : List.of(user("note: " + text));
        }
    }

    /** A message that is only for the application's UI. */
    private record Notice() implements AppMessage {
        @Override
        public String kind() {
            return "notice";
        }
    }

    @Test
    void sessionMessagesBecomeUserMessages() {
        var content = List.<com.goodspb.piji.ai.UserContent>of(new TextContent("fyi"));

        List<Message> converted = SessionMessage.convertToLlm(List.of(
                new SessionMessage.CustomMessage("ext", content, true, null, TIME),
                new SessionMessage.BranchSummary("side quest", "root", TIME),
                new SessionMessage.CompactionSummary("earlier work", 5000, TIME)));

        assertThat(converted).containsExactly(
                user("fyi"),
                user("The following is a summary of a branch that this conversation came back from:\n\n"
                        + "<summary>\nside quest</summary>"),
                user("The conversation history before this point was compacted into the following summary:\n\n"
                        + "<summary>\nearlier work\n</summary>"));
    }

    @Test
    void modelMessagesStayAndOtherMessagesDecideForThemselves() {
        List<AgentMessage> transcript = List.of(
                AgentMessage.of(user("hi")), new Notice(), new Note("seen", false), new Note("unseen", true));

        assertThat(SessionMessage.convertToLlm(transcript)).containsExactly(user("hi"), user("note: seen"));
    }

    private static UserMessage user(String text) {
        return new UserMessage(List.of(new TextContent(text)), TIME);
    }
}
