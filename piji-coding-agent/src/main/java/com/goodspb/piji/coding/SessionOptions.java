package com.goodspb.piji.coding;

import com.goodspb.piji.agent.AgentOptions;
import com.goodspb.piji.agent.AgentTool;
import com.goodspb.piji.ai.ApiKeyResolver;
import com.goodspb.piji.ai.Model;
import com.goodspb.piji.ai.PijiAi;
import com.goodspb.piji.ai.StreamOptions;
import com.goodspb.piji.ai.ThinkingLevel;
import com.goodspb.piji.coding.extension.ExtensionContext;
import com.goodspb.piji.coding.extension.ExtensionError;
import com.goodspb.piji.coding.extension.PijiExtension;
import com.goodspb.piji.coding.resources.Prompt;
import com.goodspb.piji.coding.resources.Prompts;
import com.goodspb.piji.coding.resources.Skill;
import com.goodspb.piji.coding.resources.Skills;
import com.goodspb.piji.coding.session.SessionManager;
import com.goodspb.piji.session.SessionMessage;
import com.goodspb.piji.session.compaction.CompactionSettings;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;
import org.jspecify.annotations.Nullable;

/**
 * How an {@link AgentSession} runs.
 *
 * @param agent the agent's options; its {@code systemPrompt} is not used, the session builds the prompt
 * @param customPrompt replaces the default preamble and drops the tool list and rules; {@code null} for the
 *     default
 * @param appendSystemPrompt text appended as the {@code addendum} section; empty for none
 * @param contextFiles project instructions shown in the {@code project_context} section, such as those found by
 *     {@link ContextFiles#load}
 * @param skills skills listed in the {@code skills} section, such as those found by {@link Skills#load}
 * @param prompts prompts that {@code /name [args]} expands, such as those found by {@link Prompts#load}
 * @param sessionManager where the conversation is kept; a session that already holds messages is continued
 * @param compaction when the context is compacted automatically, and how much of it is kept
 * @param extensions extensions to load into the session, in order
 * @param extensionErrors receives extensions' failures; the session goes on after each
 * @param notifications receives what extensions show the user with {@link ExtensionContext#notify}
 */
