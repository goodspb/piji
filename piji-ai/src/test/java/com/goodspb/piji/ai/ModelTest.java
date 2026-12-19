package com.goodspb.piji.ai;

import static org.assertj.core.api.Assertions.assertThat;

import com.goodspb.piji.ai.provider.FauxProvider;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ModelTest {

    private static final Model REASONING = FauxProvider.SCRIPTED;
    private static final Model PLAIN = new Model("plain", "Plain", "p", Api.FAUX, "http://localhost:0", false,
            Set.of(InputType.TEXT), 1000, 100, ModelCost.FREE, Map.of());

    @Test
    void aReasoningModelOffersOffThroughHighAndOtherModelsOnlyOff() {
        assertThat(REASONING.thinkingLevels()).containsExactly(ThinkingLevel.OFF, ThinkingLevel.MINIMAL,
                ThinkingLevel.LOW, ThinkingLevel.MEDIUM, ThinkingLevel.HIGH);
        assertThat(PLAIN.thinkingLevels()).containsExactly(ThinkingLevel.OFF);
    }

    @Test
    void clampingKeepsASupportedLevelAndOtherwiseTakesTheNearestOneUpThenDown() {
        assertThat(REASONING.clampThinking(ThinkingLevel.LOW)).isEqualTo(ThinkingLevel.LOW);
        assertThat(REASONING.clampThinking(ThinkingLevel.XHIGH)).isEqualTo(ThinkingLevel.HIGH);
        assertThat(REASONING.clampThinking(ThinkingLevel.MAX)).isEqualTo(ThinkingLevel.HIGH);
        assertThat(PLAIN.clampThinking(ThinkingLevel.MEDIUM)).isEqualTo(ThinkingLevel.OFF);
    }
}
