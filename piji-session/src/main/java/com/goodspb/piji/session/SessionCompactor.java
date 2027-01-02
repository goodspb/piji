package com.goodspb.piji.session;

import com.goodspb.piji.agent.Agent;
import com.goodspb.piji.agent.AgentEvent;
import com.goodspb.piji.agent.AgentMessage;
import com.goodspb.piji.agent.AgentOptions;
import com.goodspb.piji.agent.AgentState;
import com.goodspb.piji.agent.LlmMessage;
import com.goodspb.piji.agent.Subscription;
import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.CancellationToken;
import com.goodspb.piji.ai.ContextOverflow;
import com.goodspb.piji.ai.Model;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.StreamOptions;
import com.goodspb.piji.ai.SystemMessage;
import com.goodspb.piji.ai.Transcripts;
import com.goodspb.piji.ai.UserMessage;
import com.goodspb.piji.session.CompactionEvent.Reason;
import com.goodspb.piji.session.SessionEntry.CompactionEntry;
import com.goodspb.piji.session.compaction.CompactionException;
import com.goodspb.piji.session.compaction.CompactionPreparation;
import com.goodspb.piji.session.compaction.CompactionResult;
import com.goodspb.piji.session.compaction.CompactionSettings;
import com.goodspb.piji.session.compaction.ContextTokens;
import com.goodspb.piji.session.compaction.Summarizer;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import org.jspecify.annotations.Nullable;

/**
 * The compaction side of {@link SessionAgent}, Pi's {@code compact}, {@code _checkCompaction} and
 * {@code _runAutoCompaction}: manual compaction, the threshold checks before a prompt, between turns and after
 * a run, and the one compact-and-retry attempt after a context overflow.
 */
final class SessionCompactor {

    private static final String OVERFLOW_RECOVERY_FAILED = "Context overflow recovery failed after one "
            + "compact-and-retry attempt. Try reducing context or switching to a larger-context model.";
    private static final String LENGTH_RECOVERY_FAILED =
            "Truncated response recovery failed after one compact-and-retry attempt.";

    private final Agent agent;
    private final Session session;
    private final CompactionSettings settings;
    private final SessionAgentOptions options;
    private final List<Consumer<CompactionEvent>> listeners = new CopyOnWriteArrayList<>();
    private volatile @Nullable CancellationToken running;
    private volatile boolean overflowRecoveryAttempted;
    private volatile boolean thresholdCompactionFailed;

    SessionCompactor(Agent agent, SessionAgentOptions options) {
        this.agent = agent;
        this.options = options;
        this.session = options.session();
        this.settings = options.compaction();
    }

    Subscription subscribe(Consumer<CompactionEvent> listener) {
        listeners.add(listener);
        return () -> listeners.remove(listener);
    }

    boolean isCompacting() {
        return running != null;
    }

    /** Cancels the running compaction, if any. */
    void abort() {
        CancellationToken token = running;
        if (token != null) {
            token.cancel();
        }
    }

    /**
     * Called when a prompt starts, before its first check. A threshold compaction that fails is not tried again
     * until the next prompt: the context stays past the threshold, so every later turn would send the same
     * request again. Overflow recovery and manual compaction are not affected.
     */
    void onPrompt() {
        thresholdCompactionFailed = false;
    }

    /** As Pi, a new user message, or a response that ended normally, allows another overflow recovery. */
    void onEvent(AgentEvent event) {
        switch (event) {
            case AgentEvent.MessageStart(LlmMessage(UserMessage user)) -> overflowRecoveryAttempted = false;
            case AgentEvent.MessageEnd(LlmMessage(AssistantMessage assistant)) -> {
                if (assistant.stopReason() != StopReason.ERROR && assistant.stopReason() != StopReason.LENGTH) {
                    overflowRecoveryAttempted = false;
                }
            }
            default -> { }
        }
    }

