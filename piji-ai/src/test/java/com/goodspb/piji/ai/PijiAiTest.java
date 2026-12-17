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

    /** Records the key each request arrives with. */
    private static final class KeyRecorder implements ApiProvider {
        final List<String> keys = new ArrayList<>();

        @Override
        public Api api() {
            return Api.FAUX;
        }

        @Override
        public AssistantEventStream stream(Model model, Context context, StreamOptions options) {
            keys.add(String.valueOf(options.apiKey()));
            return new FauxProvider().stream(FauxProvider.ECHO, context, options);
        }
    }

    @Test
    void apiKeyComesFromOptionsThenEnvironmentThenResolver() {
        var recorder = new KeyRecorder();
        var resolverCalls = new ArrayList<String>();
        var ai = PijiAi.builder()
                .provider(recorder)
                .environment(name -> name.equals("FAUX_API_KEY") ? "from-env" : null)
                .apiKeys(provider -> {
                    resolverCalls.add(provider);
                    return "from-resolver";
                })
                .build();
        var noEnv = PijiAi.builder()
                .provider(recorder)
                .environment(name -> null)
                .apiKeys(provider -> "from-resolver")
                .build();

        ai.complete(FauxProvider.ECHO, ask("a"), StreamOptions.defaults().withApiKey("explicit"));
        ai.complete(FauxProvider.ECHO, ask("b"));
        noEnv.complete(FauxProvider.ECHO, ask("c"));

        assertThat(recorder.keys).containsExactly("explicit", "from-env", "from-resolver");
        assertThat(resolverCalls).isEmpty();
    }

    @Test
    void missingKeyStaysMissing() {
        var recorder = new KeyRecorder();

        PijiAi.builder().provider(recorder).environment(name -> null).build().complete(FauxProvider.ECHO, ask("a"));

        assertThat(recorder.keys).containsExactly("null");
    }

    @Test
    void throwingResolverEndsTheStreamWithAnError() {
        var ai = PijiAi.builder()
                .provider(new KeyRecorder())
                .environment(name -> null)
                .apiKeys(provider -> {
                    throw new IllegalStateException("vault down");
                })
                .build();

        var reply = ai.complete(FauxProvider.ECHO, ask("a"));

        assertThat(reply.stopReason()).isEqualTo(StopReason.ERROR);
        assertThat(reply.errorMessage()).isEqualTo("API key resolver failed for faux: vault down");
    }
}
