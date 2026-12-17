package com.goodspb.piji.ai;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Replays the {@link SystemMessage}s of a transcript into the current prompt and tool set.
 *
 * <p>System messages accumulate: content is appended, sections are replaced or removed by name, and tools
 * are added or removed. Replaying them in order always yields the same state.
 */
public final class Transcripts {

    private static final String PARAGRAPH = "\n\n";

    private Transcripts() {}

    /**
     * Resolves the tools available after applying every tool change in order. A tool added again replaces
     * the earlier definition and keeps its position.
     *
     * @param messages the transcript
     * @return the current tools, in declaration order
     */
    public static List<Tool> currentTools(List<? extends Message> messages) {
        var tools = new LinkedHashMap<String, Tool>();
        for (Message message : messages) {
            if (message instanceof SystemMessage system) {
                system.toolsRemoved().forEach(tools::remove);
                for (Tool tool : system.toolsAdded()) {
                    tools.put(tool.name(), tool);
                }
            }
        }
        return List.copyOf(tools.values());
    }

    /**
     * Merges every system message into one holding the current prompt and tools: content is joined by
     * blank lines, sections are patched by name, and tools are resolved with {@link #currentTools(List)}.
     * The result has the timestamp of the first system message.
     *
     * @param messages the transcript
     * @return the merged message, or empty if the transcript has no system message
     */
    public static Optional<SystemMessage> currentSystemMessage(List<? extends Message> messages) {
        var content = new ArrayList<String>();
        var sections = new LinkedHashMap<String, String>();
        Instant timestamp = null;
        for (Message message : messages) {
            if (!(message instanceof SystemMessage system)) {
                continue;
            }
            if (timestamp == null) {
                timestamp = system.timestamp();
            }
            if (!system.content().isEmpty()) {
                content.add(system.content());
            }
            for (Map.Entry<String, String> section : system.sections().entrySet()) {
                if (section.getValue() == null) {
                    sections.remove(section.getKey());
                } else {
                    sections.put(section.getKey(), section.getValue());
                }
            }
        }
        if (timestamp == null) {
            return Optional.empty();
        }
        return Optional.of(new SystemMessage(
                String.join(PARAGRAPH, content), sections, currentTools(messages), List.of(), timestamp));
    }

    /**
     * Rebuilds a context for APIs without mid-conversation system messages: the merged system message
     * leads, and every other system message is dropped. The order of the remaining messages is kept.
     *
     * @param context the context to collapse
     * @return the collapsed context
     */
    public static Context collapse(Context context) {
        var head = currentSystemMessage(context.messages());
        var messages = new ArrayList<Message>(context.messages().size());
        head.ifPresent(messages::add);
        for (Message message : context.messages()) {
            if (!(message instanceof SystemMessage)) {
                messages.add(message);
            }
        }
        return new Context(messages);
    }

    /**
     * Renders a system message as prompt text: its content, then each present section in order, with
     * empty parts left out and the rest separated by blank lines.
     *
     * @param message the system message, usually the result of {@link #currentSystemMessage(List)}
     * @return the prompt text
     */
    public static String systemText(SystemMessage message) {
        var parts = new ArrayList<String>();
        if (!message.content().isEmpty()) {
            parts.add(message.content());
        }
        for (String section : message.sections().values()) {
            if (section != null && !section.isEmpty()) {
                parts.add(section);
            }
        }
        return String.join(PARAGRAPH, parts);
    }
}
