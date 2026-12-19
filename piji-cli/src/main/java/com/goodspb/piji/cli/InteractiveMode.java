package com.goodspb.piji.cli;

import com.goodspb.piji.ai.ImageContent;
import com.goodspb.piji.ai.Model;
import com.goodspb.piji.coding.AgentSession;
import java.io.PrintWriter;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletionException;
import org.jline.reader.EndOfFileException;
import org.jline.reader.LineReader;
import org.jline.reader.LineReaderBuilder;
import org.jline.reader.UserInterruptException;
import org.jline.terminal.Terminal;

/**
 * The interactive loop, the skeleton of Pi's {@code InteractiveMode.run}: send the initial prompts, then read
 * one prompt at a time and run it, showing an error and carrying on when a run fails.
 *
 * <p>Output is appended to the terminal, never redrawn, so it stays in the scrollback. While a run is active
 * the prompt is not shown; Ctrl+C aborts the run. At the prompt, Ctrl+C twice, Ctrl+D or {@code /quit} exits.
 */
final class InteractiveMode {

    private static final String PROMPT = "> ";

    private final AgentSession session;
    private final Terminal terminal;
    private final PrintWriter out;
    private final LineReader reader;

    InteractiveMode(AgentSession session, Terminal terminal) {
        this.session = session;
        this.terminal = terminal;
        this.out = terminal.writer();
        this.reader = LineReaderBuilder.builder().terminal(terminal).appName("piji").build();
    }

    /**
     * Runs until the user exits.
     *
     * @param prompts the prompts from the command line, sent before the first one is read
     * @param images attached to the first prompt
     * @return the exit code
     */
    int run(List<String> prompts, List<ImageContent> images) {
        printHeader();
        var renderer = new EventPrinter(out);
        var subscription = session.subscribe(renderer::accept);
        try {
            for (int i = 0; i < prompts.size(); i++) {
                // Shown as if typed at the prompt, so the transcript on screen reads the same.
                println(PROMPT + prompts.get(i));
                runPrompt(prompts.get(i), i == 0 ? images : List.of());
            }
            boolean interruptedOnce = false;
            while (true) {
                String line;
                try {
                    line = reader.readLine(PROMPT);
                    interruptedOnce = false;
                } catch (UserInterruptException e) {
                    if (interruptedOnce) {
                        return Cli.EXIT_OK;
                    }
                    interruptedOnce = true;
                    println("(press Ctrl+C again to exit)");
                    continue;
                } catch (EndOfFileException e) {
                    return Cli.EXIT_OK;
                }
                String text = line.strip();
                if (text.isEmpty()) {
                    continue;
                }
                if (text.equals("/quit") || text.equals("/exit")) {
                    return Cli.EXIT_OK;
                }
                runPrompt(text, List.of());
            }
        } finally {
            subscription.close();
            out.flush();
        }
    }

    private void runPrompt(String text, List<ImageContent> images) {
        // Ctrl+C aborts the run instead of ending the process while no line is being read.
        Terminal.SignalHandler previous = terminal.handle(Terminal.Signal.INT, signal -> session.abort());
        try {
            session.prompt(text, images).join();
        } catch (CompletionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            println("Error: " + cause.getMessage());
        } finally {
            terminal.handle(Terminal.Signal.INT, previous);
            out.flush();
        }
    }

    private void printHeader() {
        Model model = session.state().model();
        Path file = session.sessionManager().sessionFile();
        println("piji " + Cli.version());
        println("model " + model.provider() + "/" + model.id() + " · thinking "
                + session.state().thinking().name().toLowerCase(Locale.ROOT));
        println("session " + (file == null ? "(not saved)" : file));
        println("Ctrl+C aborts a run · Ctrl+C twice or /quit exits");
        println("");
    }

    private void println(String line) {
        out.println(line);
        out.flush();
    }
}
