package com.goodspb.piji.examples.http;

import static org.assertj.core.api.Assertions.assertThat;

import com.goodspb.piji.agent.AgentEvent;
import com.goodspb.piji.agent.AgentMessage;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.UserMessage;
import com.goodspb.piji.ai.provider.FauxProvider;
import java.util.List;
import org.junit.jupiter.api.Test;

class EventMapperTest {

    @Test
    void aFailedRunEndsWithAnErrorThenDone() {
        var failed = FauxProvider.failure(StopReason.ERROR, "rate limited");

        List<SseEvent> events = EventMapper.map(new AgentEvent.AgentEnd(
                List.of(AgentMessage.of(UserMessage.of("hi")), AgentMessage.of(failed))));

        assertThat(events).extracting(SseEvent::name).containsExactly("error", "done");
        assertThat(events.getFirst().data().path("message").asString()).isEqualTo("rate limited");
        assertThat(events.getLast().data().path("stopReason").asString()).isEqualTo("error");
        assertThat(events.getLast().frame()).startsWith("event: done\ndata: {").endsWith("}\n\n");
    }

    @Test
    void eventsThePageDoesNotNeedAreLeftOut() {
        assertThat(EventMapper.map(new AgentEvent.AgentStart())).isEmpty();
        assertThat(EventMapper.map(new AgentEvent.TurnStart())).isEmpty();
    }
}
