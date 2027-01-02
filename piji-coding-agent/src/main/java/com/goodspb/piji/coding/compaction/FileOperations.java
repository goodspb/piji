package com.goodspb.piji.coding.compaction;

import com.goodspb.piji.agent.AgentMessage;
import com.goodspb.piji.agent.LlmMessage;
import com.goodspb.piji.ai.AssistantContent;
import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.ToolCall;
import com.goodspb.piji.session.compaction.CompactionDetails;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * The files the compacted part of a conversation read and changed, Pi's {@code FileOperations}. They are collected
 * from the {@code read}, {@code write} and {@code edit} tool calls, appended to the summary, and recorded in the
 * compaction entry's details so the next compaction carries them on.
 *
 * @param readFiles the files only read, sorted
 * @param modifiedFiles the files written or edited, sorted
 */
public record FileOperations(List<String> readFiles, List<String> modifiedFiles) {

    /** No files. */
    public static final FileOperations NONE = new FileOperations(List.of(), List.of());

    /**
     * Copies the lists.
     *
     * @param readFiles the files only read
     * @param modifiedFiles the files written or edited
     */
    public FileOperations {
        readFiles = List.copyOf(readFiles);
        modifiedFiles = List.copyOf(modifiedFiles);
    }

    /**
     * Collects the files from the tool calls in some messages, on top of those a previous compaction recorded.
     *
     * @param messages the messages being compacted
     * @param previous the details of the previous compaction, if any
     * @return the files; a file both read and modified counts as modified
     */
    public static FileOperations of(List<? extends AgentMessage> messages, @Nullable JsonNode previous) {
        Set<String> read = new TreeSet<>();
        Set<String> modified = new TreeSet<>();
        if (previous != null) {
            strings(previous.path("readFiles"), read);
            strings(previous.path("modifiedFiles"), modified);
        }
        for (AgentMessage message : messages) {
            if (message instanceof LlmMessage(AssistantMessage assistant)) {
                for (AssistantContent block : assistant.content()) {
                    if (block instanceof ToolCall call && call.arguments().path("path").isString()) {
                        String path = call.arguments().path("path").asString();
                        switch (call.name()) {
                            case "read" -> read.add(path);
                            case "write", "edit" -> modified.add(path);
                            default -> { }
                        }
                    }
                }
            }
        }
        read.removeAll(modified);
        return new FileOperations(List.copyOf(read), List.copyOf(modified));
    }

    /**
     * Collects the files as the details of a compaction; pass it as {@link CompactionDetails}.
     *
     * @param messages the messages being compacted
     * @param previous the details of the previous compaction, if any
     * @return the {@linkplain #format() text} for the summary and the {@linkplain #details() data} to record
     */
    public static CompactionDetails.Collected collect(List<AgentMessage> messages, @Nullable JsonNode previous) {
        FileOperations files = of(messages, previous);
        return new CompactionDetails.Collected(files.format(), files.details());
    }

    /**
     * The lists as tags appended to a summary, Pi's {@code formatFileOperations}.
     *
     * @return {@code <read-files>} and {@code <modified-files>} blocks after a blank line, or an empty string
     *     when there are no files
     */
    public String format() {
        var sections = new StringBuilder();
        if (!readFiles.isEmpty()) {
            sections.append("<read-files>\n").append(String.join("\n", readFiles)).append("\n</read-files>");
        }
        if (!modifiedFiles.isEmpty()) {
            if (!sections.isEmpty()) {
                sections.append("\n\n");
            }
            sections.append("<modified-files>\n").append(String.join("\n", modifiedFiles))
                    .append("\n</modified-files>");
        }
        return sections.isEmpty() ? "" : "\n\n" + sections;
    }

    /**
     * The lists as compaction entry details, in Pi's format.
     *
     * @return {@code {"readFiles": [...], "modifiedFiles": [...]}}
     */
    public ObjectNode details() {
        ObjectNode details = JsonNodeFactory.instance.objectNode();
        ArrayNode read = details.putArray("readFiles");
        readFiles.forEach(read::add);
        ArrayNode modified = details.putArray("modifiedFiles");
        modifiedFiles.forEach(modified::add);
        return details;
    }

    private static void strings(JsonNode array, Set<String> into) {
        if (array.isArray()) {
            for (JsonNode item : array) {
                if (item.isString()) {
                    into.add(item.asString());
                }
            }
        }
    }
}
