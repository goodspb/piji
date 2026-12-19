package com.goodspb.piji.cli;

import com.goodspb.piji.agent.LlmMessage;
import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.Message;
import com.goodspb.piji.ai.SystemMessage;
import com.goodspb.piji.ai.ToolCall;
import com.goodspb.piji.ai.ToolResultMessage;
import com.goodspb.piji.ai.Usage;
import com.goodspb.piji.ai.UserMessage;
import com.goodspb.piji.coding.session.SessionEntry;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.jspecify.annotations.Nullable;

/**
 * The {@code /session} report, after Pi's {@code handleSessionCommand} and {@code getSessionStats}: the file
 * and id, message counts and token totals over every entry of the session, branches and all, and the cost
 * when there is one. Pi's session name, cache warming and per-model cost breakdown are left out.
 *
 * @param userMessages user messages
 * @param assistantMessages assistant messages
 * @param toolCalls tool calls in assistant messages
 * @param toolResults tool results
 * @param totalMessages every message entry
 * @param input uncached input tokens
 * @param output output tokens
 * @param cacheRead input tokens read from the cache
 * @param cacheWrite input tokens written to the cache
 * @param cost the cost in dollars
 */
record SessionStats(
        int userMessages,
        int assistantMessages,
        int toolCalls,
        int toolResults,
        int totalMessages,
        long input,
        long output,
        long cacheRead,
        long cacheWrite,
        double cost) {

    /**
     * Counts a session's entries.
     *
     * @param entries every entry of the session
     * @return the totals
     */
    static SessionStats of(List<SessionEntry> entries) {
        int user = 0;
        int assistant = 0;
        int calls = 0;
        int results = 0;
        int total = 0;
        long input = 0;
        long output = 0;
        long cacheRead = 0;
        long cacheWrite = 0;
        double cost = 0;
        for (SessionEntry entry : entries) {
            if (!(entry instanceof SessionEntry.MessageEntry message)) {
                continue;
            }
            // piji's system messages are prompt bookkeeping that Pi does not have, so they are not counted.
            // Plain instanceof checks: javac 21 emits unverifiable code for record patterns in a switch here.
            @Nullable Message llm = message.message() instanceof LlmMessage wrapped ? wrapped.message() : null;
            if (llm instanceof SystemMessage) {
                continue;
            }
            total++;
            if (llm instanceof UserMessage) {
                user++;
            } else if (llm instanceof ToolResultMessage) {
                results++;
            } else if (llm instanceof AssistantMessage reply) {
                assistant++;
                calls += (int) reply.content().stream().filter(ToolCall.class::isInstance).count();
                Usage usage = reply.usage();
                input += usage.input();
                output += usage.output();
                cacheRead += usage.cacheRead();
                cacheWrite += usage.cacheWrite();
                cost += usage.cost().total();
            }
        }
        return new SessionStats(user, assistant, calls, results, total, input, output, cacheRead, cacheWrite,
                cost);
    }

    /**
     * Renders the report.
     *
     * @param file the session file, or {@code null} in memory
     * @param id the session id
     * @param theme the styles
     * @return the lines
     */
    List<String> lines(@Nullable Path file, String id, Theme theme) {
        var lines = new ArrayList<String>();
        lines.add(theme.bold("Session Info"));
        lines.add("");
        lines.add(theme.muted("File:") + " " + (file == null ? "In-memory" : file.toString()));
        lines.add(theme.muted("ID:") + " " + id);
        lines.add("");
        lines.add(theme.bold("Messages"));
        lines.add(theme.muted("Total:") + " " + totalMessages);
        lines.add(theme.muted("User:") + " " + userMessages);
        lines.add(theme.muted("Assistant:") + " " + assistantMessages);
        lines.add(theme.muted("Tools:") + " " + toolCalls + " calls, " + toolResults + " results");
        lines.add("");
        lines.add(theme.bold("Tokens"));
        // As Pi: input is the whole prompt volume, split into cached and uncached when the cache was used.
        long prompt = input + cacheRead + cacheWrite;
        lines.add(theme.muted("Input:") + " " + number(prompt));
        if (prompt > 0 && (cacheRead > 0 || cacheWrite > 0)) {
            lines.add("  " + theme.muted("Cached:") + " " + number(cacheRead) + " "
                    + theme.muted(String.format(Locale.ROOT, "(%.1f%%)", cacheRead * 100.0 / prompt)));
            String written = cacheWrite > 0 ? " " + theme.muted("(" + number(cacheWrite) + " written to cache)") : "";
            lines.add("  " + theme.muted("Uncached:") + " " + number(input + cacheWrite) + written);
        }
        lines.add(theme.muted("Output:") + " " + number(output));
        lines.add(theme.muted("Total:") + " " + number(prompt + output));
        if (cost > 0) {
            lines.add("");
            lines.add(theme.bold("Cost"));
            lines.add(theme.muted("Total:") + " " + String.format(Locale.ROOT, "$%.3f", cost));
        }
        return lines;
    }

    private static String number(long value) {
        return String.format(Locale.ROOT, "%,d", value);
    }
}
