package com.goodspb.piji.session;

import com.goodspb.piji.agent.AgentMessage;
import com.goodspb.piji.agent.AgentOptions;
import com.goodspb.piji.agent.AppMessage;
import com.goodspb.piji.ai.Message;
import com.goodspb.piji.session.compaction.CompactionDetails;
import com.goodspb.piji.session.compaction.CompactionPrompts;
import com.goodspb.piji.session.compaction.CompactionSettings;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Stream;

/**
 * How a {@link SessionAgent} runs. Use the {@linkplain #builder builder}: it also makes sure the model sees the
 * session's own messages, such as compaction summaries. Options created directly need a
 * {@link AgentOptions#convertToLlm} that does so, such as {@link SessionMessage#convertToLlm}.
 *
 * @param agent the agent's options; {@code prompt} is used instead of its {@code systemPrompt}
 * @param session where the conversation is kept; a session that already holds messages is continued
 * @param prompt the system prompt
 * @param compaction when the context is compacted automatically, and how much of it is kept
 * @param compactionPrompts what the model is asked when it writes a summary
 * @param compactionDetails what else is added to a summary
 * @param recordedMessages which of the application's own messages sent through a run are recorded in the session;
 *     {@link SessionMessage.CustomMessage}s always are
 */
public record SessionAgentOptions(
        AgentOptions agent,
        Session session,
        PromptSections prompt,
        CompactionSettings compaction,
        CompactionPrompts compactionPrompts,
        CompactionDetails compactionDetails,
        Predicate<AppMessage> recordedMessages) {

    /**
     * Checks the arguments.
     *
     * @param agent the agent's options
     * @param session where the conversation is kept
     * @param prompt the system prompt
     * @param compaction the compaction settings
     * @param compactionPrompts the summarization prompts
     * @param compactionDetails what else is added to a summary
     * @param recordedMessages which of the application's own messages are recorded
     */
    public SessionAgentOptions {
        Objects.requireNonNull(agent, "agent");
        Objects.requireNonNull(session, "session");
        Objects.requireNonNull(prompt, "prompt");
        Objects.requireNonNull(compaction, "compaction");
        Objects.requireNonNull(compactionPrompts, "compactionPrompts");
        Objects.requireNonNull(compactionDetails, "compactionDetails");
        Objects.requireNonNull(recordedMessages, "recordedMessages");
    }

    /**
     * Starts options for an agent and a session.
     *
     * @param agent the agent's options, including its system prompt
     * @param session where the conversation is kept; a session that already holds messages is continued
     * @return a builder
     */
    public static Builder builder(AgentOptions agent, Session session) {
        return new Builder(agent, session);
    }

    /** Builds {@link SessionAgentOptions}. */
    public static final class Builder {

        private final AgentOptions agent;
        private final Session session;
        private PromptSections prompt;
        private CompactionSettings compaction = CompactionSettings.DEFAULT;
        private CompactionPrompts compactionPrompts = CompactionPrompts.DEFAULT;
        private CompactionDetails compactionDetails = CompactionDetails.NONE;
        private Predicate<AppMessage> recordedMessages = message -> true;

        private Builder(AgentOptions agent, Session session) {
            this.agent = Objects.requireNonNull(agent, "agent");
            this.session = Objects.requireNonNull(session, "session");
            this.prompt = PromptSections.of(agent.systemPrompt());
        }

        /**
         * Sets a system prompt made of sections. Default: the agent options' {@code systemPrompt}.
         *
         * @param prompt provides the sections
         * @return this builder
         */
        public Builder prompt(PromptSections prompt) {
            this.prompt = Objects.requireNonNull(prompt, "prompt");
            return this;
        }

        /**
         * Sets when the context is compacted. Default: {@link CompactionSettings#DEFAULT}.
         *
         * @param compaction the settings
         * @return this builder
         */
        public Builder compaction(CompactionSettings compaction) {
            this.compaction = Objects.requireNonNull(compaction, "compaction");
            return this;
        }

        /**
         * Sets what the model is asked when it writes a summary. Default: {@link CompactionPrompts#DEFAULT}, which
         * suits an agent that works on a task.
         *
         * @param compactionPrompts the prompts
         * @return this builder
         */
        public Builder compactionPrompts(CompactionPrompts compactionPrompts) {
            this.compactionPrompts = Objects.requireNonNull(compactionPrompts, "compactionPrompts");
            return this;
        }

        /**
         * Sets what else is added to a summary. Default: {@link CompactionDetails#NONE}.
         *
         * @param compactionDetails collects the details
         * @return this builder
         */
        public Builder compactionDetails(CompactionDetails compactionDetails) {
            this.compactionDetails = Objects.requireNonNull(compactionDetails, "compactionDetails");
            return this;
        }

        /**
         * Sets which of the application's own messages sent through a run are recorded. Default: all of them, so
         * the session's store must be able to hold them. A message that is not recorded leaves the context when it
         * is next rebuilt from the session, as after a compaction.
         *
         * @param recordedMessages returns {@code true} for a message to record
         * @return this builder
         */
        public Builder recordedMessages(Predicate<AppMessage> recordedMessages) {
            this.recordedMessages = Objects.requireNonNull(recordedMessages, "recordedMessages");
            return this;
        }

        /**
         * Builds the options. The agent's {@code convertToLlm} then gets every {@link ContextMessage} as the
         * messages it stands for.
         *
         * @return the options
         */
        public SessionAgentOptions build() {
            Function<List<AgentMessage>, List<Message>> convert = agent.convertToLlm();
            AgentOptions converting = agent.toBuilder()
                    .convertToLlm(messages -> convert.apply(expandContext(messages)))
                    .build();
            return new SessionAgentOptions(converting, session, prompt, compaction, compactionPrompts,
                    compactionDetails, recordedMessages);
        }

        private static List<AgentMessage> expandContext(List<AgentMessage> messages) {
            return messages.stream()
                    .flatMap(message -> message instanceof ContextMessage context
                            ? context.toLlm().stream().map(AgentMessage::of) : Stream.of(message))
                    .toList();
        }
    }
}
