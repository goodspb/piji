package com.goodspb.piji.ai.internal;

import com.goodspb.piji.ai.Model;
import java.util.Locale;

/**
 * What an OpenAI-compatible Chat Completions endpoint accepts, detected from the provider id and base URL as
 * pi's {@code detectCompat} does. Covers OpenAI, DeepSeek, Qwen (DashScope), Moonshot, OpenRouter and plain
 * compatible servers such as llama.cpp or vLLM.
 *
 * @param maxTokensField the request field for the output limit: {@code max_completion_tokens} (OpenAI) or the
 *     older {@code max_tokens} that many compatible servers still require
 * @param supportsDeveloperRole the instructions of reasoning models go in a {@code developer} message rather
 *     than {@code system}; only OpenAI's own API accepts it
 * @param supportsStore the endpoint accepts {@code store: false}
 * @param supportsReasoningEffort the endpoint accepts {@code reasoning_effort}
 * @param thinkingFormat how thinking is switched on and off
 * @param requiresReasoningContent every assistant message of a reasoning model needs a
 *     {@code reasoning_content} field, even an empty one (DeepSeek)
 */
public record OpenAiCompat(
        String maxTokensField,
        boolean supportsDeveloperRole,
        boolean supportsStore,
        boolean supportsReasoningEffort,
        ThinkingFormat thinkingFormat,
        boolean requiresReasoningContent) {

    /** How a request asks for thinking. */
    public enum ThinkingFormat {
        /** {@code reasoning_effort}, when the endpoint supports it. */
        OPENAI,
        /** {@code thinking: {type: enabled|disabled}}, plus {@code reasoning_effort}. */
        DEEPSEEK,
        /** {@code enable_thinking: true|false}. */
        QWEN,
        /** {@code reasoning: {effort}}, with effort {@code none} to switch thinking off. */
        OPENROUTER
    }

    /**
     * Detects the compat flags of a model.
     *
     * @param model the model
     * @return the flags
     */
    public static OpenAiCompat detect(Model model) {
        String provider = model.provider();
        String baseUrl = model.baseUrl().toLowerCase(Locale.ROOT);
        boolean openAi = provider.equals("openai") || baseUrl.contains("api.openai.com");
        boolean deepSeek = provider.equals("deepseek") || baseUrl.contains("deepseek.com");
        boolean moonshot = provider.startsWith("moonshot") || baseUrl.contains("api.moonshot.");
        boolean openRouter = provider.equals("openrouter") || baseUrl.contains("openrouter.ai");
        boolean qwen = provider.equals("dashscope") || provider.startsWith("qwen") || baseUrl.contains("dashscope");

        boolean nonStandard = deepSeek || moonshot || qwen;
        ThinkingFormat format = deepSeek ? ThinkingFormat.DEEPSEEK
                : qwen ? ThinkingFormat.QWEN
                : openRouter ? ThinkingFormat.OPENROUTER
                : ThinkingFormat.OPENAI;
        return new OpenAiCompat(
                deepSeek || moonshot ? "max_tokens" : "max_completion_tokens",
                openAi,
                !nonStandard,
                !moonshot,
                format,
                deepSeek);
    }
}
