package com.goodspb.piji.ai;

import static org.assertj.core.api.Assertions.assertThat;

import com.goodspb.piji.ai.provider.FauxProvider;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(10)
class PijiAiTest {

    private static Context ask(String text) {
        return Context.of("Be brief.", List.of(), List.of(UserMessage.of(text)));
    }

    @Test
    void defaultsCompleteWithTheEchoModel() {
        var reply = PijiAi.defaults().complete(FauxProvider.ECHO, ask("hello piji"));

        assertThat(reply.stopReason()).isEqualTo(StopReason.STOP);
        assertThat(reply.text()).isEqualTo("hello piji");
        assertThat(reply.usage().input()).isPositive();
    }

    @Test
    void streamEndsWithDone() {
        var events = new ArrayList<AssistantEvent>();
        try (var stream = PijiAi.defaults().stream(FauxProvider.ECHO, ask("hi"), StreamOptions.defaults())) {
            stream.forEach(events::add);
        }

        assertThat(events.get(0)).isInstanceOf(AssistantEvent.Start.class);
        assertThat(events.get(events.size() - 1)).isInstanceOf(AssistantEvent.Done.class);
    }

    @Test
    void registeredProviderReplacesTheBuiltIn() {
        var scripted = new FauxProvider().enqueue(FauxProvider.text("scripted"));
        var ai = PijiAi.builder().builtIns().provider(scripted).build();

        assertThat(ai.complete(FauxProvider.SCRIPTED, ask("hi")).text()).isEqualTo("scripted");
        assertThat(ai.provider(Api.FAUX)).containsSame(scripted);
        assertThat(PijiAi.defaults().provider(Api.FAUX)).isNotSameAs(ai.provider(Api.FAUX));
    }

    @Test
    void missingProviderEndsTheStreamWithAnError() {
        var reply = PijiAi.builder().build().complete(FauxProvider.ECHO, ask("hi"));

        assertThat(reply.stopReason()).isEqualTo(StopReason.ERROR);
        assertThat(reply.errorMessage()).isEqualTo("No provider registered for API faux");
    }

    @Test
    void throwingProviderIsTurnedIntoAnErrorStream() {
        ApiProvider broken = new ApiProvider() {
            @Override
            public Api api() {
                return Api.FAUX;
            }

            @Override
            public AssistantEventStream stream(Model model, Context context, StreamOptions options) {
                throw new IllegalStateException("bug in provider");
            }
        };

        var reply = PijiAi.builder().provider(broken).build().complete(FauxProvider.ECHO, ask("hi"));

        assertThat(reply.stopReason()).isEqualTo(StopReason.ERROR);
        assertThat(reply.errorMessage()).isEqualTo("IllegalStateException: bug in provider");
    }
}
