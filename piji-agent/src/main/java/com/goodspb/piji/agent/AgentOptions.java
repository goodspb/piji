package com.goodspb.piji.agent;

import com.goodspb.piji.ai.ApiKeyResolver;
import com.goodspb.piji.ai.Message;
import com.goodspb.piji.ai.Model;
import com.goodspb.piji.ai.PijiAi;
import com.goodspb.piji.ai.StreamOptions;
import com.goodspb.piji.ai.ThinkingLevel;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import org.jspecify.annotations.Nullable;

/**
 * How an {@link Agent} runs. Build with {@link #builder(Model)}; every option but the model has a default.
 *
 * <p>Hooks must not throw: they should return a safe default instead. A hook that throws anyway ends the
 * turn with an error message.
 *
 * @param model the model for the first request
 * @param systemPrompt the system prompt, written to the transcript as its first system message; {@code null}
 *     for none
 * @param tools the tools the model can call
 * @param thinking the thinking level
 * @param ai the client that sends requests
 * @param streamOptions base request options such as max tokens or retries; the agent sets the API key,
 *     thinking level and cancellation itself
 * @param cwd the working directory handed to tools
 * @param convertToLlm turns the transcript into the messages a request sends; the default keeps
 *     {@link LlmMessage}s and drops {@link AppMessage}s
 * @param transformContext changes the transcript for one request only, before {@code convertToLlm}; the
 *     stored transcript is not changed
 * @param prepareNextTurn runs between turns and may replace the transcript or the model
 * @param beforeToolCall may block a tool call after its arguments were validated
 * @param afterToolCall may change a tool's result
 * @param apiKeys looks up the API key before every request, for tokens that expire
 * @param steeringMode how many steering messages are taken at a time
 * @param followUpMode how many follow-up messages are taken at a time
 */