public record SessionOptions(
        AgentOptions agent,
        @Nullable String customPrompt,
        String appendSystemPrompt,
        List<SystemPrompt.ContextFile> contextFiles,
        List<Skill> skills,
        List<Prompt> prompts,
        SessionManager sessionManager,
        CompactionSettings compaction,
        List<PijiExtension> extensions,
        Consumer<ExtensionError> extensionErrors,
        Consumer<String> notifications) {

    /**
     * Checks the arguments.
     *
     * @param agent the agent's options
     * @param customPrompt a replacement preamble, or {@code null}
     * @param appendSystemPrompt addendum text
     * @param contextFiles project instructions
     * @param skills skills
     * @param prompts prompts
     * @param sessionManager the session store
     * @param compaction the compaction settings
     * @param extensions the extensions
     * @param extensionErrors where extension failures go
     * @param notifications where extension notifications go
     */
    public SessionOptions {
        Objects.requireNonNull(agent, "agent");
        Objects.requireNonNull(sessionManager, "sessionManager");
        Objects.requireNonNull(appendSystemPrompt, "appendSystemPrompt");
        Objects.requireNonNull(compaction, "compaction");
        contextFiles = List.copyOf(contextFiles);
        skills = List.copyOf(skills);
        prompts = List.copyOf(prompts);
        extensions = List.copyOf(extensions);
        Objects.requireNonNull(extensionErrors, "extensionErrors");
        Objects.requireNonNull(notifications, "notifications");
    }

    /**
     * Starts options for a model, with the default tools and the current directory.
     *
     * @param model the model
     * @return a builder
     */
    public static Builder builder(Model model) {
        return new Builder(model);
    }

    /** Builds {@link SessionOptions}. */
    public static final class Builder {

        private final AgentOptions.Builder agent;
        private @Nullable String customPrompt;
        private String appendSystemPrompt = "";
        private List<SystemPrompt.ContextFile> contextFiles = List.of();
        private List<Skill> skills = List.of();
        private List<Prompt> prompts = List.of();
        private @Nullable SessionManager sessionManager;
        private CompactionSettings compaction = CompactionSettings.DEFAULT;
        private List<PijiExtension> extensions = List.of();
        private Consumer<ExtensionError> extensionErrors = error -> System.err.println(error.message());
        private Consumer<String> notifications = System.err::println;

        private Builder(Model model) {
            this.agent = AgentOptions.builder(model).tools(CodingTools.defaults())
                    .convertToLlm(SessionMessage::convertToLlm);
        }

        /**
         * Sets the working directory. Default: the current directory.
         *
         * @param cwd the directory
         * @return this builder
         */
        public Builder cwd(Path cwd) {
            agent.cwd(cwd);
            return this;
        }

        /**
         * Sets the tools. Default: {@link CodingTools#defaults()}.
         *
         * @param tools the tools
         * @return this builder
         */
        public Builder tools(List<? extends AgentTool> tools) {
            agent.tools(tools);
            return this;
        }

        /**
         * Sets the thinking level. Default: {@link ThinkingLevel#OFF}.
         *
         * @param thinking the level
         * @return this builder
         */
        public Builder thinking(ThinkingLevel thinking) {
            agent.thinking(thinking);
            return this;
        }

        /**
         * Sets the client that sends requests. Default: {@link PijiAi#defaults()}.
         *
         * @param ai the client
         * @return this builder
         */
        public Builder ai(PijiAi ai) {
            agent.ai(ai);
            return this;
        }

        /**
         * Sets base request options such as max tokens or retries.
         *
         * @param streamOptions the options
         * @return this builder
         */
        public Builder streamOptions(StreamOptions streamOptions) {
            agent.streamOptions(streamOptions);
            return this;
        }

        /**
         * Sets how API keys are looked up before every request. Default: from environment variables.
         *
         * @param apiKeys the resolver
         * @return this builder
         */
        public Builder apiKeys(ApiKeyResolver apiKeys) {
            agent.apiKeys(apiKeys);
            return this;
        }

        /**
         * Replaces the default preamble; the tool list and rules are left out.
         *
         * @param customPrompt the preamble, or {@code null} for the default
         * @return this builder
         */
        public Builder customPrompt(@Nullable String customPrompt) {
            this.customPrompt = customPrompt;
            return this;
        }

        /**
         * Sets text appended to the prompt as the {@code addendum} section.
         *
         * @param appendSystemPrompt the text; empty for none
         * @return this builder
         */
        public Builder appendSystemPrompt(String appendSystemPrompt) {
            this.appendSystemPrompt = Objects.requireNonNull(appendSystemPrompt, "appendSystemPrompt");
            return this;
        }

        /**
         * Sets the project instructions. Default: none; the session does not search for files itself.
         *
         * @param contextFiles the files, such as those found by {@link ContextFiles#load}
         * @return this builder
         */
        public Builder contextFiles(List<SystemPrompt.ContextFile> contextFiles) {
            this.contextFiles = List.copyOf(contextFiles);
            return this;
        }

        /**
         * Sets the skills. Default: none; the session does not search for skills itself.
         *
         * @param skills the skills, such as those found by {@link Skills#load}
         * @return this builder
         */
        public Builder skills(List<Skill> skills) {
            this.skills = List.copyOf(skills);
            return this;
        }

        /**
         * Sets the prompts. Default: none; the session does not search for prompts itself.
         *
         * @param prompts the prompts, such as those found by {@link Prompts#load}
         * @return this builder
         */
        public Builder prompts(List<Prompt> prompts) {
            this.prompts = List.copyOf(prompts);
            return this;
        }

        /**
         * Sets where the conversation is kept. Default: {@link SessionManager#inMemory} for the working
         * directory.
         *
         * @param sessionManager the session store; one that already holds messages is continued
         * @return this builder
         */
        public Builder sessionManager(SessionManager sessionManager) {
            this.sessionManager = Objects.requireNonNull(sessionManager, "sessionManager");
            return this;
        }

        /**
         * Sets the compaction settings, such as those read from {@code settings.json}. Default:
         * {@link CompactionSettings#DEFAULT}.
         *
         * @param compaction the settings
         * @return this builder
         */
        public Builder compaction(CompactionSettings compaction) {
            this.compaction = Objects.requireNonNull(compaction, "compaction");
            return this;
        }

        /**
         * Sets the extensions to load, in order. Default: none.
         *
         * @param extensions the extensions
         * @return this builder
         */
        public Builder extensions(List<? extends PijiExtension> extensions) {
            this.extensions = List.copyOf(extensions);
            return this;
        }

        /**
         * Sets where extension failures go. Default: a line on standard error.
         *
         * @param extensionErrors receives each failure
         * @return this builder
         */
        public Builder extensionErrors(Consumer<ExtensionError> extensionErrors) {
            this.extensionErrors = Objects.requireNonNull(extensionErrors, "extensionErrors");
            return this;
        }

        /**
         * Sets where extension notifications go. Default: standard error.
         *
         * @param notifications receives each message
         * @return this builder
         */
        public Builder notifications(Consumer<String> notifications) {
            this.notifications = Objects.requireNonNull(notifications, "notifications");
            return this;
        }

        /**
         * Builds the options.
         *
         * @return the options
         * @throws IllegalArgumentException if two tools share a name
         */
        public SessionOptions build() {
            AgentOptions built = agent.build();
            SessionManager sessions = sessionManager != null ? sessionManager : SessionManager.inMemory(built.cwd());
            return new SessionOptions(built, customPrompt, appendSystemPrompt, contextFiles, skills, prompts, sessions,
                    compaction, extensions, extensionErrors, notifications);
        }
    }
}
