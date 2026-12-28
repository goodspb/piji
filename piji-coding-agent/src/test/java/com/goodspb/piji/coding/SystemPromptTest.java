package com.goodspb.piji.coding;

import static org.assertj.core.api.Assertions.assertThat;

import com.goodspb.piji.agent.AgentTool;
import com.goodspb.piji.agent.ToolContext;
import com.goodspb.piji.agent.ToolResult;
import com.goodspb.piji.ai.Model;
import com.goodspb.piji.ai.SystemMessage;
import com.goodspb.piji.ai.Transcripts;
import com.goodspb.piji.ai.provider.FauxProvider;
import com.goodspb.piji.ai.schema.Schema;
import com.goodspb.piji.coding.resources.ResourceSource;
import com.goodspb.piji.coding.resources.Skill;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

class SystemPromptTest {

    private static final Path CWD = Path.of("/work/project");

    /** A coding tool with a given name, snippet and guidelines. */
    record FakeTool(String name, String snippet, List<String> guidelines) implements CodingTool {
        @Override
        public String label() {
            return name;
        }

        @Override
        public String description() {
            return name;
        }

        @Override
        public JsonNode parameters() {
            return Schema.object().build();
        }

        @Override
        public ToolResult execute(String toolCallId, JsonNode args, ToolContext ctx) {
            return ToolResult.text("ok");
        }
    }

    private static String render(Map<String, String> sections) {
        return Transcripts.systemText(
                new SystemMessage("", new LinkedHashMap<>(sections), List.of(), List.of(), Instant.EPOCH));
    }

    @Test
    void defaultPromptMatchesPiLayout() {
        var prompt = SystemPrompt.of(CWD).withTools(CodingTools.defaults()).withModel(FauxProvider.SCRIPTED);

        var sections = prompt.sections();

        assertThat(sections.keySet()).containsExactly("preamble", "tools", "rules", "model", "cwd");
        assertThat(render(sections)).isEqualTo("""
                You are a coding assistant running inside piji, a coding agent harness. Help users inspect files, \
                run commands, and modify code.

                <tools>
                - read: Read file contents
                - bash: Execute bash commands (ls, grep, find, etc.)
                - edit: Make precise file edits with exact text replacement, including multiple disjoint edits in one \
                call
                - write: Create or overwrite files

                Additional tools may be available.
                </tools>

                <rules>
                - Use bash for file operations like ls, rg, find
                - Use read to examine files instead of cat or sed.
                - Use edit for targeted changes. Batch changes to one file in a single call.
                - Each edits[].oldText must exactly and uniquely match the original file. Keep matches short and \
                non-overlapping; include only enough surrounding text to make them unique.
                - Use write only for new files or complete rewrites.
                - Be concise in your responses
                - Show file paths clearly when working with files
                </rules>

                <model>
                You are powered by the model Faux (scripted) (id: faux-1, provider: faux).
                </model>

                <cwd>
                /work/project
                </cwd>""");
    }

    @Test
    void customPromptDropsToolsAndRules() {
        var sections = SystemPrompt.of(CWD)
                .withTools(CodingTools.defaults())
                .withCustomPrompt("You are a reviewer.")
                .withAppendSystemPrompt("Answer in English.")
                .sections();

        assertThat(sections.keySet()).containsExactly("preamble", "addendum", "cwd");
        assertThat(sections.get("preamble")).isEqualTo("You are a reviewer.");
        assertThat(sections.get("addendum")).isEqualTo("<addendum>\nAnswer in English.\n</addendum>");
    }

    @Test
    void rulesAreTrimmedAndDeduplicatedAndSearchToolsDropTheBashRule() {
        List<AgentTool> tools = List.of(
                new FakeTool("bash", "Run", List.of()),
                new FakeTool("grep", "", List.of(" Prefer grep ", "Be concise in your responses")));

        var sections = SystemPrompt.of(CWD).withTools(tools).withGuidelines(List.of("Prefer grep", "")).sections();

        assertThat(sections.get("tools")).isEqualTo("<tools>\n- bash: Run\n\nAdditional tools may be available.\n</tools>");
        assertThat(sections.get("rules")).isEqualTo("""
                <rules>
                - Prefer grep
                - Be concise in your responses
                - Show file paths clearly when working with files
                </rules>""");
    }