public record AgentOptions(
        Model model,
        @Nullable String systemPrompt,
        List<AgentTool> tools,
        ThinkingLevel thinking,
        PijiAi ai,
        StreamOptions streamOptions,
        Path cwd,
        Function<List<AgentMessage>, List<Message>> convertToLlm,
        UnaryOperator<List<AgentMessage>> transformContext,
        PrepareNextTurn prepareNextTurn,
        BeforeToolCall beforeToolCall,
        AfterToolCall afterToolCall,
        ApiKeyResolver apiKeys,
        QueueMode steeringMode,
        QueueMode followUpMode) {

    /**
     * Copies the tool list into an unmodifiable list.
     *
     * @param model the model
     * @param systemPrompt the system prompt, or {@code null}
     * @param tools the tools
     * @param thinking the thinking level
     * @param ai the client
     * @param streamOptions base request options
     * @param cwd the working directory
     * @param convertToLlm the transcript conversion
     * @param transformContext the per-request transform
     * @param prepareNextTurn the between-turns hook
     * @param beforeToolCall the pre-execution hook
     * @param afterToolCall the post-execution hook
     * @param apiKeys the API key lookup
     * @param steeringMode the steering queue mode
     * @param followUpMode the follow-up queue mode
     */
    public AgentOptions {
        tools = List.copyOf(tools);
    }

    /**
     * Starts options for a model, with defaults for everything else.
     *
     * @param model the model
     * @return the builder
     */
    public static Builder builder(Model model) {
        return new Builder(model);
    }

    /**
     * Returns a builder holding these options.
     *
     * @return the builder
     */
    public Builder toBuilder() {
        return new Builder(model)
                .systemPrompt(systemPrompt)
                .tools(tools)
                .thinking(thinking)
                .ai(ai)
                .streamOptions(streamOptions)
                .cwd(cwd)
                .convertToLlm(convertToLlm)
                .transformContext(transformContext)
                .prepareNextTurn(prepareNextTurn)
                .beforeToolCall(beforeToolCall)
                .afterToolCall(afterToolCall)
                .apiKeys(apiKeys)
                .steeringMode(steeringMode)
                .followUpMode(followUpMode);
    }

    /** Builds {@link AgentOptions}. */
    public static final class Builder {

        private Model model;
        private @Nullable String systemPrompt;
        private List<AgentTool> tools = List.of();
        private ThinkingLevel thinking = ThinkingLevel.OFF;
        private @Nullable PijiAi ai;
        private StreamOptions streamOptions = StreamOptions.defaults();
        private @Nullable Path cwd;
        private Function<List<AgentMessage>, List<Message>> convertToLlm = AgentMessage::llmMessages;
        private UnaryOperator<List<AgentMessage>> transformContext = UnaryOperator.identity();
        private PrepareNextTurn prepareNextTurn = PrepareNextTurn.NONE;
        private BeforeToolCall beforeToolCall = BeforeToolCall.ALLOW_ALL;
        private AfterToolCall afterToolCall = AfterToolCall.KEEP;
        private ApiKeyResolver apiKeys = provider -> null;
        private QueueMode steeringMode = QueueMode.ONE_AT_A_TIME;
        private QueueMode followUpMode = QueueMode.ONE_AT_A_TIME;

        private Builder(Model model) {
            this.model = Objects.requireNonNull(model, "model");
        }

        /**
         * Sets the model.
         *
         * @param model the model
         * @return this builder
         */
        public Builder model(Model model) {
            this.model = Objects.requireNonNull(model, "model");
            return this;
        }

        /**
         * Sets the system prompt. Default: none.
         *
         * @param systemPrompt the prompt, or {@code null}
         * @return this builder
         */
        public Builder systemPrompt(@Nullable String systemPrompt) {
            this.systemPrompt = systemPrompt;
            return this;
        }

        /**
         * Sets the tools. Default: none.
         *
         * @param tools the tools
         * @return this builder
         */
        public Builder tools(List<? extends AgentTool> tools) {
            this.tools = List.copyOf(tools);
            return this;
        }

        /**
         * Sets the thinking level. Default: {@link ThinkingLevel#OFF}.
         *
         * @param thinking the level
         * @return this builder
         */
        public Builder thinking(ThinkingLevel thinking) {
            this.thinking = Objects.requireNonNull(thinking, "thinking");
            return this;
        }

        /**
         * Sets the client. Default: {@link PijiAi#defaults()}.
         *
         * @param ai the client
         * @return this builder
         */
        public Builder ai(PijiAi ai) {
            this.ai = Objects.requireNonNull(ai, "ai");
            return this;
        }

        /**
         * Sets the base request options. Default: {@link StreamOptions#defaults()}.
         *
         * @param streamOptions the options
         * @return this builder
         */
        public Builder streamOptions(StreamOptions streamOptions) {
            this.streamOptions = Objects.requireNonNull(streamOptions, "streamOptions");
            return this;
        }

        /**
         * Sets the working directory for tools. Default: the process's current directory.
         *
         * @param cwd the directory
         * @return this builder
         */
        public Builder cwd(Path cwd) {
            this.cwd = Objects.requireNonNull(cwd, "cwd");
            return this;
        }

        /**
         * Sets the transcript conversion. Default: {@link AgentMessage#llmMessages(List)}.
         *
         * @param convertToLlm the conversion
         * @return this builder
         */
        public Builder convertToLlm(Function<List<AgentMessage>, List<Message>> convertToLlm) {
            this.convertToLlm = Objects.requireNonNull(convertToLlm, "convertToLlm");
            return this;
        }

        /**
         * Sets the per-request transform. Default: none.
         *
         * @param transformContext the transform
         * @return this builder
         */
        public Builder transformContext(UnaryOperator<List<AgentMessage>> transformContext) {
            this.transformContext = Objects.requireNonNull(transformContext, "transformContext");
            return this;
        }

        /**
         * Sets the between-turns hook. Default: {@link PrepareNextTurn#NONE}.
         *
         * @param prepareNextTurn the hook
         * @return this builder
         */
        public Builder prepareNextTurn(PrepareNextTurn prepareNextTurn) {
            this.prepareNextTurn = Objects.requireNonNull(prepareNextTurn, "prepareNextTurn");
            return this;
        }

        /**
         * Sets the pre-execution hook. Default: {@link BeforeToolCall#ALLOW_ALL}.
         *
         * @param beforeToolCall the hook
         * @return this builder
         */
        public Builder beforeToolCall(BeforeToolCall beforeToolCall) {
            this.beforeToolCall = Objects.requireNonNull(beforeToolCall, "beforeToolCall");
            return this;
        }

        /**
         * Sets the post-execution hook. Default: {@link AfterToolCall#KEEP}.
         *
         * @param afterToolCall the hook
         * @return this builder
         */
        public Builder afterToolCall(AfterToolCall afterToolCall) {
            this.afterToolCall = Objects.requireNonNull(afterToolCall, "afterToolCall");
            return this;
        }

        /**
         * Sets the API key lookup, asked before every request when the request options carry no key.
         * Default: none, which leaves the key to the client's own lookup.
         *
         * @param apiKeys the lookup
         * @return this builder
         */
        public Builder apiKeys(ApiKeyResolver apiKeys) {
            this.apiKeys = Objects.requireNonNull(apiKeys, "apiKeys");
            return this;
        }

        /**
         * Sets how many steering messages are taken at a time. Default: {@link QueueMode#ONE_AT_A_TIME}.
         *
         * @param steeringMode the mode
         * @return this builder
         */
        public Builder steeringMode(QueueMode steeringMode) {
            this.steeringMode = Objects.requireNonNull(steeringMode, "steeringMode");
            return this;
        }

        /**
         * Sets how many follow-up messages are taken at a time. Default: {@link QueueMode#ONE_AT_A_TIME}.
         *
         * @param followUpMode the mode
         * @return this builder
         */
        public Builder followUpMode(QueueMode followUpMode) {
            this.followUpMode = Objects.requireNonNull(followUpMode, "followUpMode");
            return this;
        }

        /**
         * Builds the options.
         *
         * @return the options
         * @throws IllegalArgumentException if two tools share a name
         */
        public AgentOptions build() {
            AgentTools.requireUniqueNames(tools);
            return new AgentOptions(
                    model,
                    systemPrompt,
                    tools,
                    thinking,
                    ai == null ? PijiAi.defaults() : ai,
                    streamOptions,
                    cwd == null ? Path.of("").toAbsolutePath() : cwd,
                    convertToLlm,
                    transformContext,
                    prepareNextTurn,
                    beforeToolCall,
                    afterToolCall,
                    apiKeys,
                    steeringMode,
                    followUpMode);
        }
    }
}
