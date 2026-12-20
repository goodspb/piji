package com.goodspb.piji.coding;

import com.goodspb.piji.agent.AgentTool;
import com.goodspb.piji.ai.Model;
import com.goodspb.piji.coding.resources.Skill;
import com.goodspb.piji.coding.resources.Skills;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.SequencedMap;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * The inputs of the coding agent's system prompt, and the named sections built from them.
 *
 * <p>The prompt is an ordered set of sections stored in the transcript's system messages. {@code preamble}
 * is plain text; every other section is wrapped in a tag of its own name, such as {@code <cwd>...</cwd>},
 * so the model can match a later update to it. Sections in order: {@code preamble}, {@code tools},
 * {@code rules}, {@code addendum}, {@code project_context}, {@code skills}, {@code model}, {@code cwd}. The
 * current date is left out, as in Pi, so the prompt stays stable and a prompt cache stays valid.
 *
 * @param cwd the working directory
 * @param tools the active tools; those that are {@link CodingTool}s with a snippet are listed, and their
 *     guidelines become rules
 * @param customPrompt replaces the preamble and drops the {@code tools} and {@code rules} sections;
 *     {@code null} or empty for the default
 * @param appendSystemPrompt text for the {@code addendum} section; empty for none
 * @param guidelines extra rules added after the tools' guidelines
 * @param contextFiles project instruction files, in order
 * @param skills skills listed in the {@code skills} section when a {@code read} or {@code bash} tool is active,
 *     even with a custom prompt, as in Pi
 * @param model the model the prompt is sent to, or {@code null} to leave the {@code model} section out
 */
