package com.goodspb.piji.ai.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.Test;

class ApiKeysTest {

    @Test
    void envVarIsDerivedFromTheProviderId() {
        assertThat(ApiKeys.envVar("anthropic")).isEqualTo("ANTHROPIC_API_KEY");
        assertThat(ApiKeys.envVar("llama-cpp")).isEqualTo("LLAMA_CPP_API_KEY");
        assertThat(ApiKeys.envVar("google")).isEqualTo("GEMINI_API_KEY");
    }

    @Test
    void explicitKeyWinsThenEnvironment() {
        var env = Map.of("OPENAI_API_KEY", "from-env", "BLANK_API_KEY", " ");

        assertThat(ApiKeys.find("explicit", "openai", env::get)).isEqualTo("explicit");
        assertThat(ApiKeys.find(" ", "openai", env::get)).isEqualTo("from-env");
        assertThat(ApiKeys.find(null, "blank", env::get)).isNull();
        assertThat(ApiKeys.find(null, "other", env::get)).isNull();
    }
}
