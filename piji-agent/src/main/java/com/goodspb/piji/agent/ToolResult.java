package com.goodspb.piji.agent;

import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.UserContent;
import java.util.List;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;

/**
 * The output of a tool, final or partial.
 *
 * @param content text and images sent to the model
 * @param details structured data for the UI and the session record, such as the diff of an edit; never sent
 *     to the model
 * @param isError whether the tool failed; the model then reads {@code content} as the error
 */
public record ToolResult(List<UserContent> content, @Nullable JsonNode details, boolean isError) {

    /**
     * Copies the content into an unmodifiable list.
     *
     * @param content blocks for the model
     * @param details UI-only data, if any
     * @param isError whether the tool failed
     */
    public ToolResult {
        content = List.copyOf(content);
    }

    /**
     * Returns a successful text result.
     *
     * @param text the text for the model
     * @return the result
     */
    public static ToolResult text(String text) {
        return new ToolResult(List.of(new TextContent(text)), null, false);
    }

    /**
     * Returns an error result.
     *
     * @param message what went wrong, for the model
     * @return the result
     */
    public static ToolResult error(String message) {
        return new ToolResult(List.of(new TextContent(message)), null, true);
    }

    /**
     * Returns the text the model reads: the text blocks joined with newlines, images left out.
     *
     * @return the text; empty when there is none
     */
    public String text() {
        return content.stream().filter(TextContent.class::isInstance).map(block -> ((TextContent) block).text())
                .collect(Collectors.joining("\n"));
    }

    /**
     * Returns a copy with the given details.
     *
     * @param details UI-only data, or {@code null} for none
     * @return the new result
     */
    public ToolResult withDetails(@Nullable JsonNode details) {
        return new ToolResult(content, details, isError);
    }
}
