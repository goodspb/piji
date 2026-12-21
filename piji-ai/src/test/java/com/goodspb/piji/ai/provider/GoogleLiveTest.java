package com.goodspb.piji.ai.provider;

import static org.assertj.core.api.Assertions.assertThat;

import com.goodspb.piji.ai.Context;
import com.goodspb.piji.ai.Model;
import com.goodspb.piji.ai.ModelRegistry;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.StreamOptions;
import com.goodspb.piji.ai.ThinkingLevel;
import com.goodspb.piji.ai.UserMessage;
import java.util.List;
import java.util.Objects;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * Calls the real Gemini API with thinking on. Runs only with {@code PIJI_LIVE_TESTS=1}.
 * {@code PIJI_GOOGLE_MODEL} picks a model of the built-in catalog; the key comes from {@code GEMINI_API_KEY}.
 */
@EnabledIfEnvironmentVariable(named = "PIJI_LIVE_TESTS", matches = "1")
@Timeout(120)
class GoogleLiveTest {

    private static final Model MODEL = ModelRegistry.builtIn()
            .find("google", Objects.requireNonNullElse(System.getenv("PIJI_GOOGLE_MODEL"), "gemini-4-argon"))
            .orElseThrow();

    @Test
    void answersAShortPrompt() {
        var context = Context.of("Answer with one word.", List.of(), List.of(UserMessage.of("Capital of France?")));

        var message = new GoogleProvider().stream(MODEL, context,
                StreamOptions.defaults().withThinking(ThinkingLevel.LOW)).result();

        assertThat(message.errorMessage()).isNull();
        assertThat(message.stopReason()).isEqualTo(StopReason.STOP);
        assertThat(message.text()).containsIgnoringCase("Paris");
    }

    @Test
    void thinkingOffIsAccepted() {
        var context = Context.of("Answer with one word.", List.of(), List.of(UserMessage.of("Capital of Japan?")));

        var message = new GoogleProvider().stream(MODEL, context,
                StreamOptions.defaults().withThinking(ThinkingLevel.OFF)).result();

        assertThat(message.errorMessage()).isNull();
        assertThat(message.text()).containsIgnoringCase("Tokyo");
    }
}
