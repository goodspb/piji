package com.goodspb.piji.cli;

import com.goodspb.piji.agent.AgentTool;
import com.goodspb.piji.ai.Api;
import com.goodspb.piji.ai.Model;
import com.goodspb.piji.ai.ModelRegistry;
import com.goodspb.piji.ai.PijiAi;
import com.goodspb.piji.ai.ThinkingLevel;
import com.goodspb.piji.coding.AgentSession;
import com.goodspb.piji.coding.AuthStorage;
import com.goodspb.piji.coding.CodingTools;
import com.goodspb.piji.coding.ContextFiles;
import com.goodspb.piji.coding.SessionOptions;
import com.goodspb.piji.coding.Settings;
import com.goodspb.piji.coding.tools.BashTool;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;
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
     * @param home the user's home directory; {@code .piji/settings.json}, {@code .piji/auth.json} and
     *     {@code .piji/models.json} are read from here
     * @param env reads environment variables
     * @param stdin standard input
     * @param stdinIsTerminal whether standard input is a terminal
     * @param stdoutIsTerminal whether standard output is a terminal
     * @param out standard output
     * @param err standard error
     * @param ai creates the client that sends requests from the environment lookup it should use, which adds
     *     the {@code httpProxy} setting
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
            Function<UnaryOperator<@Nullable String>, PijiAi> ai,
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
        } catch (ModelSelection.SelectionException | AuthStorage.AuthException | IOException e) {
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

    private int execute(CliArgs args)
            throws CliArgs.UsageException, ModelSelection.SelectionException, AuthStorage.AuthException, IOException {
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
            throws CliArgs.UsageException, ModelSelection.SelectionException, AuthStorage.AuthException {
        Path agentDir = environment.home().resolve(".piji");
        Consumer<String> warn = warning -> environment.err().println("Warning: " + warning);
        Settings settings = Settings.load(environment.cwd(), agentDir, warn);
        AuthStorage auth = AuthStorage.load(agentDir.resolve("auth.json"));
        var registry = ModelSelection.registry(environment.builtInModels(), agentDir.resolve("models.json"));
        String apiKey = args.apiKey();
        Model model = ModelSelection.select(registry, args.provider(), args.model(), settings,
                provider -> apiKey != null || auth.apiKey(provider) != null
                        || ModelSelection.hasEnvKey(provider, environment.env()));
        ThinkingLevel thinking = args.thinking() != null ? args.thinking()
                : settings.defaultThinkingLevel() != null ? settings.defaultThinkingLevel()
                : defaultThinking(model);
        Path shell = settings.shellPath() == null ? BashTool.DEFAULT_SHELL : Path.of(settings.shellPath());
        List<AgentTool> tools = args.tools() != null
                ? tools(args.tools(), shell, "Unknown tool")
                : tools(settings.toolNames(), shell, "Unknown tool in the defaultTools setting");
        // Pi's order: --api-key, then auth.json; piji-ai falls back to the environment variable.
        return SessionOptions.builder(model)
                .cwd(environment.cwd())
                .ai(environment.ai().apply(withProxy(environment.env(), settings.httpProxy())))
                .thinking(thinking)
                .tools(tools)
                .apiKeys(provider -> apiKey != null && provider.equals(model.provider()) ? apiKey
                        : auth.apiKey(provider))
                .customPrompt(args.systemPrompt())
                .appendSystemPrompt(args.appendSystemPrompt() == null ? "" : args.appendSystemPrompt())
                .contextFiles(args.noContextFiles() ? List.of() : ContextFiles.load(environment.cwd(), agentDir, warn))
                .build();
    }

    /** Pi's {@code applyHttpProxySettings}: the setting fills {@code HTTP_PROXY} and {@code HTTPS_PROXY} when unset. */
    static UnaryOperator<@Nullable String> withProxy(UnaryOperator<@Nullable String> env, @Nullable String proxy) {
        if (proxy == null) {
            return env;
        }
        return name -> {
            String value = env.apply(name);
            return value == null && (name.equals("HTTP_PROXY") || name.equals("HTTPS_PROXY")) ? proxy : value;
        };
    }

    private static List<AgentTool> tools(List<String> names, Path shell, String unknown)
            throws CliArgs.UsageException {
        List<AgentTool> available = List.copyOf(CodingTools.defaults(shell));
        var selected = new ArrayList<AgentTool>();
        for (String name : names) {
            var tool = available.stream().filter(t -> t.name().equals(name)).findFirst();
            if (tool.isEmpty()) {
                throw new CliArgs.UsageException(unknown + ": " + name + " (available: "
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
