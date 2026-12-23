package com.goodspb.piji.cli;

import com.goodspb.piji.coding.extension.ExtensionCommand;
import com.goodspb.piji.coding.resources.Prompt;
import com.goodspb.piji.coding.resources.Skill;
import com.goodspb.piji.coding.resources.SkillInvocation;
import java.util.ArrayList;
import java.util.List;

/**
 * The commands and keys of interactive mode, for {@code /help} and Tab completion. Pi has no {@code /help}:
 * its editor lists the commands while typing {@code /} and {@code /hotkeys} lists the keys; piji prints both.
 * The descriptions are Pi's.
 */
final class Help {

    /**
     * A command.
     *
     * @param name the command, with its slash
     * @param argument what it takes, empty for nothing
     * @param description what it does
     */
    record Command(String name, String argument, String description) {}

    /** The commands, in Pi's order where Pi has them. */
    static final List<Command> COMMANDS = List.of(
            new Command("/model", "[provider/model]", "Select model; lists the models without an argument"),
            new Command("/tree", "[id]", "Navigate session tree (switch branches)"),
            new Command("/thinking", "[level]", "Set thinking level"),
            new Command("/copy", "", "Copy last agent message to clipboard"),
            new Command("/session", "", "Show session info and stats"),
            new Command("/fork", "[number]", "Create a new fork from a previous user message"),
            new Command("/new", "", "Start a new session"),
            new Command("/compact", "[instructions]", "Manually compact the session context"),
            new Command("/resume", "[number|id]", "Resume another session"),
            new Command("/help", "", "Show commands and keyboard shortcuts"),
            new Command("/quit", "", "Quit piji"));

    /** The keys and what they do, Pi's defaults. */
    private static final List<String[]> KEYS = List.of(
            new String[] {"Enter", "Send, or steer the run in progress"},
            new String[] {"Alt+Enter", "Queue a follow-up message"},
            new String[] {"Alt+Up", "Restore queued messages to the editor"},
            new String[] {"Esc", "Abort the run and restore queued messages, or cancel a shell command"},
            new String[] {"Ctrl+C", "Clear the editor; twice to exit"},
            new String[] {"Ctrl+D", "Exit when the editor is empty"},
            new String[] {"Shift+Tab", "Cycle thinking level"},
            new String[] {"Ctrl+P", "Cycle models"},
            new String[] {"Ctrl+L", "Select model"},
            new String[] {"Ctrl+O", "Toggle tool output"},
            new String[] {"Ctrl+T", "Toggle thinking"},
            new String[] {"Tab", "Complete commands, prompts, skills and model names"});

    /** Shell commands typed with a bang, as Pi's {@code !} and {@code !!}. */
    private static final List<String[]> SHELL = List.of(
            new String[] {"!command", "Run a shell command; the model sees its output"},
            new String[] {"!!command", "Run a shell command without adding it to the context"});

    private Help() {}

    /**
     * Returns the command names, for Tab completion; {@code /exit} is completed too.
     *
     * @return the names
     */
    static List<String> names() {
        var names = new ArrayList<String>();
        COMMANDS.forEach(command -> names.add(command.name()));
        names.add("/exit");
        return names;
    }

    /**
     * Returns the skill commands, for Tab completion, as Pi's {@code skill:name} autocomplete entries.
     *
     * @param skills the session's skills
     * @return {@code /skill:name} for each skill
     */
    static List<String> skillNames(List<Skill> skills) {
        return skills.stream().map(skill -> SkillInvocation.COMMAND_PREFIX + skill.name()).toList();
    }

    /**
     * Returns the prompt commands, for Tab completion; those that a built-in or extension command shadows are
     * left out.
     *
     * @param prompts the session's prompts
     * @param commands the session's extension commands
     * @return {@code /name} for each prompt
     */
    static List<String> promptNames(List<Prompt> prompts, List<ExtensionCommand> commands) {
        return visible(prompts, commands).stream().map(prompt -> "/" + prompt.name()).toList();
    }

