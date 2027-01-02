package com.goodspb.piji.session.compaction;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class CompactionSettingsTest {

    @Test
    void compactsOnceTheContextLeavesLessThanTheReserve() {
        var settings = new CompactionSettings(true, 1000, 500);
        assertThat(settings.shouldCompact(9000, 10_000)).isFalse();
        assertThat(settings.shouldCompact(9001, 10_000)).isTrue();
    }

    @Test
    void neverCompactsWhenDisabled() {
        var settings = new CompactionSettings(false, 1000, 500);
        assertThat(settings.shouldCompact(1_000_000, 10_000)).isFalse();
    }

    @Test
    void defaultsMatchPi() {
        assertThat(CompactionSettings.DEFAULT).isEqualTo(new CompactionSettings(true, 16_384, 20_000));
    }

    @Test
    void rejectsNegativeValues() {
        assertThatThrownBy(() -> new CompactionSettings(true, -1, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CompactionSettings(true, 0, -1)).isInstanceOf(IllegalArgumentException.class);
    }
}
