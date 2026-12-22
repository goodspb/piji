package com.goodspb.piji.cli;

import com.goodspb.piji.ai.ThinkingLevel;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.jspecify.annotations.Nullable;
import picocli.CommandLine;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Model.OptionSpec;
import picocli.CommandLine.Model.PositionalParamSpec;
import picocli.CommandLine.ParseResult;

/**
 * The parsed command line.
 *
 * @param provider the provider of the model, or {@code null}
 * @param model a model id or {@code provider/id}, or {@code null} for the default
 * @param thinking the thinking level, or {@code null} for the default
 * @param print whether to run once and print the final answer
 * @param mode how print mode writes its output
 * @param tools names of the tools to enable, or {@code null} for the defaults
 * @param systemPrompt replaces the default system prompt, or {@code null}
 * @param appendSystemPrompt text appended to the system prompt, or {@code null}
 * @param apiKey the API key for the model's provider, or {@code null}
 * @param noContextFiles whether to skip loading {@code AGENTS.md} and {@code CLAUDE.md} files
 * @param skills skill files or directories given with {@code --skill}, loaded even with {@code --no-skills}
 * @param noSkills whether to skip the default skill directories
 * @param prompts prompt files or directories given with {@code --prompt}, loaded even with {@code --no-prompts}
 * @param noPrompts whether to skip the default prompt directories
 * @param extensions extension jars or directories given with {@code -e}, loaded even with {@code --no-extensions}
 * @param noExtensions whether to skip the default extension directories and the {@code extensions} setting
 * @param continueSession whether to continue the most recent session of the working directory
 * @param resume whether to pick a session to resume when interactive mode starts
 * @param session a session file path, or a session id or id prefix, to open; or {@code null}
 * @param noSession whether to keep the session in memory only
 * @param listModels the search for {@code --list-models}: empty to list all, {@code null} if not given
 * @param help whether to print the usage and exit
 * @param version whether to print the version and exit
 * @param fileArgs the {@code @file} arguments, without the {@code @}
 * @param messages the messages to send, in order
 */
