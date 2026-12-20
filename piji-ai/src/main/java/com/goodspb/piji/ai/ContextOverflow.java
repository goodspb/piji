package com.goodspb.piji.ai;

import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Recognizes responses that failed or were cut short because the request did not fit the model's context window,
 * a port of Pi's {@code isContextOverflow}. Each provider words the error differently, so the error text is
 * matched against the known phrasings; some providers instead accept the request and report more input tokens
 * than the window holds. A caller can compact the conversation and try again.
 *
 * <p>The patterns are Pi's, with the two that look at an HTTP status adapted to piji's error messages,
 * {@code "<Provider> API error 413..."}.
 */
public final class ContextOverflow {

    private static final List<Pattern> OVERFLOW = patterns(
            "prompt (?:is )?too long", // Anthropic and z.ai
            "prompt exceeds max length", // z.ai CN endpoint
            "(?<![a-z0-9_])request_too_large(?![a-z0-9_])", // Anthropic request byte-size error code
            "decoded body exceeds \\d+ bytes", // OpenCode Go request byte-size limit
            "input is too long for requested model", // Amazon Bedrock
            "exceeds the context window", // OpenAI
            "exceeds (?:the )?(?:model'?s )?maximum context length(?: of [\\d,]+ tokens?|\\s*\\([\\d,]+\\))",
            "context window exceeded", // LiteLLM pre-call check
            "input token count.*exceeds the maximum", // Google Gemini
            "maximum prompt length is \\d+", // xAI
            "reduce the length of the messages", // Groq
            "maximum context length is \\d+ tokens", // OpenRouter
            "exceeds (?:the )?maximum allowed input length of [\\d,]+ tokens?", // OpenRouter/Poolside
            "input \\(\\d+ tokens\\) is longer than the model'?s context length \\(\\d+ tokens\\)", // Together AI
            "exceeds the limit of \\d+", // GitHub Copilot
            "exceeds the available context size", // llama.cpp server
            "greater than the context length", // LM Studio
            "context window exceeds limit", // MiniMax
            "exceeded model token limit", // Kimi For Coding
            "too large for model with \\d+ maximum context length", // Mistral
            "prompt has [\\d,]+ tokens?, but the configured context size is [\\d,]+ tokens?", // DS4 server
            "model_context_window_exceeded", // z.ai finish reason surfaced as error text
            "prompt too long; exceeded (?:max )?context length", // Ollama
            "range of input length should be", // DashScope / Qwen
            "context[_ ]length[_ ]exceeded", // generic
            "too many tokens", // generic
            "token limit exceeded", // generic
            // HTTP 413 is a request-size overflow whatever the body says; only the status itself counts, not a
            // 413 mentioned in the body.
            "^(?:[\\w -]+ API error 413(?:\\s|:|$)|413(?:\\s|:|$))");

    /** Errors that can also match an overflow pattern but are not overflows, such as throttling. */
    private static final List<Pattern> NOT_OVERFLOW = patterns(
            "^(?:Throttling error|Service unavailable):", // Amazon Bedrock
            "rate limit",
            "too many requests");

    /** Cerebras answers an oversized request with a bare 400 or 413. */
    private static final Pattern CEREBRAS_BODYLESS = Pattern.compile("API error 4(?:00|13)$");

    /** A server that truncates input to the window counts as full from this share of it. */
    private static final double FULL_WINDOW = 0.99;

    private ContextOverflow() {}

    /**
     * Whether a response is a context overflow error, judged by its error text alone.
     *
     * @param message the response
     * @return whether it failed because the request was too large
     */
    public static boolean isOverflow(AssistantMessage message) {
        return isOverflow(message, 0);
    }

    /**
     * Whether a response shows a context overflow: an error whose text says so, a successful response that used
     * more input tokens than the window holds (z.ai), or a length stop with no output and a full window (Xiaomi
     * MiMo, which truncates the input to fit).
     *
     * @param message the response
     * @param contextWindow the model's context window in tokens, or 0 when unknown, which checks the error text
     *     only
     * @return whether the request did not fit
     */
    public static boolean isOverflow(AssistantMessage message, long contextWindow) {
        String error = message.errorMessage();
        if (message.stopReason() == StopReason.ERROR && error != null && !matches(NOT_OVERFLOW, error)) {
            if (matches(OVERFLOW, error)) {
                return true;
            }
            if (message.provider().equals("cerebras") && CEREBRAS_BODYLESS.matcher(error.strip()).find()) {
                return true;
            }
        }
        if (contextWindow <= 0) {
            return false;
        }
        long input = message.usage().input() + message.usage().cacheRead();
        return switch (message.stopReason()) {
            case STOP -> input > contextWindow;
            case LENGTH -> message.usage().output() == 0 && input >= contextWindow * FULL_WINDOW;
            default -> false;
        };
    }

    /**
     * Whether a length stop ended below the intended output limit, which points to context pressure or
     * truncation by the provider rather than a long answer, so one compact-and-retry attempt is worth making.
     *
     * @param message the response
     * @param desiredMaxOutput the output limit the request meant to allow, before any clamping to the context
     * @return whether the response stopped short of that limit
     */
    public static boolean isRecoverableLength(AssistantMessage message, long desiredMaxOutput) {
        return message.stopReason() == StopReason.LENGTH && desiredMaxOutput > 0
                && message.usage().output() < desiredMaxOutput;
    }

    private static boolean matches(List<Pattern> patterns, String text) {
        return patterns.stream().anyMatch(pattern -> pattern.matcher(text).find());
    }

    private static List<Pattern> patterns(String... regexes) {
        return Arrays.stream(regexes)
                .map(regex -> Pattern.compile(regex, Pattern.CASE_INSENSITIVE))
                .toList();
    }
}
