package com.goodspb.piji.ai;

import static org.assertj.core.api.Assertions.assertThat;

import com.goodspb.piji.ai.provider.FauxProvider;
import java.util.List;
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

    @Test
    void aModelCanNarrowItsLevels() {
        var argon = new Model("argon", "Argon", "p", Api.FAUX, "http://localhost:0", true, Set.of(InputType.TEXT),
                1000, 100, ModelCost.FREE, Map.of(), ModelCompat.DEFAULT,
                List.of(ThinkingLevel.HIGH, ThinkingLevel.LOW, ThinkingLevel.MEDIUM));

        assertThat(argon.thinkingLevels()).containsExactly(ThinkingLevel.LOW, ThinkingLevel.MEDIUM, ThinkingLevel.HIGH);
        assertThat(argon.clampThinking(ThinkingLevel.OFF)).isEqualTo(ThinkingLevel.LOW);
        assertThat(argon.clampThinking(ThinkingLevel.MINIMAL)).isEqualTo(ThinkingLevel.LOW);
        assertThat(argon.clampThinking(ThinkingLevel.MAX)).isEqualTo(ThinkingLevel.HIGH);
        assertThat(argon.withBaseUrl("http://x").withCompat(ModelCompat.DEFAULT).thinkingLevels())
                .isEqualTo(argon.thinkingLevels());
    }

    @Test
    void levelsAboveHighOnlyWhenListed() {
        var hydrogen = new Model("h", "H", "p", Api.FAUX, "http://localhost:0", true, Set.of(InputType.TEXT),
                1000, 100, ModelCost.FREE, Map.of(), ModelCompat.DEFAULT,
                List.of(ThinkingLevel.LOW, ThinkingLevel.MEDIUM, ThinkingLevel.HIGH, ThinkingLevel.XHIGH));
        var plain = new Model("x", "X", "p", Api.FAUX, "http://localhost:0", false, Set.of(InputType.TEXT),
                1000, 100, ModelCost.FREE, Map.of(), ModelCompat.DEFAULT, List.of(ThinkingLevel.HIGH));

        assertThat(hydrogen.clampThinking(ThinkingLevel.MAX)).isEqualTo(ThinkingLevel.XHIGH);
        assertThat(plain.thinkingLevels()).containsExactly(ThinkingLevel.OFF);
    }
}
