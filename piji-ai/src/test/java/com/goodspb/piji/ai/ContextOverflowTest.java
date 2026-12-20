package com.goodspb.piji.ai;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ContextOverflowTest {

    private static AssistantMessage message(String provider, StopReason reason, @Nullable String error, Usage usage) {
        return new AssistantMessage(List.of(), Api.OPENAI_COMPLETIONS, provider, "m", usage, reason, error,
                Instant.EPOCH);
    }

    private static AssistantMessage error(String text) {
        return message("openai", StopReason.ERROR, text, Usage.EMPTY);
    }

    private static Usage usage(long input, long output, long cacheRead) {
        return new Usage(input, output, cacheRead, 0, input + output + cacheRead, UsageCost.ZERO);
    }

    // The examples Pi lists for each provider, as piji's providers would report them.
    @ParameterizedTest
    @ValueSource(strings = {
        "Anthropic API error 400 (invalid_request_error): prompt is too long: 213462 tokens > 200000 maximum",
        "Anthropic API error 413 (request_too_large): Request exceeds the maximum size",
        "OpenAI-compatible API error 400 (invalid_request_error): Your input exceeds the context window of this model",
        "Requested token count exceeds the model's maximum context length of 131072 tokens",
        "litellm.ContextWindowExceededError: Context Window exceeded for given call.",
        "Input length (265330) exceeds model's maximum context length (262144).",
        "The input token count (1196265) exceeds the maximum number of tokens allowed (1048575)",
        "This model's maximum prompt length is 131072 but the request contains 537812 tokens",
        "Please reduce the length of the messages or completion",
        "This endpoint's maximum context length is 128000 tokens. However, you requested about 200000 tokens",
        "Input length 300000 exceeds the maximum allowed input length of 262144 tokens.",
        "The input (300000 tokens) is longer than the model's context length (131072 tokens).",
        "the request exceeds the available context size, try increasing it",
        "tokens to keep from the initial prompt is greater than the context length",
        "prompt token count of 200000 exceeds the limit of 128000",
        "invalid params, context window exceeds limit",
        "Your request exceeded model token limit: 262144 (requested: 300000)",
        "Prompt has 300,000 tokens, but the configured context size is 262,144 tokens",
        "decoded body exceeds 50331648 bytes",
        "Prompt contains 300000 tokens and 0 draft tokens, too large for model with 131072 maximum context length",
        "{\"code\":\"1261\",\"message\":\"Prompt too long\"}",
        "{\"code\":\"1261\",\"message\":\"Prompt exceeds max length\"}",
        "Range of input length should be [1, 129024]",
        "prompt too long; exceeded max context length by 1200 tokens",
        "input is too long for requested model",
        "finish_reason: model_context_window_exceeded",
        "context_length_exceeded",
        "too many tokens in the request",
        "token limit exceeded",
        "OpenAI-compatible API error 413",
        "OpenAI-compatible API error 413: failed to parse request",
        "413 Request Entity Too Large",
    })
    void providerOverflowErrorsAreRecognized(String text) {
        assertThat(ContextOverflow.isOverflow(error(text))).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "ThrottlingException: Too many tokens, please wait before trying again. rate limit",
        "Throttling error: Too many tokens, please wait before trying again.",
        "Service unavailable: too many tokens",
        "Too many requests: token limit exceeded for this minute",
        "Anthropic API error 401 (authentication_error): invalid x-api-key",
        "OpenAI-compatible API error 500: the body mentions 413 somewhere",
        "my_request_too_large_flag is set",
    })
    void otherErrorsAreNot(String text) {
        assertThat(ContextOverflow.isOverflow(error(text))).isFalse();
    }

    @Test
    void onlyErrorStopsAreMatchedByText() {
        var stop = message("openai", StopReason.STOP, "prompt is too long", Usage.EMPTY);
        assertThat(ContextOverflow.isOverflow(stop)).isFalse();
    }

    @Test
    void aBodylessCerebrasErrorIsAnOverflowOnlyForCerebras() {
        assertThat(ContextOverflow.isOverflow(message("cerebras", StopReason.ERROR, "OpenAI-compatible API error 400",
                Usage.EMPTY))).isTrue();
        assertThat(ContextOverflow.isOverflow(message("cerebras", StopReason.ERROR, "OpenAI-compatible API error 413",
                Usage.EMPTY))).isTrue();
        assertThat(ContextOverflow.isOverflow(message("openai", StopReason.ERROR, "OpenAI-compatible API error 400",
                Usage.EMPTY))).isFalse();
        assertThat(ContextOverflow.isOverflow(message("cerebras", StopReason.ERROR,
                "OpenAI-compatible API error 400: bad tool schema", Usage.EMPTY))).isFalse();
    }

    @Test
    void aSuccessfulResponseOverTheContextWindowIsASilentOverflow() {
        var over = message("zai", StopReason.STOP, null, usage(90_000, 10, 20_000));
        assertThat(ContextOverflow.isOverflow(over, 100_000)).isTrue();
        assertThat(ContextOverflow.isOverflow(over, 120_000)).isFalse();
        // Without a context window there is nothing to compare against.
        assertThat(ContextOverflow.isOverflow(over)).isFalse();
    }

    @Test
    void aLengthStopWithNoOutputAndAFullContextIsAnOverflow() {
        assertThat(ContextOverflow.isOverflow(message("mimo", StopReason.LENGTH, null, usage(99_000, 0, 500)),
                100_000)).isTrue();
        assertThat(ContextOverflow.isOverflow(message("mimo", StopReason.LENGTH, null, usage(99_000, 1, 500)),
                100_000)).isFalse();
        assertThat(ContextOverflow.isOverflow(message("mimo", StopReason.LENGTH, null, usage(50_000, 0, 0)),
                100_000)).isFalse();
    }

    @Test
    void aLengthStopBelowTheIntendedLimitIsRecoverable() {
        var cut = message("openai", StopReason.LENGTH, null, usage(1000, 4000, 0));
        assertThat(ContextOverflow.isRecoverableLength(cut, 8192)).isTrue();
        assertThat(ContextOverflow.isRecoverableLength(cut, 4000)).isFalse();
        assertThat(ContextOverflow.isRecoverableLength(cut, 0)).isFalse();
        assertThat(ContextOverflow.isRecoverableLength(message("openai", StopReason.STOP, null, usage(1, 1, 0)),
                8192)).isFalse();
    }
}