    /**
     * Compacts at the user's request, whatever the settings say. The agent must be idle.
     *
     * @throws CompactionException if there is nothing to compact or the summary fails
     */
    CompactionResult compact(@Nullable String customInstructions) {
        CancellationToken token = CancellationToken.create();
        running = token;
        emit(new CompactionEvent.Start(Reason.MANUAL));
        try {
            List<SessionEntry> path = session.branchPath();
            CompactionPreparation preparation = CompactionPreparation.prepare(path, settings.keepRecentTokens())
                    .orElseThrow(() -> new CompactionException(!path.isEmpty()
                            && path.getLast() instanceof CompactionEntry
                            ? "Already compacted" : "Nothing to compact (session too small)"));
            CompactionResult result = summarize(preparation, token, customInstructions);
            agent.replaceMessages(session.buildContext().messages());
            running = null;
            emit(new CompactionEvent.End(Reason.MANUAL, result, false, false, null));
            return result;
        } catch (RuntimeException e) {
            boolean aborted = token.isCancelled();
            running = null;
            emit(new CompactionEvent.End(Reason.MANUAL, null, aborted, false,
                    aborted ? null : "Compaction failed: " + e.getMessage()));
            throw e;
        } finally {
            running = null;
        }
    }

    /**
     * Pi's {@code _checkCompaction}, run after a run and before a prompt, while the agent is idle.
     *
     * @param message the newest assistant message
     * @param skipAborted whether an aborted response is left alone; the check before a prompt includes it
     * @return whether the agent should continue: to retry after an overflow, or for queued messages
     */
    boolean check(AssistantMessage message, boolean skipAborted) {
        if (!settings.enabled() || skipAborted && message.stopReason() == StopReason.ABORTED) {
            return false;
        }
        Model model = agent.state().model();
        // An overflow from another model says nothing about the current one.
        boolean sameModel = message.provider().equals(model.provider()) && message.model().equals(model.id());
        CompactionEntry latest = latestCompaction();
        // A response from before the newest compaction measured the old, larger context.
        if (latest != null && !message.timestamp().isAfter(latest.timestamp())) {
            return false;
        }
        boolean overflow = sameModel && ContextOverflow.isOverflow(message, model.contextWindow());
        boolean truncated = sameModel && ContextOverflow.isRecoverableLength(message, model.maxTokens());
        if (overflow || truncated) {
            return recoverFromOverflow(message, overflow);
        }
        long contextTokens = ContextTokens.fromUsage(message.usage());
        if (message.stopReason() == StopReason.ERROR || contextTokens == 0) {
            // Without usage, estimate from the newest response that has some.
            List<AgentMessage> messages = agent.state().messages();
            ContextTokens.Estimate estimate = ContextTokens.estimate(messages);
            Integer index = estimate.lastUsageIndex();
            if (index != null && latest != null && messages.get(index) instanceof LlmMessage(AssistantMessage a)
                    && !a.timestamp().isAfter(latest.timestamp())) {
                return false;
            }
            contextTokens = estimate.tokens();
        }
        if (model.contextWindow() > 0 && settings.shouldCompact(contextTokens, model.contextWindow())) {
            return compactAutomatically(Reason.THRESHOLD, false, true) && agent.hasQueuedMessages();
        }
        return false;
    }

    /**
     * Pi's {@code _compactBeforeNextAssistantResponse}: compacts between two turns of a run when the context
     * has grown past the threshold.
     *
     * @return the compacted transcript, or {@code null} if nothing was compacted
     */
    @Nullable List<AgentMessage> beforeNextTurn() {
        Model model = agent.state().model();
        if (!settings.enabled() || model.contextWindow() <= 0) {
            return null;
        }
        long contextTokens = CompactionPreparation.contextTokens(session.branchPath());
        if (!settings.shouldCompact(contextTokens, model.contextWindow())) {
            return null;
        }
        return compactAutomatically(Reason.THRESHOLD, false, false) ? session.buildContext().messages() : null;
    }

