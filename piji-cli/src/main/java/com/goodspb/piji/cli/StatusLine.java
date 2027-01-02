package com.goodspb.piji.cli;

import com.goodspb.piji.agent.LlmMessage;
import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.Model;
import com.goodspb.piji.ai.ThinkingLevel;
import com.goodspb.piji.ai.Usage;
import com.goodspb.piji.coding.compaction.CompactionPreparation;
import com.goodspb.piji.coding.session.SessionEntry;
import com.goodspb.piji.session.compaction.ContextTokens;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.jspecify.annotations.Nullable;

/**
 * The two status lines printed after each run, after Pi's footer: the working directory with the git branch,
 * then the token totals, cost and context use on the left and the model and thinking level on the right.
 */
final class StatusLine {

    private static final int MIN_PADDING = 2;
    private static final int DEFAULT_WIDTH = 80;
    private static final double WARN_PERCENT = 70;
    private static final double ERROR_PERCENT = 90;

    /**
     * What the status shows.
     *
     * @param cwd the session's working directory
     * @param home the user's home directory, shown as {@code ~}
     * @param branch the git branch, if any
     * @param model the current model
     * @param thinking the current thinking level
     * @param showProvider whether models of more than one provider are available, so the provider is shown
     * @param entries every entry of the session, for the totals
     * @param path the current branch of the session, from the root to the leaf, for the context use
     */
    record Snapshot(
            Path cwd, Path home, @Nullable String branch, Model model, ThinkingLevel thinking, boolean showProvider,
            List<SessionEntry> entries, List<SessionEntry> path) {}

    private final Theme theme;

    StatusLine(Theme theme) {
        this.theme = theme;
    }

    List<String> render(Snapshot snapshot, int columns) {
        int width = columns <= 0 ? DEFAULT_WIDTH : columns;
        String pwd = cwd(snapshot.cwd(), snapshot.home())
                + (snapshot.branch() == null ? "" : " (" + snapshot.branch() + ")");
        String left = stats(snapshot);
        String right = right(snapshot, false);
        if (snapshot.showProvider()) {
            String withProvider = right(snapshot, true);
            right = visible(left) + MIN_PADDING + withProvider.length() <= width ? withProvider : right;
        }
        int room = width - visible(left) - MIN_PADDING;
        String stats;
        if (room >= right.length()) {
            stats = left + theme.muted(" ".repeat(width - visible(left) - right.length()) + right);
        } else if (room > 0) {
            stats = left + theme.muted(" ".repeat(MIN_PADDING) + right.substring(0, room));
        } else {
            stats = left;
        }
        return List.of(theme.muted(truncate(pwd, width)), stats);
    }

    /** The token totals over every entry, as Pi sums them, then the context use. */
    private String stats(Snapshot snapshot) {
        long input = 0;
        long output = 0;
        long cacheRead = 0;
        long cacheWrite = 0;
        double cost = 0;
        @Nullable Double cacheHitRate = null;
        for (SessionEntry entry : snapshot.entries()) {
            if (entry instanceof SessionEntry.MessageEntry(var id, var parent, var time,
                    LlmMessage(AssistantMessage message))) {
                Usage usage = message.usage();
                input += usage.input();
                output += usage.output();
                cacheRead += usage.cacheRead();
                cacheWrite += usage.cacheWrite();
                cost += usage.cost().total();
                long prompt = usage.input() + usage.cacheRead() + usage.cacheWrite();
                cacheHitRate = prompt > 0 ? usage.cacheRead() * 100.0 / prompt : null;
            }
        }
        var parts = new ArrayList<String>();
        if (input > 0) {
            parts.add("↑" + tokens(input));
        }
        if (output > 0) {
            parts.add("↓" + tokens(output));
        }
        if (cacheRead > 0) {
            parts.add("R" + tokens(cacheRead));
        }
        if (cacheWrite > 0) {
            parts.add("W" + tokens(cacheWrite));
        }
        if ((cacheRead > 0 || cacheWrite > 0) && cacheHitRate != null) {
            parts.add(String.format(Locale.ROOT, "CH%.1f%%", cacheHitRate));
        }
        if (cost > 0) {
            parts.add(String.format(Locale.ROOT, "$%.3f", cost));
        }
        String muted = theme.muted(String.join(" ", parts) + (parts.isEmpty() ? "" : " "));
        return muted + context(snapshot);
    }

    /**
     * The context use, Pi's {@code getContextUsage}: the newest answer's usage plus an estimate of the messages
     * after it, against the context window. Right after a compaction it is unknown, shown as {@code ?}, until an
     * answer measures the compacted context.
     */
    private String context(Snapshot snapshot) {
        int window = snapshot.model().contextWindow();
        if (window <= 0 || !measuredSinceCompaction(snapshot.path())) {
            return theme.muted("?/" + tokens(window));
        }
        double percent = CompactionPreparation.contextTokens(snapshot.path()) * 100.0 / window;
        String text = String.format(Locale.ROOT, "%.1f%%/%s", percent, tokens(window));
        if (percent > ERROR_PERCENT) {
            return theme.error(text);
        }
        return percent > WARN_PERCENT ? theme.warning(text) : theme.muted(text);
    }

    /** Whether an answer with usage came after the newest compaction; also when there is no compaction. */
    private static boolean measuredSinceCompaction(List<SessionEntry> path) {
        for (SessionEntry entry : path.reversed()) {
            if (entry instanceof SessionEntry.CompactionEntry) {
                return false;
            }
            if (entry instanceof SessionEntry.MessageEntry message
                    && ContextTokens.usage(message.message()).isPresent()) {
                return true;
            }
        }
        return true;
    }

    private static String right(Snapshot snapshot, boolean provider) {
        Model model = snapshot.model();
        String text = model.id();
        if (model.reasoning()) {
            text += snapshot.thinking() == ThinkingLevel.OFF ? " • thinking off"
                    : " • " + snapshot.thinking().name().toLowerCase(Locale.ROOT);
        }
        return provider ? "(" + model.provider() + ") " + text : text;
    }

    /** The directory, as {@code ~} or under {@code ~/} when inside the home directory. */
    static String cwd(Path cwd, Path home) {
        Path dir = cwd.toAbsolutePath().normalize();
        Path homeDir = home.toAbsolutePath().normalize();
        if (dir.equals(homeDir)) {
            return "~";
        }
        return dir.startsWith(homeDir) ? "~/" + homeDir.relativize(dir) : dir.toString();
    }

    /** Pi's {@code formatTokens}: 999, 1.2k, 45k, 1.5M, 12M. */
    static String tokens(long count) {
        if (count < 1_000) {
            return Long.toString(count);
        }
        if (count < 10_000) {
            return String.format(Locale.ROOT, "%.1fk", count / 1_000.0);
        }
        if (count < 1_000_000) {
            return Math.round(count / 1_000.0) + "k";
        }
        if (count < 10_000_000) {
            return String.format(Locale.ROOT, "%.1fM", count / 1_000_000.0);
        }
        return Math.round(count / 1_000_000.0) + "M";
    }

    private static String truncate(String text, int width) {
        return text.length() <= width ? text : text.substring(0, Math.max(0, width - 3)) + "...";
    }

    /** The width of styled text: its length without escape sequences. */
    private static int visible(String text) {
        return text.replaceAll("\u001b\\[[0-9;]*m", "").length();
    }
}