    /**
     * Returns the extension commands, for Tab completion; those that a built-in command shadows are left out, as
     * Pi leaves them out of its autocomplete.
     *
     * @param commands the session's extension commands
     * @return {@code /name} for each command
     */
    static List<String> extensionNames(List<ExtensionCommand> commands) {
        return usable(commands).stream().map(command -> "/" + command.name()).toList();
    }

    /**
     * Returns the extension commands that a built-in command shadows, for the warning shown at startup.
     *
     * @param commands the session's extension commands
     * @return those whose {@code /name} is a built-in command
     */
    static List<ExtensionCommand> shadowed(List<ExtensionCommand> commands) {
        List<String> builtIn = names();
        return commands.stream().filter(command -> builtIn.contains("/" + command.name())).toList();
    }

    /** The extension commands no built-in shadows: typing {@code /model} always runs the built-in. */
    private static List<ExtensionCommand> usable(List<ExtensionCommand> commands) {
        List<ExtensionCommand> shadowed = shadowed(commands);
        return commands.stream().filter(command -> !shadowed.contains(command)).toList();
    }

    /** The prompts no command shadows: built-in and extension commands run before a prompt is expanded. */
    private static List<Prompt> visible(List<Prompt> prompts, List<ExtensionCommand> commands) {
        List<String> taken = new ArrayList<>(names());
        extensionNames(commands).forEach(taken::add);
        return prompts.stream().filter(prompt -> !taken.contains("/" + prompt.name())).toList();
    }

    /**
     * Renders the help.
     *
     * @param theme the styles
     * @param skills the session's skills, listed as {@code /skill:name} commands with their descriptions
     * @param prompts the session's prompts, listed as {@code /name} commands with their argument hints
     * @param commands the session's extension commands, listed with their descriptions
     * @return the lines
     */
    static List<String> lines(Theme theme, List<Skill> skills, List<Prompt> prompts,
            List<ExtensionCommand> commands) {
        var lines = new ArrayList<String>();
        lines.add(theme.bold("Commands"));
        for (Command command : COMMANDS) {
            String usage = command.argument().isEmpty() ? command.name() : command.name() + " " + command.argument();
            lines.add("  " + theme.accent(pad(usage, 24)) + theme.muted(command.description()));
        }
        lines.add("");
        lines.add(theme.bold("Shell"));
        for (String[] shell : SHELL) {
            lines.add("  " + theme.accent(pad(shell[0], 24)) + theme.muted(shell[1]));
        }
        List<ExtensionCommand> extensions = usable(commands);
        if (!extensions.isEmpty()) {
            lines.add("");
            lines.add(theme.bold("Extensions"));
            for (ExtensionCommand command : extensions) {
                lines.add("  " + theme.accent(pad("/" + command.name(), 24)) + theme.muted(command.description()));
            }
        }
        List<Prompt> shown = visible(prompts, commands);
        if (!shown.isEmpty()) {
            lines.add("");
            lines.add(theme.bold("Prompts"));
            for (Prompt prompt : shown) {
                String usage = prompt.argumentHint() == null ? "/" + prompt.name()
                        : "/" + prompt.name() + " " + prompt.argumentHint();
                String description = prompt.description().strip().lines().findFirst().orElse("");
                lines.add("  " + theme.accent(pad(usage, 24)) + theme.muted(description));
            }
        }
        if (!skills.isEmpty()) {
            lines.add("");
            lines.add(theme.bold("Skills"));
            for (Skill skill : skills) {
                String usage = SkillInvocation.COMMAND_PREFIX + skill.name() + " [request]";
                String description = skill.description().strip().lines().findFirst().orElse("");
                lines.add("  " + theme.accent(pad(usage, 24)) + theme.muted(description));
            }
        }
        lines.add("");
        lines.add(theme.bold("Keys"));
        for (String[] key : KEYS) {
            lines.add("  " + theme.accent(pad(key[0], 12)) + theme.muted(key[1]));
        }
        return lines;
    }

    private static String pad(String text, int width) {
        return text.length() >= width ? text + " " : text + " ".repeat(width - text.length());
    }
}