    @Test
    void noListedToolsShowsNoneAndModelNamedByIdShowsOnlyProvider() {
        var model = FauxProvider.SCRIPTED;
        var sameName = new Model(model.id(), model.id(), model.provider(), model.api(),
                model.baseUrl(), model.reasoning(), model.input(), model.contextWindow(), model.maxTokens(),
                model.cost(), model.headers(), model.compat());

        var sections = SystemPrompt.of(CWD).withModel(sameName).sections();

        assertThat(sections.get("tools")).startsWith("<tools>\n(none)\n\n");
        assertThat(sections.get("model")).contains("You are powered by the model faux-1 (provider: faux).");
    }

    @Test
    void contextFilesAreWrappedInProjectInstructions() {
        var sections = SystemPrompt.of(CWD)
                .withContextFiles(List.of(new SystemPrompt.ContextFile("/work/project/AGENTS.md", "Use tabs.")))
                .sections();

        assertThat(sections.get("project_context")).isEqualTo("""
                <project_context>
                Project-specific instructions and guidelines:

                <project_instructions path="/work/project/AGENTS.md">
                Use tabs.
                </project_instructions>
                </project_context>""");
    }

    @Test
    void skillsComeAfterProjectContextOnlyWhenAToolCanReadThem() {
        var skill = new Skill("demo", "A demo.", Path.of("/s/demo/SKILL.md"), Path.of("/s/demo"),
                ResourceSource.PROJECT, false);
        var prompt = SystemPrompt.of(CWD).withSkills(List.of(skill)).withModel(FauxProvider.SCRIPTED)
                .withContextFiles(List.of(new SystemPrompt.ContextFile("/work/project/AGENTS.md", "Use tabs.")));

        var withRead = prompt.withTools(CodingTools.defaults()).sections();
        assertThat(withRead.sequencedKeySet())
                .containsSubsequence("project_context", "skills", "model", "cwd");
        assertThat(withRead.get("skills")).startsWith("<skills>\nThe following skills provide")
                .contains("Use the read tool").contains("<location>/s/demo/SKILL.md</location>")
                .endsWith("</available_skills>\n</skills>");

        var bashOnly = prompt.withTools(List.of(new FakeTool("bash", "", List.of()))).sections();
        assertThat(bashOnly.get("skills")).contains("Use bash to load");

        var customWithRead = prompt.withTools(CodingTools.defaults()).withCustomPrompt("Custom.").sections();
        assertThat(customWithRead).containsKey("skills");

        assertThat(prompt.sections()).doesNotContainKey("skills");
        assertThat(prompt.withTools(CodingTools.defaults()).withSkills(List.of()).sections())
                .doesNotContainKey("skills");
    }

    @Test
    void diffReportsChangedAddedAndRemovedSections() {
        var previous = new LinkedHashMap<String, String>();
        previous.put("preamble", "p");
        previous.put("model", "<model>\nold\n</model>");
        previous.put("addendum", "<addendum>\nx\n</addendum>");
        var current = new LinkedHashMap<String, String>();
        current.put("preamble", "p");
        current.put("model", "<model>\nnew\n</model>");
        current.put("cwd", "<cwd>\n/\n</cwd>");

        var patch = SystemPrompt.diff(previous, current);

        var expected = new LinkedHashMap<String, @Nullable String>();
        expected.put("model", "<model>\nnew\n</model>");
        expected.put("cwd", "<cwd>\n/\n</cwd>");
        expected.put("addendum", null);
        assertThat(new ArrayList<>(patch.entrySet())).isEqualTo(new ArrayList<>(expected.entrySet()));
        assertThat(SystemPrompt.diff(current, current)).isEmpty();
    }
}
