package com.goodspb.piji.coding;

import com.goodspb.piji.ai.Model;
import com.goodspb.piji.ai.ThinkingLevel;
import com.goodspb.piji.coding.extension.ExtensionContext;
import com.goodspb.piji.coding.extension.ExtensionError;
import com.goodspb.piji.coding.session.SessionManager;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Consumer;

/** The {@link ExtensionContext} of one {@link AgentSession}. */
final class SessionExtensionContext implements ExtensionContext {

    private final AgentSession session;
    private final Path cwd;
    private final Consumer<ExtensionError> errors;
    private final Consumer<String> notifications;

    SessionExtensionContext(AgentSession session, Path cwd, Consumer<ExtensionError> errors,
            Consumer<String> notifications) {
        this.session = session;
        this.cwd = cwd;
        this.errors = errors;
        this.notifications = notifications;
    }

    @Override
    public Path cwd() {
        return cwd;
    }

    @Override
    public Model model() {
        return session.state().model();
    }

    @Override
    public ThinkingLevel thinkingLevel() {
        return session.state().thinking();
    }

    @Override
    public boolean isIdle() {
        return !session.state().isStreaming() && !session.isCompacting();
    }

    @Override
    public SessionManager sessionManager() {
        return session.sessionManager();
    }

    /** A run that cannot start because another began meanwhile gets the message as a follow-up instead. */
    @Override
    public void sendUserMessage(String text) {
        if (!isIdle()) {
            session.followUp(text);
            return;
        }
        CompletableFuture<Void> run = session.prompt(text);
        if (run.isCompletedExceptionally() && run.exceptionNow() instanceof IllegalStateException) {
            session.followUp(text);
            return;
        }
        run.whenComplete((ignored, failure) -> {
            if (failure != null) {
                Throwable cause = failure instanceof CompletionException && failure.getCause() != null
                        ? failure.getCause() : failure;
                errors.accept(new ExtensionError("session", "sendUserMessage", cause));
            }
        });
    }

    @Override
    public void abort() {
        session.abort();
    }

    @Override
    public void notify(String message) {
        notifications.accept(message);
    }
}
