package com.goodspb.piji.coding.resources;

import com.goodspb.piji.coding.internal.Frontmatter;
import com.goodspb.piji.coding.internal.Frontmatter.FrontmatterException;
import com.goodspb.piji.coding.internal.ToolPaths;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Loads prompts and expands {@code /name [args]} commands into them, a port of Pi's prompt templates
 * ({@code core/prompt-templates.ts}).
 *
 * <p>A prompts directory holds one prompt per {@code .md} file directly inside it; subdirectories are not
 * searched. Arguments are split like a shell's and substituted into the prompt's body: see {@link #parseArgs}
 * and {@link #substitute}.
 */
public final class Prompts {

    /** The longest description taken from the body's first line; a longer line is cut and gets {@code ...}. */
    public static final int MAX_FIRST_LINE_DESCRIPTION = 60;

    private static final Pattern COMMAND =
            Pattern.compile("^/(\\S+)(?:\\s+(.*))?$", Pattern.DOTALL | Pattern.UNICODE_CHARACTER_CLASS);
    private static final Pattern PLACEHOLDER = Pattern.compile(
            "\\$\\{(\\d+|ARGUMENTS|@):-([^}]*)}|\\$\\{@:(\\d+)(?::(\\d+))?}|\\$(ARGUMENTS|@|\\d+)");

    private Prompts() {}

    /**
     * The prompts found and the problems met finding them.
     *
     * @param prompts the prompts, with unique names, in the order found
     * @param diagnostics the problems, collisions last
     */
    public record LoadResult(List<Prompt> prompts, List<ResourceDiagnostic> diagnostics) {

        /**
         * Copies the lists.
         *
         * @param prompts the prompts
         * @param diagnostics the problems
         */
        public LoadResult {
            prompts = List.copyOf(prompts);
            diagnostics = List.copyOf(diagnostics);
        }
    }

    /**
     * Loads the prompts for a working directory. Explicit paths come first, then the project's
     * {@code .piji/prompts}, then the user's {@code prompts} directory under {@code agentDir}; on a name collision
     * the first one found is kept, as in Pi.
     *
     * @param cwd the working directory
     * @param agentDir the global configuration directory, normally {@code ~/.piji}
     * @param paths prompt files or directories given explicitly; {@code ~} and relative paths are resolved
     *     against the home directory and {@code cwd}
     * @param includeDefaults whether to search the project and user directories
     * @return the prompts and the problems
     */
    public static LoadResult load(Path cwd, Path agentDir, List<String> paths, boolean includeDefaults) {
        var found = new ArrayList<Prompt>();
        var diagnostics = new ArrayList<ResourceDiagnostic>();
        for (String raw : paths) {
            if (raw.isBlank()) {
                continue;
            }
            Path path = ToolPaths.resolve(raw.strip(), cwd);
            if (!Files.exists(path)) {
                diagnostics.add(ResourceDiagnostic.warning("prompt path does not exist", path));
            } else if (Files.isDirectory(path)) {
                add(fromDirectory(path, ResourceSource.PATH), found, diagnostics);
            } else if (Files.isRegularFile(path) && path.toString().endsWith(".md")) {
                add(fromFile(path, ResourceSource.PATH), found, diagnostics);
            } else {
                diagnostics.add(ResourceDiagnostic.warning("prompt path is not a markdown file", path));
            }
        }
        if (includeDefaults) {
            Path workDir = cwd.toAbsolutePath().normalize();
            add(fromDirectory(workDir.resolve(".piji").resolve("prompts"), ResourceSource.PROJECT), found,
                    diagnostics);
            add(fromDirectory(agentDir.toAbsolutePath().normalize().resolve("prompts"), ResourceSource.USER), found,
                    diagnostics);
        }
        var byName = new LinkedHashMap<String, Prompt>();
        var collisions = new ArrayList<ResourceDiagnostic>();
        for (Prompt prompt : found) {
            Prompt existing = byName.putIfAbsent(prompt.name(), prompt);
            if (existing != null) {
                collisions.add(new ResourceDiagnostic(ResourceDiagnostic.Kind.COLLISION,
                        "name \"/" + prompt.name() + "\" collision", prompt.filePath(), existing.filePath()));
            }
        }
        diagnostics.addAll(collisions);
        return new LoadResult(List.copyOf(byName.values()), diagnostics);
    }

    private static void add(LoadResult result, List<Prompt> prompts, List<ResourceDiagnostic> diagnostics) {
        prompts.addAll(result.prompts());
        diagnostics.addAll(result.diagnostics());
    }

    /**
     * Loads the {@code .md} files directly in a directory, sorted by name. A directory that does not exist has
     * none.
     *
     * @param dir the directory
     * @param source where the prompts count as found
     * @return the prompts and the problems; names are not checked for collisions here
     */
    public static LoadResult fromDirectory(Path dir, ResourceSource source) {
        var prompts = new ArrayList<Prompt>();
        var diagnostics = new ArrayList<ResourceDiagnostic>();
        if (!Files.isDirectory(dir)) {
            return new LoadResult(prompts, diagnostics);
        }
        List<Path> files;
        try (Stream<Path> listing = Files.list(dir)) {
            files = listing.filter(p -> p.getFileName().toString().endsWith(".md") && Files.isRegularFile(p))
                    .sorted(Comparator.comparing(p -> p.getFileName().toString())).toList();
        } catch (IOException | UncheckedIOException e) {
            diagnostics.add(ResourceDiagnostic.warning("could not list directory: " + e.getMessage(), dir));
            return new LoadResult(prompts, diagnostics);
        }
        for (Path file : files) {
            add(fromFile(file, source), prompts, diagnostics);
        }
        return new LoadResult(prompts, diagnostics);
    }

    /**
     * Loads one prompt file. A file that cannot be read, or whose frontmatter is not valid YAML, is skipped with
     * a warning.
     *
     * @param file the Markdown file
     * @param source where the prompt counts as found
     * @return the prompt, if any, and the problems
     */
    public static LoadResult fromFile(Path file, ResourceSource source) {
        Path absolute = file.toAbsolutePath().normalize();
        Frontmatter frontmatter;
        try {
            frontmatter = Frontmatter.parse(Files.readString(absolute, StandardCharsets.UTF_8));
        } catch (IOException | UncheckedIOException e) {
            return new LoadResult(List.of(),
                    List.of(ResourceDiagnostic.warning("could not read prompt file: " + e.getMessage(), absolute)));
        } catch (FrontmatterException e) {
            return new LoadResult(List.of(), List.of(ResourceDiagnostic.warning(e.getMessage(), absolute)));
        }
        String fileName = absolute.getFileName().toString();
        String name = fileName.substring(0, fileName.length() - ".md".length());
        String description = frontmatter.string("description");
        if (description == null || description.isEmpty()) {
            description = firstLine(frontmatter.body());
        }
        String hint = frontmatter.string("argument-hint");
        var prompt = new Prompt(name, description, hint == null || hint.isEmpty() ? null : hint, frontmatter.body(),
                absolute, source);
        return new LoadResult(List.of(prompt), List.of());
    }

    private static String firstLine(String body) {
        Optional<String> line = body.lines().filter(l -> !l.isBlank()).findFirst();
        if (line.isEmpty()) {
            return "";
        }
        String text = line.get();
        return text.length() > MAX_FIRST_LINE_DESCRIPTION
                ? text.substring(0, MAX_FIRST_LINE_DESCRIPTION) + "..." : text;
    }

    /**
     * Expands a prompt command, as Pi's {@code expandPromptTemplate}: {@code /name} followed by whitespace and the
     * arguments. Text that is not a command, or names no prompt, is returned unchanged.
     *
     * @param text the typed text
     * @param prompts the prompts
     * @return the prompt's body with the arguments substituted, or {@code text}
     */
    public static String expand(String text, List<Prompt> prompts) {
        if (!text.startsWith("/")) {
            return text;
        }
        Matcher m = COMMAND.matcher(text);
        if (!m.matches()) {
            return text;
        }
        String name = m.group(1);
        String args = m.group(2) == null ? "" : m.group(2);
        return prompts.stream().filter(prompt -> prompt.name().equals(name)).findFirst()
                .map(prompt -> substitute(prompt.content(), parseArgs(args)))
                .orElse(text);
    }

    /**
     * Splits arguments like a shell, as Pi's {@code parseCommandArgs}. Whitespace separates arguments. A single or
     * double quote opens quoting only at the start of an argument, so apostrophes inside words stay text; inside
     * quotes, a backslash before the same quote keeps it as text and other backslashes are kept. A quote that is
     * never closed is text too. {@code ""} and {@code ''} are empty arguments.
     *
     * @param text the text after the command
     * @return the arguments
     */
    public static List<String> parseArgs(String text) {
        var args = new ArrayList<String>();
        var current = new StringBuilder();
        boolean hasToken = false;
        char quote = 0;
        int quoteStart = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (quote != 0) {
                if (c == '\\' && i + 1 < text.length() && text.charAt(i + 1) == quote) {
                    current.append(quote);
                    i++;
                } else if (c == quote) {
                    quote = 0;
                } else {
                    current.append(c);
                }
            } else if ((c == '"' || c == '\'') && !hasToken) {
                quote = c;
                quoteStart = i;
                hasToken = true;
            } else if (isWhitespace(c)) {
                if (hasToken) {
                    args.add(current.toString());
                    current.setLength(0);
                    hasToken = false;
                }
            } else {
                current.append(c);
                hasToken = true;
            }
            if (quote != 0 && i == text.length() - 1) {
                // An unclosed quote is text: keep the quote character and read on from just after it.
                quote = 0;
                current.setLength(0);
                current.append(text.charAt(quoteStart));
                i = quoteStart;
            }
        }
        if (hasToken) {
            args.add(current.toString());
        }
        return args;
    }

    /**
     * Substitutes arguments into a prompt's body, as Pi's {@code substituteArgs}, in one pass: values that contain
     * placeholders are not substituted again.
     *
     * <ul>
     *   <li>{@code $1}, {@code $2}, ...: one argument, empty when missing ({@code $0} is always empty)
     *   <li>{@code $@} and {@code $ARGUMENTS}: all arguments joined with spaces
     *   <li>{@code ${1:-default}}, {@code ${@:-default}}, {@code ${ARGUMENTS:-default}}: the same, or the default
     *       when that is empty
     *   <li>{@code ${@:N}} and {@code ${@:N:L}}: the arguments from the Nth on, or L of them
     * </ul>
     *
     * @param content the prompt's body
     * @param args the arguments
     * @return the text with the placeholders replaced
     */
    public static String substitute(String content, List<String> args) {
        String all = String.join(" ", args);
        Matcher m = PLACEHOLDER.matcher(content);
        var out = new StringBuilder();
        while (m.find()) {
            String value;
            if (m.group(1) != null) {
                String target = m.group(1);
                String arg = target.equals("@") || target.equals("ARGUMENTS") ? all : arg(args, target);
                value = arg.isEmpty() ? m.group(2) : arg;
            } else if (m.group(3) != null) {
                long start = Math.max(0, number(m.group(3)) - 1);
                long end = m.group(4) == null ? args.size() : start + number(m.group(4));
                int from = (int) Math.min(start, args.size());
                int to = (int) Math.max(from, Math.min(end, args.size()));
                value = String.join(" ", args.subList(from, to));
            } else {
                String simple = m.group(5);
                value = simple.equals("@") || simple.equals("ARGUMENTS") ? all : arg(args, simple);
            }
            m.appendReplacement(out, Matcher.quoteReplacement(value));
        }
        m.appendTail(out);
        return out.toString();
    }

    /** The argument a 1-based position names, or empty when there is none. */
    private static String arg(List<String> args, String digits) {
        long index = number(digits) - 1;
        return index >= 0 && index < args.size() ? args.get((int) index) : "";
    }

    /** A decimal number; one too long for a long counts as very large. */
    private static long number(String digits) {
        return digits.length() > 18 ? Long.MAX_VALUE / 2 : Long.parseLong(digits);
    }

    /** JavaScript's {@code \s}: Unicode whitespace and space separators. */
    private static boolean isWhitespace(char c) {
        return Character.isWhitespace(c) || Character.isSpaceChar(c) || c == '\uFEFF';
    }
}
