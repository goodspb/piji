package com.goodspb.piji.cli;

import com.goodspb.piji.ai.ModelRegistry;
import com.goodspb.piji.ai.PijiAi;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.lang.ProcessBuilder.Redirect;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jline.terminal.Terminal;
import org.jline.terminal.TerminalBuilder;

/** The {@code piji} entry point. */
public final class Main {

    private Main() {}

    /**
     * Runs {@code piji} and exits with its code: 0 on success, 1 on failure, 130 when stopped by Ctrl+C.
     *
     * @param args the command line
     */
    public static void main(String[] args) {
        var out = new PrintStream(new FileOutputStream(FileDescriptor.out), true, StandardCharsets.UTF_8);
        var err = new PrintStream(new FileOutputStream(FileDescriptor.err), true, StandardCharsets.UTF_8);
        boolean bothTerminals = System.console() != null;
        var cli = new Cli(new Cli.Environment(
                Path.of("").toAbsolutePath(),
                Path.of(System.getProperty("user.home")),
                System::getenv,
                System.in,
                bothTerminals || stdinIsTerminal(),
                bothTerminals,
                out,
                err,
                env -> PijiAi.builder().environment(env).builtIns(PijiAi.httpClient(env)).build(),
                ModelRegistry.builtIn(),
                Main::terminal,
                Clipboard::runProcess,
                System.getProperty("os.name", "")));

        var finished = new AtomicBoolean();
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            if (!finished.get()) {
                // Ctrl+C or a termination signal: stop the run, which also kills running commands.
                cli.interrupt();
                out.flush();
                err.flush();
                Runtime.getRuntime().halt(Cli.EXIT_INTERRUPTED);
            }
        }, "piji-interrupt"));

        int code = cli.run(args);
        finished.set(true);
        System.exit(code);
    }

    /**
     * The system terminal. By default JLine turns Ctrl+C into an interrupt and also passes the key on, so one press
     * could count as two and exit; the editor binds the key itself, so the key alone is enough.
     */
    private static Terminal terminal() throws IOException {
        System.setProperty(TerminalBuilder.PROP_SOFTWARE_SIGNALS, "false");
        return TerminalBuilder.builder().system(true).build();
    }

    /**
     * Java 21 only tells whether stdin and stdout are both terminals; when they are not, ask the shell
     * about stdin alone, so a terminal stdin is never read while stdout is redirected.
     */
    private static boolean stdinIsTerminal() {
        try {
            var process = new ProcessBuilder("test", "-t", "0").redirectInput(Redirect.INHERIT).start();
            return process.waitFor() == 0;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
