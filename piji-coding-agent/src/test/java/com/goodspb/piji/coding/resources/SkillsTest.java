package com.goodspb.piji.coding.resources;

import static org.assertj.core.api.Assertions.assertThat;

import com.goodspb.piji.coding.resources.ResourceDiagnostic.Kind;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SkillsTest {

    @TempDir
    Path root;

    private Path write(String relative, String content) throws Exception {
        Path file = root.resolve(relative);
        Files.createDirectories(file.getParent());
        return Files.writeString(file, content);
    }

    private static String skill(String name, String description) {
        return "---\nname: " + name + "\ndescription: " + description + "\n---\n\n# " + name + "\n";
    }

    private static List<String> messages(Skills.LoadResult result) {
        return result.diagnostics().stream().map(ResourceDiagnostic::message).toList();
    }

    @Test
    void loadsAValidSkill() throws Exception {
        Path file = write("skills/valid-skill/SKILL.md", skill("valid-skill", "A valid skill for testing."));

        var result = Skills.fromDirectory(root.resolve("skills/valid-skill"), ResourceSource.USER);

        assertThat(result.skills()).containsExactly(new Skill("valid-skill", "A valid skill for testing.",
                file, file.getParent(), ResourceSource.USER, false));
        assertThat(result.diagnostics()).isEmpty();
    }

    @Test
    void theNameFallsBackToTheDirectoryAndNeedNotMatchIt() throws Exception {
        write("skills/dir-name/SKILL.md", "---\ndescription: No name here.\n---\n");
        write("skills/other-dir/SKILL.md", skill("different-name", "Name differs."));

        var result = Skills.fromDirectory(root.resolve("skills"), ResourceSource.USER);

        assertThat(result.skills()).extracting(Skill::name).containsExactly("dir-name", "different-name");
        assertThat(result.diagnostics()).isEmpty();
    }

    @Test
    void invalidNamesWarnButStillLoad() throws Exception {
        write("skills/a/SKILL.md", skill("Invalid_Name", "Bad characters."));
        write("skills/b/SKILL.md", skill("bad--name", "Consecutive hyphens."));
        write("skills/c/SKILL.md", skill("-edge-", "Edge hyphens."));
        write("skills/d/SKILL.md", skill("x".repeat(65), "Too long."));

        var result = Skills.fromDirectory(root.resolve("skills"), ResourceSource.USER);

        assertThat(result.skills()).hasSize(4);
        assertThat(messages(result)).containsExactly(
                "name contains invalid characters (must be lowercase a-z, 0-9, hyphens only)",
                "name must not contain consecutive hyphens",
                "name must not start or end with a hyphen",
                "name exceeds 64 characters (65)");
    }

    @Test
    void aSkillWithoutADescriptionIsSkippedWithAWarning() throws Exception {
        write("skills/missing/SKILL.md", "---\nname: missing\n---\n");
        write("skills/no-frontmatter/SKILL.md", "# No frontmatter\n");
        write("skills/long/SKILL.md", skill("long", "d".repeat(1025)));

        var result = Skills.fromDirectory(root.resolve("skills"), ResourceSource.USER);

        assertThat(result.skills()).extracting(Skill::name).containsExactly("long");
        assertThat(messages(result)).containsExactly(
                "description exceeds 1024 characters (1025)", "description is required", "description is required");
    }

    @Test
    void invalidYamlIsSkippedWithAWarningNamingTheLine() throws Exception {
        write("skills/invalid-yaml/SKILL.md", "---\nname: invalid-yaml\ndescription: [unclosed bracket\n---\n");

        var result = Skills.fromDirectory(root.resolve("skills"), ResourceSource.USER);

        assertThat(result.skills()).isEmpty();
        assertThat(messages(result)).singleElement().asString().contains("at line");
    }

    @Test
    void multilineDescriptionsAndUnknownFieldsAreKept() throws Exception {
        write("skills/multi/SKILL.md", """
                ---
                name: multi
                description: |
                  This is a multiline description.
                  It spans multiple lines.
                author: someone
                version: 1.0
                disable-model-invocation: true
                ---
                """);

        var result = Skills.fromDirectory(root.resolve("skills"), ResourceSource.USER);

        Skill skill = result.skills().getFirst();
        assertThat(skill.description()).contains("\n").contains("This is a multiline description.");
        assertThat(skill.disableModelInvocation()).isTrue();
        assertThat(result.diagnostics()).isEmpty();
    }

    @Test
    void nestedSkillsAreFoundButADirectorysOwnSkillStopsTheSearch() throws Exception {
        write("skills/nested/child-skill/SKILL.md", skill("child-skill", "Nested."));
        write("skills/root-skill/SKILL.md", skill("root-skill", "Root."));
        write("skills/root-skill/nested-child/SKILL.md", skill("nested-child", "Hidden by the root skill."));
        write("skills/.hidden/SKILL.md", skill("hidden", "Dot directories are skipped."));
        write("skills/node_modules/dep/SKILL.md", skill("dep", "Dependencies are skipped."));

        var result = Skills.fromDirectory(root.resolve("skills"), ResourceSource.USER);

        assertThat(result.skills()).extracting(Skill::name).containsExactly("child-skill", "root-skill");
    }

    @Test
    void markdownFilesAtTheTopCountOnlyWithADescription() throws Exception {
        write("skills/standalone.md", skill("standalone", "A standalone skill."));
        write("skills/notes.md", "# Just notes\n");
        write("skills/broken.md", "---\ndescription: [oops\n---\n");
        write("skills/sub/deep.md", skill("deep", "Only SKILL.md counts below the top."));

        var result = Skills.fromDirectory(root.resolve("skills"), ResourceSource.USER);

        assertThat(result.skills()).extracting(Skill::name).containsExactly("standalone");
        assertThat(result.diagnostics()).isEmpty();
    }

    @Test
    void aMissingDirectoryHasNoSkills() {
        var result = Skills.fromDirectory(root.resolve("nope"), ResourceSource.USER);

        assertThat(result.skills()).isEmpty();
        assertThat(result.diagnostics()).isEmpty();
    }

    @Test
    void explicitPathsWinOverTheProjectAndTheProjectOverTheUser() throws Exception {
        Path cwd = root.resolve("repo");
        Path agentDir = root.resolve("home/.piji");
        Path user = write("home/.piji/skills/calendar/SKILL.md", skill("calendar", "User."));
        write("home/.piji/skills/user-only/SKILL.md", skill("user-only", "User only."));
        Path project = write("repo/.piji/skills/calendar/SKILL.md", skill("calendar", "Project."));
        Path explicit = write("elsewhere/calendar.md", skill("calendar", "Explicit."));

        var result = Skills.load(cwd, agentDir, List.of("../elsewhere/calendar.md", "missing"), true);

        assertThat(result.skills()).extracting(Skill::name, Skill::description, Skill::source).containsExactly(
                org.assertj.core.groups.Tuple.tuple("calendar", "Explicit.", ResourceSource.PATH),
                org.assertj.core.groups.Tuple.tuple("user-only", "User only.", ResourceSource.USER));
        assertThat(result.diagnostics()).containsExactly(
                ResourceDiagnostic.warning("skill path does not exist", cwd.resolve("missing")),
                new ResourceDiagnostic(Kind.COLLISION, "name \"calendar\" collision", project, explicit.normalize()),
                new ResourceDiagnostic(Kind.COLLISION, "name \"calendar\" collision", user, explicit.normalize()));
        assertThat(result.diagnostics().get(1).format("Skill"))
                .isEqualTo("Skill " + project + ": name \"calendar\" collision, keeping " + explicit);
    }

    @Test
    void withoutDefaultsOnlyExplicitPathsLoad() throws Exception {
        Path cwd = root.resolve("repo");
        write("repo/.piji/skills/project/SKILL.md", skill("project", "Project."));
        write("repo/mine/SKILL.md", skill("mine", "Mine."));
        write("repo/notes.txt", "not markdown");

        var result = Skills.load(cwd, root.resolve("home"), List.of("mine", "notes.txt"), false);

        assertThat(result.skills()).extracting(Skill::name).containsExactly("mine");
        assertThat(messages(result)).containsExactly("skill path is not a markdown file");
    }

    @Test
    void aSkillReachedTwiceThroughALinkLoadsOnce() throws Exception {
        Path cwd = root.resolve("repo");
        write("repo/.piji/skills/shared/SKILL.md", skill("shared", "Shared."));
        Files.createDirectories(root.resolve("home/.piji/skills"));
        Files.createSymbolicLink(root.resolve("home/.piji/skills/shared"), root.resolve("repo/.piji/skills/shared"));

        var result = Skills.load(cwd, root.resolve("home/.piji"), List.of(), true);

        assertThat(result.skills()).extracting(Skill::name).containsExactly("shared");
        assertThat(result.diagnostics()).isEmpty();
    }

    @Test
    void formatsSkillsAsAgentSkillsXmlWithoutHiddenOnes() {
        var shown = new Skill("pdf-tools", "Read <PDF> & \"tables\" isn't hard.", Path.of("/s/pdf-tools/SKILL.md"),
                Path.of("/s/pdf-tools"), ResourceSource.USER, false);
        var hidden = new Skill("hidden", "Only by command.", Path.of("/s/hidden/SKILL.md"), Path.of("/s/hidden"),
                ResourceSource.USER, true);

        assertThat(Skills.formatForPrompt(List.of(shown, hidden), Skills.ReadTool.READ)).isEqualTo("""
                The following skills provide specialized instructions for specific tasks.
                Use the read tool to load a skill's file when the task matches its description.
                Resolve relative paths against the skill's directory (parent of SKILL.md). Use absolute paths in \
                tool calls.

                <available_skills>
                  <skill>
                    <name>pdf-tools</name>
                    <description>Read &lt;PDF&gt; &amp; &quot;tables&quot; isn&apos;t hard.</description>
                    <location>/s/pdf-tools/SKILL.md</location>
                  </skill>
                </available_skills>""");
        assertThat(Skills.formatForPrompt(List.of(shown), Skills.ReadTool.BASH))
                .contains("Use bash to load a skill's file when the task matches its description.");
        assertThat(Skills.formatForPrompt(List.of(shown), Skills.ReadTool.INDIRECT))
                .contains("\nLoad a skill's file when the task matches its description.");
        assertThat(Skills.formatForPrompt(List.of(hidden), Skills.ReadTool.READ)).isEmpty();
        assertThat(Skills.formatForPrompt(List.of(), Skills.ReadTool.READ)).isEmpty();
    }
}
