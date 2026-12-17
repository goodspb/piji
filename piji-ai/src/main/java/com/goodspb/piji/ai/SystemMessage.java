package com.goodspb.piji.ai;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.SequencedMap;
import org.jspecify.annotations.Nullable;

/**
 * Instructions and tool declarations, as part of the transcript.
 *
 * <p>The leading system message carries the base prompt, every section and the initial tool set. Later
 * system messages only state what changed: extra instructions, replaced or removed sections, and tools
 * added or removed. Earlier messages are never rewritten, so a prompt cache stays valid and replaying a
 * transcript always yields the same state. {@link Transcripts} replays them.
 *
 * @param content instruction text; on the leading message the base prompt, later additional instructions
 * @param sections named, ordered prompt sections rendered after {@code content}; a later message replaces
 *     sections by name, and a {@code null} value removes one
 * @param toolsAdded complete definitions of tools that become available at this point
 * @param toolsRemoved names of tools that stop being available at this point
 * @param timestamp when the message was created
 */
public record SystemMessage(
        String content,
        SequencedMap<String, @Nullable String> sections,
        List<Tool> toolsAdded,
        List<String> toolsRemoved,
        Instant timestamp)
        implements Message {

    /**
     * Copies the collections into unmodifiable ones; section order is kept.
     *
     * @param content instruction text
     * @param sections named prompt sections
     * @param toolsAdded tools that become available
     * @param toolsRemoved names of tools that stop being available
     * @param timestamp creation time
     */
    public SystemMessage {
        sections = Collections.unmodifiableSequencedMap(new LinkedHashMap<>(sections));
        toolsAdded = List.copyOf(toolsAdded);
        toolsRemoved = List.copyOf(toolsRemoved);
    }

    /**
     * Creates a system message with only instruction text.
     *
     * @param content the instruction text
     * @return the message, timestamped now
     */
    public static SystemMessage of(String content) {
        return new SystemMessage(content, new LinkedHashMap<>(), List.of(), List.of(), Instant.now());
    }
}
