package com.goodspb.piji.cli;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

/**
 * The spinner shown while piji works, after Pi's {@code Loader}. {@link #wake()} starts it; it then asks for its
 * message before every frame and stops by itself once there is none, so nothing has to stop it.
 */
final class WorkingIndicator {

    private static final List<String> FRAMES = List.of("⠋", "⠙", "⠹", "⠸", "⠼", "⠴", "⠦", "⠧", "⠇", "⠏");
    private static final Duration INTERVAL = Duration.ofMillis(80);

    private final Theme theme;
    private final Supplier<@Nullable String> message;
    private final Consumer<@Nullable String> line;
    private final AtomicBoolean active = new AtomicBoolean();

    /**
     * Creates an indicator.
     *
     * @param theme the styles
     * @param message what piji is doing, or {@code null} when it is idle
     * @param line receives each frame, then {@code null} when the indicator goes away
     */
    WorkingIndicator(Theme theme, Supplier<@Nullable String> message, Consumer<@Nullable String> line) {
        this.theme = theme;
        this.message = message;
        this.line = line;
    }

    /** Starts the animation if there is a message and it is not running yet. */
    void wake() {
        if (message.get() != null && active.compareAndSet(false, true)) {
            Thread.ofVirtual().name("piji-working").start(this::animate);
        }
    }

    private void animate() {
        try {
            int frame = 0;
            for (String text = message.get(); text != null; text = message.get()) {
                line.accept(theme.accent(FRAMES.get(frame)) + " " + theme.muted(text));
                frame = (frame + 1) % FRAMES.size();
                Thread.sleep(INTERVAL);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            line.accept(null);
            active.set(false);
        }
        // Work that started after the last check found the indicator still active.
        wake();
    }
}