public record SystemPrompt(
        Path cwd,
        List<AgentTool> tools,
        @Nullable String customPrompt,
        String appendSystemPrompt,
        List<String> guidelines,
        List<ContextFile> contextFiles,
        List<Skill> skills,
        @Nullable Model model) {

    /** The default preamble. */
    public static final String PREAMBLE = "You are a coding assistant running inside piji, a coding agent harness."
            + " Help users inspect files, run commands, and modify code.";

    private static final String PREAMBLE_SECTION = "preamble";

    /**
     * Copies the lists into unmodifiable lists.
     *
     * @param cwd the working directory
     * @param tools the active tools
     * @param customPrompt a replacement preamble, or {@code null}
     * @param appendSystemPrompt addendum text
     * @param guidelines extra rules
     * @param contextFiles project instruction files
     * @param skills skills
     * @param model the model, or {@code null}
     */
    public SystemPrompt {
        Objects.requireNonNull(cwd, "cwd");
        Objects.requireNonNull(appendSystemPrompt, "appendSystemPrompt");
        tools = List.copyOf(tools);
        guidelines = List.copyOf(guidelines);
        contextFiles = List.copyOf(contextFiles);
        skills = List.copyOf(skills);
    }

    /**
     * Starts a prompt with the default preamble, no tools and nothing else.
     *
     * @param cwd the working directory
     * @return the prompt inputs
     */
    public static SystemPrompt of(Path cwd) {
        return new SystemPrompt(cwd, List.of(), null, "", List.of(), List.of(), List.of(), null);
    }

    /**
     * Returns a copy with other tools.
     *
     * @param tools the active tools
     * @return the new prompt inputs
     */
    public SystemPrompt withTools(List<? extends AgentTool> tools) {
        return new SystemPrompt(cwd, List.copyOf(tools), customPrompt, appendSystemPrompt, guidelines,
                contextFiles, skills, model);
    }

    /**
     * Returns a copy with another custom preamble.
     *
     * @param customPrompt the replacement preamble, or {@code null} for the default
     * @return the new prompt inputs
     */
    public SystemPrompt withCustomPrompt(@Nullable String customPrompt) {
        return new SystemPrompt(cwd, tools, customPrompt, appendSystemPrompt, guidelines, contextFiles, skills, model);
    }

    /**
     * Returns a copy with another addendum.
     *
     * @param appendSystemPrompt the addendum text; empty for none
     * @return the new prompt inputs
     */
    public SystemPrompt withAppendSystemPrompt(String appendSystemPrompt) {
        return new SystemPrompt(cwd, tools, customPrompt, appendSystemPrompt, guidelines, contextFiles, skills, model);
    }

    /**
     * Returns a copy with other extra rules.
     *
     * @param guidelines the extra rules
     * @return the new prompt inputs
     */
    public SystemPrompt withGuidelines(List<String> guidelines) {
        return new SystemPrompt(cwd, tools, customPrompt, appendSystemPrompt, guidelines, contextFiles, skills, model);
    }

    /**
     * Returns a copy with other project instruction files.
     *
     * @param contextFiles the files, in order
     * @return the new prompt inputs
     */
    public SystemPrompt withContextFiles(List<ContextFile> contextFiles) {
        return new SystemPrompt(cwd, tools, customPrompt, appendSystemPrompt, guidelines, contextFiles, skills, model);
    }

    /**
     * Returns a copy with other skills.
     *
     * @param skills the skills, such as those found by {@link Skills#load}
     * @return the new prompt inputs
     */
    public SystemPrompt withSkills(List<Skill> skills) {
        return new SystemPrompt(cwd, tools, customPrompt, appendSystemPrompt, guidelines, contextFiles, skills, model);
    }

    /**
     * Returns a copy for another model.
     *
     * @param model the model, or {@code null} to leave the {@code model} section out
     * @return the new prompt inputs
     */
    public SystemPrompt withModel(@Nullable Model model) {
        return new SystemPrompt(cwd, tools, customPrompt, appendSystemPrompt, guidelines, contextFiles, skills, model);
    }

    /**
     * Builds the sections, in order, each ready to be rendered.
     *
     * @return an unmodifiable map from section name to text; {@code preamble} comes first
     */
    public SequencedMap<String, String> sections() {
        var body = new LinkedHashMap<String, String>();
        String preamble;
        if (customPrompt != null && !customPrompt.isEmpty()) {
            preamble = customPrompt;
        } else {
            preamble = PREAMBLE;
            body.put("tools", toolList() + "\n\nAdditional tools may be available.");
            body.put("rules", rules());
        }
        if (!appendSystemPrompt.isEmpty()) {
            body.put("addendum", appendSystemPrompt);
        }
        if (!contextFiles.isEmpty()) {
            body.put("project_context", projectContext());
        }
        String skillsSection = skillsSection();
        if (!skillsSection.isEmpty()) {
            body.put("skills", skillsSection);
        }
        if (model != null) {
            body.put("model", modelLine(model));
        }
        body.put("cwd", cwd.toString().replace('\\', '/'));

        var sections = new LinkedHashMap<String, String>();
        sections.put(PREAMBLE_SECTION, preamble);
        body.forEach((name, content) -> sections.put(name, "<" + name + ">\n" + content + "\n</" + name + ">"));
        return Collections.unmodifiableSequencedMap(sections);
    }

    /**
     * Compares the sections the model has with the wanted ones; a port of Pi's
     * {@code diffSystemPromptSections}.
     *
     * @param previous the sections replayed from the transcript
     * @param current the wanted sections
     * @return the patch for a system message: changed or new sections with their text, removed ones with
     *     {@code null}; empty when nothing changed
     */
    public static SequencedMap<String, @Nullable String> diff(
            Map<String, ? extends @Nullable String> previous, SequencedMap<String, String> current) {
        var patch = new LinkedHashMap<String, @Nullable String>();
        current.forEach((name, text) -> {
            if (!text.equals(previous.get(name))) {
                patch.put(name, text);
            }
        });
        for (String name : previous.keySet()) {
            if (!current.containsKey(name)) {
                patch.put(name, null);
            }
        }
        return Collections.unmodifiableSequencedMap(patch);
    }

    private String toolList() {
        var lines = new ArrayList<String>();
        for (AgentTool tool : tools) {
            if (tool instanceof CodingTool coding && !coding.snippet().isEmpty()) {
                lines.add("- " + coding.name() + ": " + coding.snippet());
            }
        }
        return lines.isEmpty() ? "(none)" : String.join("\n", lines);
    }

    private String rules() {
        Set<String> names = new LinkedHashSet<>();
        tools.forEach(tool -> names.add(tool.name()));
        var rules = new LinkedHashSet<String>();
        boolean findTools = names.contains("grep") || names.contains("find") || names.contains("ls");
        if (names.contains("bash") && !findTools) {
            addRule(rules, "Use bash for file operations like ls, rg, find");
        }
        for (AgentTool tool : tools) {
            if (tool instanceof CodingTool coding) {
                coding.guidelines().forEach(rule -> addRule(rules, rule));
            }
        }
        guidelines.forEach(rule -> addRule(rules, rule));
        addRule(rules, "Be concise in your responses");
        addRule(rules, "Show file paths clearly when working with files");
        return String.join("\n", rules.stream().map(rule -> "- " + rule).toList());
    }

    private static void addRule(Set<String> rules, String rule) {
        String trimmed = rule.strip();
        if (!trimmed.isEmpty()) {
            rules.add(trimmed);
        }
    }

    /** Pi's rule: the skills are listed only when a tool can read their files, preferring read over bash. */
    private String skillsSection() {
        Set<String> names = new LinkedHashSet<>();
        tools.forEach(tool -> names.add(tool.name()));
        if (skills.isEmpty() || !(names.contains("read") || names.contains("bash"))) {
            return "";
        }
        return Skills.formatForPrompt(skills, names.contains("read") ? Skills.ReadTool.READ : Skills.ReadTool.BASH);
    }

    private String projectContext() {
        var parts = new ArrayList<String>();
        parts.add("Project-specific instructions and guidelines:");
        for (ContextFile file : contextFiles) {
            parts.add("<project_instructions path=\"" + file.path() + "\">\n" + file.content()
                    + "\n</project_instructions>");
        }
        return String.join("\n\n", parts);
    }

    private static String modelLine(Model model) {
        String details = model.name().equals(model.id())
                ? "provider: " + model.provider()
                : "id: " + model.id() + ", provider: " + model.provider();
        return "You are powered by the model " + model.name() + " (" + details + ").";
    }

    /**
     * A project instruction file, such as an {@code AGENTS.md}.
     *
     * @param path the file's path, as shown to the model
     * @param content the file's text
     */
    public record ContextFile(String path, String content) {}
}
