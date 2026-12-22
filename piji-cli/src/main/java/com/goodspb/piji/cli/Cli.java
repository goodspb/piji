package com.goodspb.piji.cli;

import com.goodspb.piji.agent.AgentTool;
import com.goodspb.piji.ai.Model;
import com.goodspb.piji.ai.ModelRegistry;
import com.goodspb.piji.ai.PijiAi;
import com.goodspb.piji.ai.ThinkingLevel;
import com.goodspb.piji.coding.AgentSession;
import com.goodspb.piji.coding.AuthStorage;
import com.goodspb.piji.coding.CodingTools;
import com.goodspb.piji.coding.ContextFiles;
import com.goodspb.piji.coding.FileArguments;
import com.goodspb.piji.coding.SessionOptions;
import com.goodspb.piji.coding.Settings;
import com.goodspb.piji.coding.extension.PijiExtension;
import com.goodspb.piji.coding.resources.Prompt;
import com.goodspb.piji.coding.resources.Prompts;
import com.goodspb.piji.coding.resources.Skill;
import com.goodspb.piji.coding.resources.Skills;
import com.goodspb.piji.coding.session.SessionContext;
import com.goodspb.piji.coding.session.SessionContext.ModelRef;
import com.goodspb.piji.coding.session.SessionEntry;
import com.goodspb.piji.coding.session.SessionException;
import com.goodspb.piji.coding.session.SessionManager;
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
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import org.jline.terminal.Terminal;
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
     * @param terminals opens the terminal for interactive mode
     * @param clipboard runs the clipboard commands of {@code /copy}
     * @param os the operating system name, as the {@code os.name} property gives it; picks the clipboard commands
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
            ModelRegistry builtInModels,
            TerminalFactory terminals,
            Clipboard.Runner clipboard,
            String os) {}

    /** Opens the terminal for interactive mode. */
    @FunctionalInterface
    interface TerminalFactory {
        /**
         * Opens the terminal.
         *
         * @return the terminal; the caller closes it
         * @throws IOException if it cannot be opened
         */
        Terminal open() throws IOException;
    }

    private final Environment environment;
    private final ExtensionOutput extensionOutput;
    private volatile @Nullable AgentSession session;

    Cli(Environment environment) {
        this.environment = environment;
        this.extensionOutput = new ExtensionOutput(environment.err());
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
        } catch (ModelSelection.SelectionException | AuthStorage.AuthException | IOException | SessionException e) {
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
        Config config = config(args);
        if (args.listModels() != null) {
            ModelList.print(ModelSelection.available(config.registry(), config.hasAuth()), args.listModels(),
                    environment.out());
            return EXIT_OK;
        }
        if (args.mode() == CliArgs.Mode.RPC) {
            return rpc(args, config);
        }
        boolean print = args.print() || args.mode() == CliArgs.Mode.JSON || !environment.stdinIsTerminal()
                || !environment.stdoutIsTerminal();
        FileArguments.Processed files = FileArguments.process(args.fileArgs(), environment.cwd());
        List<String> prompts = prompts(args.messages(), files.text(), print ? readStdin() : null);
        if (print && prompts.isEmpty()) {
            throw new CliArgs.UsageException("No message given");
        }
        if (print && args.resume()) {
            throw new CliArgs.UsageException("--resume needs an interactive terminal; use --session <id> instead");
        }
        Path sessionDir = SessionManager.defaultSessionDir(config.agentDir(), environment.cwd());
        SessionManager sessions = SessionSelection.open(args, environment.cwd(), sessionDir);
        InteractiveMode.SessionFactory factory = factory(args, config);
        var current = factory.create(sessions);
        if (print) {
            return new PrintMode(current, args.mode(), environment.out(), environment.err())
                    .run(prompts, files.images());
        }
        try (Terminal terminal = environment.terminals().open()) {
            var options = new InteractiveMode.Options(Theme.of(terminal, environment.env()), environment.home(),
                    ModelSelection.available(config.registry(), config.hasAuth()),
                    config.settings().defaultThinkingLevel(), sessionDir,
                    new Clipboard(environment.os(), environment.env(), environment.clipboard(),
                            sequence -> {
                                terminal.writer().print(sequence);
                                terminal.flush();
                            }),
                    extensionOutput);
            var interactive = new InteractiveMode(current, factory, terminal, options);
            return interactive.run(prompts, files.images(), args.resume());
        }
    }

    /** Pi's RPC mode: prompts come as commands on stdin, so message and {@code @file} arguments are refused. */
    private int rpc(CliArgs args, Config config)
            throws CliArgs.UsageException, ModelSelection.SelectionException, IOException {
        if (!args.messages().isEmpty() || !args.fileArgs().isEmpty()) {
            throw new CliArgs.UsageException("--mode rpc takes prompts as commands on stdin, not as arguments");
        }
        if (args.resume()) {
            throw new CliArgs.UsageException("--resume needs an interactive terminal; use --session <id> instead");
        }
        Path sessionDir = SessionManager.defaultSessionDir(config.agentDir(), environment.cwd());
        SessionManager sessions = SessionSelection.open(args, environment.cwd(), sessionDir);
        InteractiveMode.SessionFactory factory = factory(args, config);
        return new RpcMode(factory.create(sessions), factory,
                ModelSelection.available(config.registry(), config.hasAuth()), sessionDir, environment.stdin(),
                environment.out(), environment.err(), extensionOutput).run();
    }

    /**
     * Creates sessions with the options of the command line and remembers the latest, for Ctrl+C. The extensions
     * are loaded once, here; each session registers them again.
     */
    private InteractiveMode.SessionFactory factory(CliArgs args, Config config) {
        List<PijiExtension> extensions = extensions(args, config);
        return manager -> {
            var created = AgentSession.create(sessionOptions(args, config, manager, extensions));
            session = created;
            return created;
        };
    }

    /** The extensions of the jars found as Pi finds extension files; a native image skips them with a warning. */
    private List<PijiExtension> extensions(CliArgs args, Config config) {
        List<Path> jars = ExtensionJars.find(environment.cwd(), config.agentDir(), config.settings().extensionPaths(),
                args.extensions(), !args.noExtensions(), config.warn());
        if (jars.isEmpty()) {
            return List.of();
        }
        if (ExtensionJars.inNativeImage()) {
            config.warn().accept(jars.size() + " extension jar(s) skipped: extensions need the JVM distribution, "
                    + "piji-" + version() + "-jvm.zip");
            return List.of();
        }
        return ExtensionJars.load(jars, config.warn());
    }

    /** What every command reads from {@code ~/.piji} and the project before it runs. */
    private record Config(
            Path agentDir, Consumer<String> warn, Settings settings, AuthStorage auth, ModelRegistry registry,
            @Nullable String apiKey, Predicate<String> hasAuth) {}

    private Config config(CliArgs args) throws ModelSelection.SelectionException, AuthStorage.AuthException {
        Path agentDir = environment.home().resolve(".piji");
        Consumer<String> warn = warning -> environment.err().println("Warning: " + warning);
        Settings settings = Settings.load(environment.cwd(), agentDir, warn);
        AuthStorage auth = AuthStorage.load(agentDir.resolve("auth.json"));
        var registry = ModelSelection.registry(environment.builtInModels(), agentDir.resolve("models.json"));
        String apiKey = args.apiKey();
        Predicate<String> hasAuth = provider -> apiKey != null || auth.apiKey(provider) != null
                || ModelSelection.hasEnvKey(provider, environment.env());
        return new Config(agentDir, warn, settings, auth, registry, apiKey, hasAuth);
    }

    /** Medium for reasoning models, off otherwise. */
    static ThinkingLevel defaultThinking(Model model) {
        return model.reasoning() ? ThinkingLevel.MEDIUM : ThinkingLevel.OFF;
    }

    private SessionOptions sessionOptions(CliArgs args, Config config, SessionManager sessions,
            List<PijiExtension> extensions) throws CliArgs.UsageException, ModelSelection.SelectionException {
        Settings settings = config.settings();
        SessionContext restored = sessions.buildContext();
        boolean continuing = !restored.messages().isEmpty();
        Model model = model(args, config, restored, continuing);
        ThinkingLevel thinking = thinking(args, settings, sessions, restored, continuing, model);
        Path shell = settings.shellPath() == null ? BashTool.DEFAULT_SHELL : Path.of(settings.shellPath());
        List<AgentTool> tools = args.tools() != null
                ? tools(args.tools(), shell, "Unknown tool")
                : tools(settings.toolNames(), shell, "Unknown tool in the defaultTools setting");
        String apiKey = config.apiKey();
        AuthStorage auth = config.auth();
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
                .contextFiles(args.noContextFiles() ? List.of()
                        : ContextFiles.load(environment.cwd(), config.agentDir(), config.warn()))
                .skills(skills(args, config))
                .prompts(prompts(args, config))
                .sessionManager(sessions)
                .compaction(settings.compaction())
                .extensions(extensions)
                .extensionErrors(extensionOutput::error)
                .notifications(extensionOutput::notify)
                .build();
    }

    /** Pi's resource loader: {@code --skill} paths first, then the default directories unless {@code --no-skills}. */
    private List<Skill> skills(CliArgs args, Config config) {
        if (args.noSkills() && args.skills().isEmpty()) {
            return List.of();
        }
        Skills.LoadResult result = Skills.load(environment.cwd(), config.agentDir(), args.skills(), !args.noSkills());
        result.diagnostics().forEach(diagnostic -> config.warn().accept(diagnostic.format("Skill")));
        return result.skills();
    }

    /** Like {@link #skills}: {@code --prompt} paths first, then the default directories unless {@code --no-prompts}. */
    private List<Prompt> prompts(CliArgs args, Config config) {
        if (args.noPrompts() && args.prompts().isEmpty()) {
            return List.of();
        }
        Prompts.LoadResult result = Prompts.load(environment.cwd(), config.agentDir(), args.prompts(),
                !args.noPrompts());
        result.diagnostics().forEach(diagnostic -> config.warn().accept(diagnostic.format("Prompt")));
        return result.prompts();
    }

    /**
     * Pi's {@code createAgentSession}: a continued session keeps its model if no model was named and the model
     * still has credentials; otherwise the usual selection, with a warning when the recorded model is lost.
     */
    private Model model(CliArgs args, Config config, SessionContext restored, boolean continuing)
            throws ModelSelection.SelectionException {
        ModelRef recorded = restored.model();
        if (args.model() == null && args.provider() == null && continuing && recorded != null) {
            var found = ModelSelection.restore(config.registry(), recorded.provider(), recorded.modelId(),
                    config.hasAuth());
            if (found.isPresent()) {
                return found.get();
            }
            Model fallback = ModelSelection.select(config.registry(), null, null, config.settings(),
                    config.hasAuth());
            config.warn().accept("Could not restore model " + recorded.provider() + "/" + recorded.modelId()
                    + ". Using " + fallback.provider() + "/" + fallback.id());
            return fallback;
        }
        return ModelSelection.select(config.registry(), args.provider(), args.model(), config.settings(),
                config.hasAuth());
    }

    /**
     * Pi's order: {@code --thinking}; for a continued session its recorded level, or the settings default if it
     * never recorded one; else the settings default; else {@link #defaultThinking(Model)}.
     */
    private static ThinkingLevel thinking(CliArgs args, Settings settings, SessionManager sessions,
            SessionContext restored, boolean continuing, Model model) {
        if (args.thinking() != null) {
            return args.thinking();
        }
        boolean recorded = sessions.branchPath().stream()
                .anyMatch(SessionEntry.ThinkingLevelChangeEntry.class::isInstance);
        if (continuing && recorded) {
            return restored.thinkingLevel();
        }
        return settings.defaultThinkingLevel() != null ? settings.defaultThinkingLevel() : defaultThinking(model);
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

    /**
     * Pi's {@code buildInitialMessage}: the {@code @file} text goes right before the first message, and piped
     * stdin goes before both; the remaining messages follow one by one.
     */
    static List<String> prompts(List<String> messages, String fileText, @Nullable String stdin) {
        var rest = new ArrayList<>(messages);
        String first = rest.isEmpty() ? null : rest.removeFirst();
        if (!fileText.isEmpty()) {
            first = first == null ? fileText : fileText + first;
        }
        if (stdin != null) {
            first = first == null ? stdin : stdin + "\n\n" + first;
        }
        var prompts = new ArrayList<String>();
        if (first != null) {
            prompts.add(first);
        }
        prompts.addAll(rest);
        return prompts;
    }

    private @Nullable String readStdin() throws IOException {
        if (environment.stdinIsTerminal()) {
            return null;
        }
        String text = new String(environment.stdin().readAllBytes(), StandardCharsets.UTF_8).strip();
        return text.isEmpty() ? null : text;
    }

    /**
     * The version, from the {@code version.txt} resource that the build fills in. A module version would not
     * survive native-image, which runs on the class path.
     */
    static String version() {
        try (var in = Cli.class.getResourceAsStream("version.txt")) {
            String version = in == null ? "" : new String(in.readAllBytes(), StandardCharsets.UTF_8).strip();
            return version.isEmpty() ? "unknown" : version;
        } catch (IOException e) {
            return "unknown";
        }
    }
}
