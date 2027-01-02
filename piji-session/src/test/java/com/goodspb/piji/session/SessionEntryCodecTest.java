package com.goodspb.piji.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.goodspb.piji.agent.AgentMessage;
import com.goodspb.piji.agent.AppMessage;
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.UserMessage;
import com.goodspb.piji.session.SessionEntry.MessageEntry;
import com.goodspb.piji.session.SessionEntry.UnknownEntry;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.JsonNodeFactory;

class SessionEntryCodecTest {

    private static final Instant TIME = Instant.ofEpochMilli(1_700_000_000_120L);

    private record Order(int number) implements AppMessage {

        static final AppMessageCodec<Order> CODEC = new AppMessageCodec<>("order", Order.class,
                order -> JsonNodeFactory.instance.objectNode().put("number", order.number()),
                node -> new Order(node.path("number").asInt()));

        @Override
        public String kind() {
            return "order";
        }
    }

    private static MessageEntry entry(AgentMessage message) {
        return new MessageEntry("a1", null, TIME, message);
    }

    @Test
    void writesOneLineOfASessionFile() {
        var codec = SessionEntryCodec.DEFAULT;
        var entry = entry(AgentMessage.of(new UserMessage(List.of(new TextContent("hi\nthere")), TIME)));

        String json = codec.write(entry);

        assertThat(json).isEqualTo("{\"type\":\"message\",\"id\":\"a1\",\"parentId\":null,"
                + "\"timestamp\":\"2023-11-14T22:13:20.120Z\",\"message\":{\"role\":\"user\","
                + "\"content\":[{\"type\":\"text\",\"text\":\"hi\\nthere\"}],\"timestamp\":1700000000120}}");
        assertThat(codec.read(json)).isEqualTo(entry);
    }

    @Test
    void anApplicationsMessagesAreStoredOnceRegistered() {
        var codec = SessionEntryCodec.DEFAULT.withMessages(Order.CODEC);
        var entry = entry(new Order(42));

        String json = codec.write(entry);

        assertThat(json).contains("\"message\":{\"role\":\"order\",\"number\":42}");
        assertThat(codec.read(json)).isEqualTo(entry);
        // Losing the message silently would show only after a restart.
        assertThatThrownBy(() -> SessionEntryCodec.DEFAULT.write(entry))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("order");
    }

    @Test
    void entriesItDoesNotKnowAreWrittenBackUnchanged() {
        var codec = SessionEntryCodec.DEFAULT;
        String order = SessionEntryCodec.DEFAULT.withMessages(Order.CODEC).write(entry(new Order(42)));
        String other = "{\"type\":\"usage\",\"id\":\"b\",\"parentId\":\"a\",\"extra\":[1,2]}";

        assertThat(codec.read(order)).isInstanceOf(UnknownEntry.class);
        assertThat(codec.write(codec.read(order))).isEqualTo(order);
        assertThat(codec.write(codec.read(other))).isEqualTo(other);
    }

    @Test
    void rejectsWhatIsNotAnEntry() {
        for (String json : List.of("", "not json", "[]", "{\"type\":\"message\"}")) {
            assertThatThrownBy(() -> SessionEntryCodec.DEFAULT.read(json)).as(json)
                    .isInstanceOf(SessionException.class);
        }
    }
}
