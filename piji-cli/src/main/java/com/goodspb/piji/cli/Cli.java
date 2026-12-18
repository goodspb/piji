package com.goodspb.piji.cli;

import com.goodspb.piji.agent.AgentTool;
import com.goodspb.piji.ai.Api;
import com.goodspb.piji.ai.Model;
import com.goodspb.piji.ai.ModelRegistry;
import com.goodspb.piji.ai.PijiAi;
import com.goodspb.piji.ai.ThinkingLevel;
import com.goodspb.piji.coding.AgentSession;
import com.goodspb.piji.coding.CodingTools;
import com.goodspb.piji.coding.SessionOptions;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.UnaryOperator;
import org.jspecify.annotations.Nullable;

/**
 * Runs one invocation of {@code piji}: parses the arguments, picks the model and runs print or JSON mode.
 * Everything it touches outside the process comes in through {@link Environment}, so tests can drive it.
 */
final class Cli {

    /** Exit code of a successful run. */
    static final int EXIT_OK = 0;
    /** Exit code of a failed run or invalid arguments. */
    static final int EXIT_ERROR = 1;
    /** Exit code of a run stopped by Ctrl+C. */
    static final int EXIT_INTERRUPTED = 130;

    /**
     * What the command reads and writes.
     *
     * @param cwd the working directory
     * @param home the user's home directory; {@code .piji/models.json} is read from here
     * @param env reads environment variables
     * @param stdin standard input
     * @param stdinIsTerminal whether standard input is a terminal
     * @param stdoutIsTerminal whether standard output is a terminal
     * @param out standard output
     * @param err standard error
     * @param ai the client that sends requests
     * @param builtInModels the models known without a {@code models.json}
     */
    record Environment(
            Path cwd,
            Path home,
            UnaryOperator<@Nullable String> env,
            InputStream stdin,
            boolean stdinIsTerminal,
            boolean stdoutIsTerminal,
            PrintStream out,
            PrintStream err,
            PijiAi ai,
            ModelRegistry builtInModels) {}

    private final Environment environment;
    private volatile @Nullable AgentSession session;

    Cli(Environment environment) {
        this.environment = environment;
    }

    /**
     * Runs the command.
     *
     * @param args the command line
     * @return the exit code
     */
    int run(String... args) {
        PrintStream err = environment.err();
        try {
            return execute(CliArgs.parse(args));
        } catch (CliArgs.UsageException e) {
            err.println("Error: " + e.getMessage());
            err.println("Run 'piji --help' for usage.");
            return EXIT_ERROR;
        } catch (ModelSelection.SelectionException | IOException e) {
            err.println("Error: " + e.getMessage());
            return EXIT_ERROR;
        }
    }

    /** Aborts the current run, if any; for Ctrl+C. */
    void interrupt() {
        AgentSession current = session;
        if (current != null) {
            current.abort();
            current.waitForIdle();
        }
    }

    private int execute(CliArgs args) throws CliArgs.UsageException, ModelSelection.SelectionException, IOException {
        if (args.help()) {
            environment.out().print(CliArgs.usage());
            return EXIT_OK;
        }
        if (args.version()) {
            environment.out().println("piji " + version());
            return EXIT_OK;
        }
        boolean print = args.print() || args.mode() == CliArgs.Mode.JSON || !environment.stdinIsTerminal()
                || !environment.stdoutIsTerminal();
        if (!print) {
            throw new CliArgs.UsageException("Interactive mode is not available yet; use -p or --mode json");
        }
        List<String> prompts = prompts(args.messages(), readStdin());
        if (prompts.isEmpty()) {
            throw new CliArgs.UsageException("No message given");
        }
        var current = AgentSession.create(sessionOptions(args));
        session = current;
        return new PrintMode(current, args.mode(), environment.out(), environment.err()).run(prompts);
    }

    /**
     * Medium for reasoning models, off otherwise. OpenAI rejects any reasoning effort other than none together
     * with function tools on {@code /v1/chat/completions}, so its models default to off until piji has a
     * Responses API provider.
     */
    static ThinkingLevel defaultThinking(Model model) {
        boolean openAiCompletions = model.provider().equals("openai") && model.api() == Api.OPENAI_COMPLETIONS;
        return model.reasoning() && !openAiCompletions ? ThinkingLevel.MEDIUM : ThinkingLevel.OFF;
    }

    private SessionOptions sessionOptions(CliArgs args)
            throws CliArgs.UsageException, ModelSelection.SelectionException {
        var registry = ModelSelection.registry(environment.builtInModels(),
                environment.home().resolve(".piji").resolve("models.json"));
        Model model = ModelSelection.select(registry, args.provider(), args.model(), args.apiKey(), environment.env());
        ThinkingLevel thinking = args.thinking() != null ? args.thinking() : defaultThinking(model);
        String apiKey = args.apiKey();
        var builder = SessionOptions.builder(model)
                .cwd(environment.cwd())
                .ai(environment.ai())
                .thinking(thinking)
                .tools(tools(args.tools()))
                .customPrompt(args.systemPrompt())
                .appendSystemPrompt(args.appendSystemPrompt() == null ? "" : args.appendSystemPrompt());
        if (apiKey != null) {
            builder.apiKeys(provider -> provider.equals(model.provider()) ? apiKey : null);
        }
        return builder.build();
    }

    private static List<AgentTool> tools(@Nullable List<String> names) throws CliArgs.UsageException {
        List<AgentTool> available = List.copyOf(CodingTools.defaults());
        if (names == null) {
            return available;
        }
        var selected = new ArrayList<AgentTool>();
        for (String name : names) {
            var tool = available.stream().filter(t -> t.name().equals(name)).findFirst();
            if (tool.isEmpty()) {
                throw new CliArgs.UsageException("Unknown tool: " + name + " (available: "
                        + String.join(", ", available.stream().map(AgentTool::name).toList()) + ")");
            }
            if (!selected.contains(tool.get())) {
                selected.add(tool.get());
            }
        }
        return selected;
    }

    /** Pi's rule: piped stdin and the first message form the first prompt; the rest follow one by one. */
    static List<String> prompts(List<String> messages, @Nullable String stdin) {
        var prompts = new ArrayList<String>();
        if (stdin != null && !messages.isEmpty()) {
            prompts.add(stdin + "\n\n" + messages.getFirst());
            prompts.addAll(messages.subList(1, messages.size()));
        } else if (stdin != null) {
            prompts.add(stdin);
        } else {
            prompts.addAll(messages);
        }
        return prompts;
    }

    private @Nullable String readStdin() throws IOException {
        if (environment.stdinIsTerminal()) {
            return null;
        }
        String text = new String(environment.stdin().readAllBytes(), StandardCharsets.UTF_8).strip();
        return text.isEmpty() ? null : text;
    }

    private static String version() {
        return Cli.class.getModule().getDescriptor() == null
                ? "unknown"
                : Cli.class.getModule().getDescriptor().rawVersion().orElse("unknown");
    }
}
