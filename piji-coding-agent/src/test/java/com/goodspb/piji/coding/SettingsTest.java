package com.goodspb.piji.coding;

import static org.assertj.core.api.Assertions.assertThat;

import com.goodspb.piji.ai.ThinkingLevel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class SettingsTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @TempDir
    Path cwd;

    @TempDir
    Path agentDir;

    private final List<String> warnings = new ArrayList<>();

    private Settings of(String global, String project) {
        return Settings.of(json(global), json(project), warnings::add);
    }

    private static JsonNode json(String text) {
        return JSON.readTree(text);
    }

    @Test
    void projectValuesWinAndNestedObjectsMerge() {
        Settings settings = of("""
                {"defaultProvider": "anthropic", "defaultModel": "claude-opus-5-5", "defaultThinkingLevel": "low",
                 "shellPath": "/bin/zsh"}""", """
                {"defaultModel": "claude-sonnet-5-5", "defaultThinkingLevel": "HIGH"}""");

        assertThat(settings.defaultProvider()).isEqualTo("anthropic");
        assertThat(settings.defaultModel()).isEqualTo("claude-sonnet-5-5");
        assertThat(settings.defaultThinkingLevel()).isEqualTo(ThinkingLevel.HIGH);
        assertThat(settings.shellPath()).isEqualTo("/bin/zsh");
        assertThat(warnings).isEmpty();
    }

    @Test
    void httpProxyIsReadFromTheGlobalFileOnly() {
        assertThat(of("{}", """
                {"httpProxy": "http://project:1"}""").httpProxy()).isNull();
        assertThat(of("""
                {"httpProxy": " http://global:1 "}""", "{}").httpProxy()).isEqualTo("http://global:1");
    }

    @Test
    void defaultToolsFollowPiRules() {
        assertThat(Settings.EMPTY.toolNames()).containsExactly("read", "bash", "edit", "write");
        assertThat(of("""
                {"defaultTools": ["read", "bash"]}""", "{}").toolNames()).containsExactly("read", "bash");
        assertThat(of("""
                {"defaultTools": ["-edit", "+grep"]}""", "{}").toolNames())
                .containsExactly("read", "bash", "write", "grep");
        // A project list of only modifiers changes the global selection.
        assertThat(of("""
                {"defaultTools": ["read", "bash"]}""", """
                {"defaultTools": ["-bash", "+write"]}""").toolNames()).containsExactly("read", "write");
        // A project list with names replaces it.
        assertThat(of("""
                {"defaultTools": ["read", "bash"]}""", """
                {"defaultTools": ["edit"]}""").toolNames()).containsExactly("edit");
        assertThat(of("""
                {"defaultTools": []}""", "{}").toolNames()).isEmpty();
    }

    @Test
    void fieldsOfTheWrongTypeAreIgnoredWithAWarning() {
        Settings settings = of("""
                {"defaultModel": 3, "defaultThinkingLevel": "huge", "defaultTools": "read"}""", "{}");

        assertThat(settings).isEqualTo(Settings.EMPTY);
        assertThat(warnings).containsExactly(
                "Ignoring setting defaultTools: expected a list of tool names",
                "Ignoring setting defaultModel: expected a string",
                "Ignoring setting defaultThinkingLevel: unknown level huge");
    }

    @Test
    void loadReadsBothFilesAndSkipsBrokenOnes() throws Exception {
        Files.writeString(agentDir.resolve("settings.json"), "\uFEFF{\"defaultProvider\": \"openai\"}");
        Files.createDirectories(cwd.resolve(".piji"));
        Files.writeString(cwd.resolve(".piji/settings.json"), "[1]");

        Settings settings = Settings.load(cwd, agentDir, warnings::add);

        assertThat(settings.defaultProvider()).isEqualTo("openai");
        assertThat(warnings).containsExactly(
                "Ignoring " + cwd.resolve(".piji/settings.json") + ": expected a JSON object");
    }

    @Test
    void missingFilesMeanNoSettings() {
        assertThat(Settings.load(cwd, agentDir, warnings::add)).isEqualTo(Settings.EMPTY);
        assertThat(warnings).isEmpty();
    }
}
