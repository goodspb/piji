package com.goodspb.piji.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import org.junit.jupiter.api.Test;

class UsageTest {

    private static final ModelCost SONNET = new ModelCost(3.0, 15.0, 0.3, 3.75);

    @Test
    void ofComputesTotalTokensAndCostPerMillion() {
        var usage = Usage.of(1_000, 2_000, 10_000, 4_000, SONNET);

        assertThat(usage.totalTokens()).isEqualTo(17_000);
        assertThat(usage.cost().input()).isCloseTo(0.003, within(1e-12));
        assertThat(usage.cost().output()).isCloseTo(0.03, within(1e-12));
        assertThat(usage.cost().cacheRead()).isCloseTo(0.003, within(1e-12));
        assertThat(usage.cost().cacheWrite()).isCloseTo(0.015, within(1e-12));
        assertThat(usage.cost().total()).isCloseTo(0.051, within(1e-12));
    }

    @Test
    void plusAddsCountsAndCosts() {
        var sum = Usage.of(100, 10, 0, 0, SONNET).plus(Usage.of(200, 20, 50, 0, SONNET));

        assertThat(sum.input()).isEqualTo(300);
        assertThat(sum.output()).isEqualTo(30);
        assertThat(sum.cacheRead()).isEqualTo(50);
        assertThat(sum.totalTokens()).isEqualTo(380);
        assertThat(sum.cost().total())
                .isCloseTo(Usage.of(300, 30, 50, 0, SONNET).cost().total(), within(1e-12));
    }

    @Test
    void freeModelCostsNothing() {
        assertThat(Usage.of(1_000, 1_000, 0, 0, ModelCost.FREE).cost()).isEqualTo(UsageCost.ZERO);
    }

    @Test
    void apiLooksUpByConfigurationId() {
        assertThat(Api.fromId("openai-completions")).contains(Api.OPENAI_COMPLETIONS);
        assertThat(Api.fromId("nope")).isEmpty();
    }
}
