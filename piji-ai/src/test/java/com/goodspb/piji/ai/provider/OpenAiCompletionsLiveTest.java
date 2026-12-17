package com.goodspb.piji.ai.provider;

import static org.assertj.core.api.Assertions.assertThat;

import com.goodspb.piji.ai.Api;
import com.goodspb.piji.ai.Context;
import com.goodspb.piji.ai.InputType;
import com.goodspb.piji.ai.Model;
import com.goodspb.piji.ai.ModelCost;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.StreamOptions;
import com.goodspb.piji.ai.UserMessage;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * Calls a real OpenAI-compatible endpoint. Runs only with {@code PIJI_LIVE_TESTS=1}. {@code PIJI_OPENAI_PROVIDER}
 * (default {@code openai}), {@code PIJI_OPENAI_BASE_URL} and {@code PIJI_OPENAI_MODEL} pick the endpoint; the
 * key comes from the provider's variable, such as {@code OPENAI_API_KEY}.
 */
@EnabledIfEnvironmentVariable(named = "PIJI_LIVE_TESTS", matches = "1")
@Timeout(120)
class OpenAiCompletionsLiveTest {

    private static String env(String name, String fallback) {
        return Objects.requireNonNullElse(System.getenv(name), fallback);
    }

    private static final Model MODEL = new Model(
            env("PIJI_OPENAI_MODEL", "gpt-5-mini"), "Live", env("PIJI_OPENAI_PROVIDER", "openai"),
            Api.OPENAI_COMPLETIONS, env("PIJI_OPENAI_BASE_URL", "https://api.openai.com/v1"), false,
            Set.of(InputType.TEXT), 128_000, 1024, ModelCost.FREE, Map.of());

    @Test
    void answersAShortPrompt() {
        var context = Context.of("Answer with one word.", List.of(), List.of(UserMessage.of("Capital of France?")));

        var message = new OpenAiCompletionsProvider().stream(MODEL, context, StreamOptions.defaults()).result();

        assertThat(message.errorMessage()).isNull();
        assertThat(message.stopReason()).isEqualTo(StopReason.STOP);
        assertThat(message.text()).containsIgnoringCase("Paris");
    }
}