record CliArgs(
        @Nullable String provider,
        @Nullable String model,
        @Nullable ThinkingLevel thinking,
        boolean print,
        Mode mode,
        @Nullable List<String> tools,
        @Nullable String systemPrompt,
        @Nullable String appendSystemPrompt,
        @Nullable String apiKey,
        boolean noContextFiles,
        List<String> skills,
        boolean noSkills,
        List<String> prompts,
        boolean noPrompts,
        List<String> extensions,
        boolean noExtensions,
        boolean continueSession,
        boolean resume,
        @Nullable String session,
        boolean noSession,
        @Nullable String listModels,
        boolean help,
        boolean version,
        List<String> fileArgs,
        List<String> messages) {

    /** How print mode writes its output. */
    enum Mode {
        /** Only the final assistant text. */
        TEXT,
        /** Every event as one JSON line. */
        JSON,
        /** Commands on stdin, responses and events on stdout, as JSON lines. */
        RPC
    }

    CliArgs {
        tools = tools == null ? null : List.copyOf(tools);
        skills = List.copyOf(skills);
        prompts = List.copyOf(prompts);
        extensions = List.copyOf(extensions);
        fileArgs = List.copyOf(fileArgs);
        messages = List.copyOf(messages);
    }

    /** Thrown when the command line is invalid. */
    static final class UsageException extends Exception {
        private static final long serialVersionUID = 1L;

        UsageException(String message) {
            super(message);
        }
    }

    /**
     * Builds the command description, without reflection.
     *
     * @return the command spec
     */
    static CommandSpec spec() {
        var spec = CommandSpec.create().name("piji");
        spec.usageMessage()
                .description("A coding agent in your terminal.")
                .customSynopsis("piji [options] [@file ...] [message ...]");
        spec.addOption(option("--provider", "<name>", "Provider of the model"));
        spec.addOption(option("--model", "<id>", "Model id or provider/id"));
        spec.addOption(option("--thinking", "<level>", "Thinking level: off, minimal, low, medium, high, xhigh"));
        spec.addOption(flag("Run once: print the final answer and exit", "-p", "--print"));
        spec.addOption(option("--mode", "<mode>", "Output mode: text (default), json (one event per line) or rpc (commands on stdin)"));
        spec.addOption(option("--tools", "<list>", "Comma-separated tools to enable, such as read,bash"));
        spec.addOption(option("--system-prompt", "<text>", "Replace the default system prompt"));
        spec.addOption(option("--append-system-prompt", "<text>", "Append text to the system prompt"));
        spec.addOption(option("--api-key", "<key>", "API key for the model's provider"));
        spec.addOption(flag("Disable AGENTS.md and CLAUDE.md discovery and loading", "-nc", "--no-context-files"));
        spec.addOption(repeatable("--skill", "<path>", "Load a skill file or directory (can be used multiple times)"));
        spec.addOption(flag("Disable skills discovery and loading", "-ns", "--no-skills"));
        spec.addOption(repeatable("--prompt", "<path>",
                "Load a prompt file or directory (can be used multiple times)"));
        spec.addOption(flag("Disable prompts discovery and loading", "-np", "--no-prompts"));
        spec.addOption(repeatable(new String[] {"-e", "--extension"}, "<path>",
                "Load an extension jar or directory (can be used multiple times)"));
        spec.addOption(flag("Disable extension discovery (explicit -e paths still work)", "-ne",
                "--no-extensions"));
        spec.addOption(flag("Continue the most recent session for the current directory", "-c", "--continue"));
        spec.addOption(flag("Pick a session to resume", "-r", "--resume"));
        spec.addOption(option("--session", "<path|id>", "Use a specific session file, or a session id or prefix"));
        spec.addOption(flag("Don't save the session (ephemeral)", "--no-session"));
        spec.addOption(OptionSpec.builder("--list-models").paramLabel("[search]").arity("0..1").fallbackValue("")
                .type(String.class).description("List available models, with an optional fuzzy search").build());
        spec.addOption(flag("Print the version and exit", "-v", "--version"));
        spec.addOption(flag("Print this help and exit", "-h", "--help"));
        spec.addPositional(PositionalParamSpec.builder()
                .paramLabel("message")
                .arity("0..*")
                .type(List.class)
                .auxiliaryTypes(String.class)
                .description("Messages to send; each is a separate prompt. @file adds a file to the first one")
                .build());
        return spec;
    }

    /**
     * Parses the command line.
     *
     * @param args the arguments
     * @return the parsed arguments
     * @throws UsageException if an option is unknown or a value is invalid
     */
    static CliArgs parse(String... args) throws UsageException {
        ParseResult result;
        try {
            // picocli would read `@file` arguments as its own argument files; piji gives them to the model.
            result = new CommandLine(spec()).setExpandAtFiles(false).parseArgs(args);
        } catch (CommandLine.ParameterException e) {
            throw new UsageException(e.getMessage());
        }
        String tools = result.matchedOptionValue("--tools", null);
        List<String> positionals = result.matchedPositionalValue(0, List.of());
        var fileArgs = new ArrayList<String>();
        var messages = new ArrayList<String>();
        for (String positional : positionals) {
            if (positional.startsWith("@")) {
                fileArgs.add(positional.substring(1));
            } else {
                messages.add(positional);
            }
        }
        return new CliArgs(
                result.matchedOptionValue("--provider", null),
                result.matchedOptionValue("--model", null),
                thinking(result.matchedOptionValue("--thinking", null)),
                result.hasMatchedOption("--print"),
                mode(result.matchedOptionValue("--mode", null)),
                tools == null ? null : splitList(tools),
                result.matchedOptionValue("--system-prompt", null),
                result.matchedOptionValue("--append-system-prompt", null),
                result.matchedOptionValue("--api-key", null),
                result.hasMatchedOption("--no-context-files"),
                result.matchedOptionValue("--skill", List.<String>of()),
                result.hasMatchedOption("--no-skills"),
                result.matchedOptionValue("--prompt", List.<String>of()),
                result.hasMatchedOption("--no-prompts"),
                result.matchedOptionValue("--extension", List.<String>of()),
                result.hasMatchedOption("--no-extensions"),
                result.hasMatchedOption("--continue"),
                result.hasMatchedOption("--resume"),
                result.matchedOptionValue("--session", null),
                result.hasMatchedOption("--no-session"),
                result.hasMatchedOption("--list-models") ? result.matchedOptionValue("--list-models", "") : null,
                result.hasMatchedOption("--help"),
                result.hasMatchedOption("--version"),
                fileArgs,
                messages);
    }

    /**
     * Returns the usage text.
     *
     * @return the help shown by {@code --help}
     */
    static String usage() {
        return new CommandLine(spec()).getUsageMessage(CommandLine.Help.Ansi.OFF);
    }

    private static OptionSpec option(String name, String label, String description) {
        return OptionSpec.builder(name).paramLabel(label).type(String.class).description(description).build();
    }

    private static OptionSpec repeatable(String name, String label, String description) {
        return repeatable(new String[] {name}, label, description);
    }

    private static OptionSpec repeatable(String[] names, String label, String description) {
        return OptionSpec.builder(names).paramLabel(label).arity("1").type(List.class).auxiliaryTypes(String.class)
                .description(description).build();
    }

    private static OptionSpec flag(String description, String... names) {
        return OptionSpec.builder(names).arity("0").type(boolean.class).description(description).build();
    }

    private static @Nullable ThinkingLevel thinking(@Nullable String value) throws UsageException {
        if (value == null) {
            return null;
        }
        try {
            return ThinkingLevel.valueOf(value.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new UsageException("Invalid thinking level: " + value
                    + " (expected off, minimal, low, medium, high or xhigh)");
        }
    }

    private static Mode mode(@Nullable String value) throws UsageException {
        if (value == null || value.equals("text")) {
            return Mode.TEXT;
        }
        if (value.equals("json")) {
            return Mode.JSON;
        }
        if (value.equals("rpc")) {
            return Mode.RPC;
        }
        throw new UsageException("Invalid mode: " + value + " (expected text, json or rpc)");
    }

    private static List<String> splitList(String value) {
        return List.of(value.split(",")).stream().map(String::strip).filter(s -> !s.isEmpty()).toList();
    }
}
