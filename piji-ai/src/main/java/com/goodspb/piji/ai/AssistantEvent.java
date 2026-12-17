package com.goodspb.piji.ai;

/**
 * One event of a streamed assistant response.
 *
 * <p>A stream starts with {@link Start}, then emits the events of each content block in order, and ends
 * with exactly one {@link Done} or {@link Error}. A stream may also end with {@link Error} right away when
 * the request fails before anything arrives. Every event carries {@link #partial()}: an immutable snapshot
 * of the message assembled so far, which a UI can render directly.
 *
 * <p>Each block is identified by its {@code index} in {@link AssistantMessage#content()}. Text and thinking
 * blocks are empty at their start event and grow only through deltas until their end event. Tool call
 * arguments are parsed once, at {@link ToolCallEnd}; until then the partial tool call has empty arguments.
 */
public sealed interface AssistantEvent {

    /**
     * Returns the message assembled so far; for {@link Done} and {@link Error}, the final message.
     *
     * @return the message snapshot
     */
    AssistantMessage partial();

    /**
     * The response started.
     *
     * @param partial the empty message
     */
    record Start(AssistantMessage partial) implements AssistantEvent {}

    /**
     * A text block started.
     *
     * @param index the block index
     * @param partial the message so far
     */
    record TextStart(int index, AssistantMessage partial) implements AssistantEvent {}

    /**
     * Text was appended to a text block.
     *
     * @param index the block index
     * @param delta the appended text
     * @param partial the message so far
     */
    record TextDelta(int index, String delta, AssistantMessage partial) implements AssistantEvent {}

    /**
     * A text block ended.
     *
     * @param index the block index
     * @param text the complete text of the block
     * @param partial the message so far
     */
    record TextEnd(int index, String text, AssistantMessage partial) implements AssistantEvent {}

    /**
     * A thinking block started.
     *
     * @param index the block index
     * @param partial the message so far
     */
    record ThinkingStart(int index, AssistantMessage partial) implements AssistantEvent {}

    /**
     * Reasoning was appended to a thinking block.
     *
     * @param index the block index
     * @param delta the appended reasoning
     * @param partial the message so far
     */
    record ThinkingDelta(int index, String delta, AssistantMessage partial) implements AssistantEvent {}

    /**
     * A thinking block ended.
     *
     * @param index the block index
     * @param thinking the complete thinking block, signature included
     * @param partial the message so far
     */
    record ThinkingEnd(int index, ThinkingContent thinking, AssistantMessage partial) implements AssistantEvent {}

    /**
     * A tool call started; its id and name are known, its arguments not yet.
     *
     * @param index the block index
     * @param partial the message so far
     */
    record ToolCallStart(int index, AssistantMessage partial) implements AssistantEvent {}

    /**
     * A fragment of the tool call's JSON arguments arrived.
     *
     * @param index the block index
     * @param delta the raw JSON fragment
     * @param partial the message so far
     */
    record ToolCallDelta(int index, String delta, AssistantMessage partial) implements AssistantEvent {}

    /**
     * A tool call ended and its arguments were parsed.
     *
     * @param index the block index
     * @param call the complete tool call; {@link ToolCall#argumentsError()} is set if the arguments were not
     *     a valid JSON object
     * @param partial the message so far
     */
    record ToolCallEnd(int index, ToolCall call, AssistantMessage partial) implements AssistantEvent {}

    /**
     * The response finished normally.
     *
     * @param reason {@link StopReason#STOP}, {@link StopReason#LENGTH} or {@link StopReason#TOOL_USE}
     * @param message the final message
     */
    record Done(StopReason reason, AssistantMessage message) implements AssistantEvent {
        @Override
        public AssistantMessage partial() {
            return message;
        }
    }

    /**
     * The response failed or was cancelled. The message keeps the content received before that.
     *
     * @param reason {@link StopReason#ERROR} or {@link StopReason#ABORTED}
     * @param message the final message, with {@link AssistantMessage#errorMessage()} set
     */
    record Error(StopReason reason, AssistantMessage message) implements AssistantEvent {
        @Override
        public AssistantMessage partial() {
            return message;
        }
    }
}
