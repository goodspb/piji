package com.goodspb.piji.session;

import com.goodspb.piji.ai.Model;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.SequencedMap;
import org.jspecify.annotations.Nullable;

/**
 * Provides the system prompt of a {@link SessionAgent} as named sections. The session asks for them before every
 * prompt and sends the model only the sections that changed, so a prompt cache stays valid. This also works across
 * restarts: a session continued with a newer prompt gets a message with the difference.
 *
 * <p>The sections are joined with blank lines. To let the model match an update with the section it replaces, wrap
 * the text of a section that may change in a tag of its name, such as {@code <customer>...</customer>}.
 */
@FunctionalInterface
public interface PromptSections {

    /** The section that holds a prompt given as one text. */
    String PREAMBLE = "preamble";

    /**
     * Builds the sections. Called on the thread that runs the prompt.
     *
     * @param model the model the next request goes to
     * @return the text of each section, in order; empty for no system prompt
     */
    SequencedMap<String, String> sections(Model model);

    /**
     * A prompt that is one text, kept in the {@link #PREAMBLE} section.
     *
     * @param prompt the text; {@code null} or empty for no system prompt
     * @return the sections
     */
    static PromptSections of(@Nullable String prompt) {
        var sections = new LinkedHashMap<String, String>();
        if (prompt != null && !prompt.isEmpty()) {
            sections.put(PREAMBLE, prompt);
        }
        SequencedMap<String, String> fixed = Collections.unmodifiableSequencedMap(sections);
        return model -> fixed;
    }

    /**
     * Compares the sections the model has with the wanted ones; a port of Pi's
     * {@code diffSystemPromptSections}.
     *
     * @param previous the sections replayed from the transcript
     * @param current the wanted sections
     * @return the patch for a system message: changed or new sections with their text, removed ones with
     *     {@code null}; empty when nothing changed
     */
    static SequencedMap<String, @Nullable String> diff(
            Map<String, ? extends @Nullable String> previous, SequencedMap<String, String> current) {
        var patch = new LinkedHashMap<String, @Nullable String>();
        current.forEach((name, text) -> {
            if (!text.equals(previous.get(name))) {
                patch.put(name, text);
            }
        });
        for (String name : previous.keySet()) {
            if (!current.containsKey(name)) {
                patch.put(name, null);
            }
        }
        return Collections.unmodifiableSequencedMap(patch);
    }
}
