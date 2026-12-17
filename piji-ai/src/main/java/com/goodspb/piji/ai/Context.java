package com.goodspb.piji.ai;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * The input of one model request: a transcript.
 *
 * <p>The system prompt and the tools are not separate fields; they are carried by the transcript's
 * {@link SystemMessage}s. Use {@link #of(String, List, List)} to build a context the conventional way.
 *
 * @param messages the transcript, oldest first
 */
public record Context(List<Message> messages) {

    /**
     * Copies the messages into an unmodifiable list.
     *
     * @param messages the transcript
     */
    public Context {
        messages = List.copyOf(messages);
    }

    /**
     * Builds a context whose leading system message holds the given prompt and tools. When both are
     * empty, no system message is added.
     *
     * @param systemPrompt the base system prompt, if any
     * @param tools the tools the model may call
     * @param messages the rest of the transcript
     * @return the context
     */
    public static Context of(@Nullable String systemPrompt, List<Tool> tools, List<? extends Message> messages) {
        boolean hasPrompt = systemPrompt != null && !systemPrompt.isEmpty();
        if (!hasPrompt && tools.isEmpty()) {
            return new Context(List.copyOf(messages));
        }
        var all = new ArrayList<Message>(messages.size() + 1);
        all.add(new SystemMessage(
                hasPrompt ? systemPrompt : "", new LinkedHashMap<>(), tools, List.of(), Instant.EPOCH));
        all.addAll(messages);
        return new Context(all);
    }
}
