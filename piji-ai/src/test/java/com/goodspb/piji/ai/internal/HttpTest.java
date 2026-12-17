package com.goodspb.piji.ai.internal;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class HttpTest {

    @Test
    void errorObjectWithType() {
        assertThat(Http.errorMessage("Anthropic", 529, """
                {"type":"error","error":{"type":"overloaded_error","message":"Overloaded"}}"""))
                .isEqualTo("Anthropic API error 529 (overloaded_error): Overloaded");
    }

    @Test
    void errorObjectWithoutType() {
        assertThat(Http.errorMessage("OpenAI", 401, "{\"error\":{\"message\":\"Bad key\"}}"))
                .isEqualTo("OpenAI API error 401: Bad key");
    }

    @Test
    void plainBodiesAreQuotedAndCut() {
        assertThat(Http.errorMessage("X", 502, " Bad Gateway \n")).isEqualTo("X API error 502: Bad Gateway");
        assertThat(Http.errorMessage("X", 500, "")).isEqualTo("X API error 500");
        assertThat(Http.errorMessage("X", 500, "y".repeat(5000)))
                .hasSize("X API error 500: ".length() + Http.MAX_ERROR_BODY + 3)
                .endsWith("...");
    }

    @Test
    void sanitizeSurrogatesKeepsPairsAndDropsLoneHalves() {
        String ok = "plain 😀 text";
        assertThat(Text.sanitizeSurrogates(ok)).isSameAs(ok);
        assertThat(Text.sanitizeSurrogates("a\uDC00b\uD83D")).isEqualTo("ab");
        assertThat(Text.sanitizeSurrogates("\uD83D😀")).isEqualTo("😀");
    }
}
