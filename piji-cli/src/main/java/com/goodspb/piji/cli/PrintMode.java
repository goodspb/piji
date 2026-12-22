package com.goodspb.piji.cli;

import com.goodspb.piji.agent.AgentMessage;
import com.goodspb.piji.agent.LlmMessage;
import com.goodspb.piji.ai.AssistantContent;
import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.ImageContent;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.coding.AgentSession;
import com.goodspb.piji.coding.session.AgentEventJson;
import com.goodspb.piji.coding.session.MessageJson;
import java.io.PrintStream;
import java.util.List;
import java.util.concurrent.CompletionException;
import org.jspecify.annotations.Nullable;

/**
 * Sends the prompts one by one and writes the result; a port of Pi's {@code runPrintMode}.
 *
 * <p>Text mode writes the final assistant text to stdout and failures to stderr. JSON mode writes the session
 * header, then every event as one line, and exits with 0, as in Pi: failures are in the events.
 */
final class PrintMode {

    private final AgentSession session;
    private final CliArgs.Mode mode;
    private final PrintStream out;
    private final PrintStream err;

    PrintMode(AgentSession session, CliArgs.Mode mode, PrintStream out, PrintStream err) {
        this.session = session;
        this.mode = mode;
        this.out = out;
        this.err = err;
    }

    /**
     * Runs the prompts in order.
     *
     * @param prompts the prompts, at least one
     * @param images attached to the first prompt
     * @return the exit code
     */
    int run(List<String> prompts, List<ImageContent> images) {
        if (mode == CliArgs.Mode.JSON) {
            // Pi writes the session header first.
            out.println(session.sessionManager().header().toJson().toString());
        }
        var subscription = mode == CliArgs.Mode.JSON
                ? session.subscribe(event -> out.println(AgentEventJson.encode(event).toString()))
                : null;
        var compactions = mode == CliArgs.Mode.JSON
                ? session.subscribeCompaction(event -> out.println(AgentEventJson.encode(event).toString()))
                : null;
        try {
            for (int i = 0; i < prompts.size(); i++) {
                session.prompt(prompts.get(i), i == 0 ? images : List.of()).join();
            }
        } catch (CompletionException e) {
            // The run failed outright, as when the session file cannot be written.
            Throwable cause = e.getCause() == null ? e : e.getCause();
            err.println("Error: " + cause.getMessage());
            return Cli.EXIT_ERROR;
        } finally {
            if (subscription != null) {
                subscription.close();
            }
            if (compactions != null) {
                compactions.close();
            }
            out.flush();
        }
        return mode == CliArgs.Mode.TEXT ? printResult() : Cli.EXIT_OK;
    }

    private int printResult() {
        AssistantMessage last = lastAssistant(session.state().messages());
        if (last == null) {
            return Cli.EXIT_OK;
        }
        if (last.stopReason() == StopReason.ERROR || last.stopReason() == StopReason.ABORTED) {
            err.println(last.errorMessage() != null
                    ? last.errorMessage()
                    : "Request " + MessageJson.stopReason(last.stopReason()));
            return Cli.EXIT_ERROR;
        }
        for (AssistantContent block : last.content()) {
            if (block instanceof TextContent text) {
                out.println(text.text());
            }
        }
        out.flush();
        if (last.stopReason() == StopReason.LENGTH) {
            err.println("Response was truncated: the model reached its output token limit.");
            return Cli.EXIT_ERROR;
        }
        return Cli.EXIT_OK;
    }

    private static @Nullable AssistantMessage lastAssistant(List<AgentMessage> messages) {
        if (!messages.isEmpty() && messages.getLast() instanceof LlmMessage(AssistantMessage assistant)) {
            return assistant;
        }
        return null;
    }
}