    /**
     * Pi's overflow cases. A response that completed is kept and the context compacted; a failed or truncated
     * one is dropped and its turn retried after compaction, once.
     */
    private boolean recoverFromOverflow(AssistantMessage message, boolean overflow) {
        boolean willRetry = message.stopReason() != StopReason.STOP;
        if (!willRetry) {
            return compactAutomatically(Reason.OVERFLOW, false, true) && agent.hasQueuedMessages();
        }
        if (overflowRecoveryAttempted) {
            emit(new CompactionEvent.End(Reason.OVERFLOW, null, false, false,
                    overflow ? OVERFLOW_RECOVERY_FAILED : LENGTH_RECOVERY_FAILED));
            return false;
        }
        overflowRecoveryAttempted = true;
        omit(message);
        return compactAutomatically(Reason.OVERFLOW, true, true);
    }

    /**
     * Takes the failed response out of the context for good: the branch moves back to its parent, so the
     * response stays in the session file on a branch of its own. Pi records a {@code context_edit} instead.
     */
    private void omit(AssistantMessage message) {
        List<SessionEntry> path = session.branchPath();
        if (!path.isEmpty() && path.getLast() instanceof SessionEntry.MessageEntry entry
                && entry.message().equals(AgentMessage.of(message))) {
            if (entry.parentId() == null) {
                session.resetLeaf();
            } else {
                session.branch(entry.parentId());
            }
            agent.replaceMessages(session.buildContext().messages());
        }
    }

    /**
     * Pi's {@code _runAutoCompaction}. Failures are reported in the end event, never thrown.
     *
     * @param idle whether the agent is idle; its transcript is then replaced here, while during a run the caller
     *     hands the new transcript to the loop
     * @return whether a compaction was written
     */
    private boolean compactAutomatically(Reason reason, boolean willRetry, boolean idle) {
        if (reason == Reason.THRESHOLD && thresholdCompactionFailed) {
            return false;
        }
        Optional<CompactionPreparation> preparation =
                CompactionPreparation.prepare(session.branchPath(), settings.keepRecentTokens());
        if (preparation.isEmpty()) {
            return false;
        }
        CancellationToken token = CancellationToken.create();
        running = token;
        emit(new CompactionEvent.Start(reason));
        try {
            CompactionResult result = summarize(preparation.get(), token, null);
            if (idle) {
                agent.replaceMessages(session.buildContext().messages());
            }
            running = null;
            emit(new CompactionEvent.End(reason, result, false, willRetry, null));
            return true;
        } catch (RuntimeException e) {
            boolean aborted = token.isCancelled();
            running = null;
            if (reason == Reason.THRESHOLD) {
                thresholdCompactionFailed = true;
            }
            String prefix = reason == Reason.OVERFLOW ? "Context overflow recovery failed: " : "Auto-compaction failed: ";
            emit(new CompactionEvent.End(reason, null, aborted, false, aborted ? null : prefix + e.getMessage()));
            return false;
        } finally {
            running = null;
        }
    }

    /** Writes the summary with the session's model and records the compaction entry. */
    private CompactionResult summarize(CompactionPreparation preparation, CancellationToken token,
            @Nullable String customInstructions) {
        AgentState state = agent.state();
        Model model = state.model();
        AgentOptions agentOptions = options.agent();
        StreamOptions request = agentOptions.streamOptions().withThinking(state.thinking()).withCancel(token);
        String key = agentOptions.apiKeys().apiKey(model.provider());
        if (key != null) {
            request = request.withApiKey(key);
        }
        CompactionResult result = new Summarizer(agentOptions.ai(), model, request, options.compactionPrompts(),
                options.compactionDetails()).summarize(preparation, customInstructions);
        if (token.isCancelled()) {
            throw new CompactionException("Compaction cancelled");
        }
        SystemMessage system = Transcripts.currentSystemMessage(
                AgentMessage.llmMessages(session.buildContext().messages())).orElse(null);
        session.appendCompaction(result.summary(), result.firstKeptEntryId(), result.tokensBefore(), system,
                result.details());
        return result;
    }

    private @Nullable CompactionEntry latestCompaction() {
        List<SessionEntry> path = session.branchPath();
        for (SessionEntry entry : path.reversed()) {
            if (entry instanceof CompactionEntry compaction) {
                return compaction;
            }
        }
        return null;
    }

    private void emit(CompactionEvent event) {
        for (Consumer<CompactionEvent> listener : listeners) {
            listener.accept(event);
        }
    }
}
