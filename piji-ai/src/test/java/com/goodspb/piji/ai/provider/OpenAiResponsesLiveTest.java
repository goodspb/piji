package com.goodspb.piji.ai.provider;

import static org.assertj.core.api.Assertions.assertThat;

import com.goodspb.piji.ai.Api;
import com.goodspb.piji.ai.Context;
import com.goodspb.piji.ai.InputType;
import com.goodspb.piji.ai.Model;
import com.goodspb.piji.ai.ModelCost;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.StreamOptions;
import com.goodspb.piji.ai.ThinkingLevel;
import com.goodspb.piji.ai.UserMessage;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * Calls the real OpenAI Responses API with reasoning on. Runs only with {@code PIJI_LIVE_TESTS=1}.
 * {@code PIJI_OPENAI_RESPONSES_MODEL} picks the model; the key comes from {@code OPENAI_API_KEY}.
 */
@EnabledIfEnvironmentVariable(named = "PIJI_LIVE_TESTS", matches = "1")
@Timeout(120)
class OpenAiResponsesLiveTest {

    private static String env(String name, String fallback) {
        return Objects.requireNonNullElse(System.getenv(name), fallback);
    }

    private static final Model MODEL = new Model(
            env("PIJI_OPENAI_RESPONSES_MODEL", "gpt-6-luna"), "Live", "openai",
            Api.OPENAI_RESPONSES, "https://api.openai.com/v1", true,
            Set.of(InputType.TEXT), 400_000, 4096, ModelCost.FREE, Map.of());

    @Test
    void answersAShortPrompt() {
        var context = Context.of("Answer with one word.", List.of(), List.of(UserMessage.of("Capital of France?")));

        var message = new OpenAiResponsesProvider().stream(MODEL, context,
                StreamOptions.defaults().withThinking(ThinkingLevel.LOW)).result();

        assertThat(message.errorMessage()).isNull();
        assertThat(message.stopReason()).isEqualTo(StopReason.STOP);
        assertThat(message.text()).containsIgnoringCase("Paris");
    }
}
