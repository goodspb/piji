package com.goodspb.piji.cli;

import static org.assertj.core.api.Assertions.assertThat;

import com.goodspb.piji.ai.Api;
import com.goodspb.piji.ai.ApiProvider;
import com.goodspb.piji.ai.AssistantEventStream;
import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.Context;
import com.goodspb.piji.ai.Model;
import com.goodspb.piji.ai.ModelRegistry;
import com.goodspb.piji.ai.PijiAi;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.StreamOptions;
import com.goodspb.piji.ai.SystemMessage;
import com.goodspb.piji.ai.Tool;
import com.goodspb.piji.ai.Transcripts;
import com.goodspb.piji.ai.UserMessage;
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.ThinkingLevel;
import com.goodspb.piji.ai.provider.FauxProvider;
import com.goodspb.piji.coding.Settings;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.UnaryOperator;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Timeout(10)
class CliTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @TempDir
    Path cwd;

    @TempDir
    Path home;

    private final FauxProvider faux = new FauxProvider();
    private final List<Context> requests = new CopyOnWriteArrayList<>();
    private final List<@Nullable String> apiKeys = new CopyOnWriteArrayList<>();
    private final List<ThinkingLevel> thinkingLevels = new CopyOnWriteArrayList<>();
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();
    private Map<String, String> env = Map.of();
    private String stdin = "";
    private boolean terminal = false;

    private int run(String... args) {
        var environment = new Cli.Environment(
                cwd,
                home,
                env::get,
                new ByteArrayInputStream(stdin.getBytes(StandardCharsets.UTF_8)),
                terminal,
                terminal,
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8),
                lookup -> PijiAi.builder().provider(capturingKeys()).build(),
                ModelRegistry.empty().withModels(List.of(FauxProvider.SCRIPTED)));
        return new Cli(environment).run(args);
    }

    /** Wraps the faux provider to record the API key each request carries. */
    private ApiProvider capturingKeys() {
        return new ApiProvider() {
            @Override
            public Api api() {
                return faux.api();
            }

            @Override
            public AssistantEventStream stream(Model model, Context context, StreamOptions options) {
                apiKeys.add(options.apiKey());
                thinkingLevels.add(options.thinking());
                return faux.stream(model, context, options);
            }
        };
    }

    private void writeFile(Path file, String content) throws Exception {
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }

    private void enqueue(AssistantMessage reply) {
        faux.enqueue((context, model) -> {
            requests.add(context);
            return reply;
        });
    }

    private String out() {
        return out.toString(StandardCharsets.UTF_8);
    }

    private String err() {
        return err.toString(StandardCharsets.UTF_8);
    }

    private static String lastUserText(Context context) {
        var users = context.messages().stream().filter(UserMessage.class::isInstance).toList();
        return ((TextContent) ((UserMessage) users.getLast()).content().getFirst()).text();
    }

    @Test
    void printModeRunsToolsAndPrintsTheFinalText() throws Exception {
        var args = JSON.createObjectNode().put("path", "hello.txt").put("content", "hi");
        enqueue(FauxProvider.reply(StopReason.TOOL_USE, FauxProvider.toolCall("write", args)));
        enqueue(FauxProvider.text("Created hello.txt."));

        int code = run("-p", "--model", "faux/faux-1", "Create hello.txt");

        assertThat(code).isZero();
        assertThat(out()).isEqualTo("Created hello.txt.\n");
        assertThat(err()).isEmpty();
        assertThat(Files.readString(cwd.resolve("hello.txt"))).isEqualTo("hi");
        var system = Transcripts.currentSystemMessage(requests.getFirst().messages()).orElseThrow();
        assertThat(system.toolsAdded()).extracting(Tool::name).containsExactly("read", "bash", "edit", "write");
        assertThat(Transcripts.systemText(system)).contains("<cwd>\n" + cwd.toString().replace('\\', '/'));
    }

    @Test
    void jsonModeWritesOneEventPerLineInPiFormat() throws Exception {
        enqueue(FauxProvider.text("hello"));

        int code = run("--mode", "json", "--model", "faux/faux-1", "Say hello");

        assertThat(code).isZero();
        List<JsonNode> events = out().lines().map(JSON::readTree).toList();
        assertThat(events.getFirst().get("type").asString()).isEqualTo("agent_start");
        assertThat(events.getLast().get("type").asString()).isEqualTo("agent_end");
        var update = events.stream().filter(e -> e.get("type").asString().equals("message_update")).findFirst()
                .orElseThrow();
        assertThat(update.has("message")).isFalse();
        assertThat(update.get("usage").has("totalTokens")).isTrue();
        assertThat(update.get("assistantMessageEvent").get("type").asString()).isEqualTo("text_start");
        assertThat(update.get("assistantMessageEvent").get("contentIndex").asInt()).isZero();
        var end = events.stream()
                .filter(e -> e.get("type").asString().equals("message_end")
                        && e.get("message").get("role").asString().equals("assistant"))
                .findFirst().orElseThrow();
        assertThat(end.get("message").get("stopReason").asString()).isEqualTo("stop");
        assertThat(end.get("message").get("content").get(0).get("text").asString()).isEqualTo("hello");
        assertThat(events.getLast().get("messages").get(0).get("role").asString()).isEqualTo("user");
    }

    @Test
    void failedRequestPrintsTheErrorAndExitsWithOne() {
        enqueue(FauxProvider.failure(StopReason.ERROR, "rate limited"));

        int code = run("-p", "--model", "faux/faux-1", "hi");

        assertThat(code).isEqualTo(1);
        assertThat(out()).isEmpty();
        assertThat(err()).isEqualTo("rate limited\n");
    }

    @Test
    void pipedStdinIsJoinedWithTheFirstMessageAndLaterMessagesFollow() {
        enqueue(FauxProvider.text("one"));
        enqueue(FauxProvider.text("two"));
        stdin = "  some log\n";

        int code = run("--model", "faux/faux-1", "Summarize", "Again");

        assertThat(code).isZero();
        assertThat(lastUserText(requests.get(0))).isEqualTo("some log\n\nSummarize");
        assertThat(lastUserText(requests.get(1))).isEqualTo("Again");
        assertThat(out()).isEqualTo("two\n");
    }

    @Test
    void toolsOptionSelectsToolsAndRejectsUnknownOnes() {
        enqueue(FauxProvider.text("ok"));

        assertThat(run("-p", "--model", "faux/faux-1", "--tools", "read, bash", "hi")).isZero();
        SystemMessage system = Transcripts.currentSystemMessage(requests.getFirst().messages()).orElseThrow();
        assertThat(system.toolsAdded()).extracting(Tool::name).containsExactly("read", "bash");

        assertThat(run("-p", "--model", "faux/faux-1", "--tools", "read,grep", "hi")).isEqualTo(1);
        assertThat(err()).contains("Unknown tool: grep (available: read, bash, edit, write)");
    }

    @Test
    void userModelsJsonAddsModels() throws Exception {
        Files.createDirectories(home.resolve(".piji"));
        Files.writeString(home.resolve(".piji/models.json"), """
                {"providers": {"local": {"api": "faux", "baseUrl": "http://localhost",
                  "models": [{"id": "tiny", "name": "Tiny"}]}}}""");
        enqueue(FauxProvider.text("ok"));

        int code = run("-p", "--model", "local/tiny", "--system-prompt", "Be brief.", "hi");

        assertThat(code).isZero();
        String prompt = Transcripts.systemText(
                Transcripts.currentSystemMessage(requests.getFirst().messages()).orElseThrow());
        assertThat(prompt).startsWith("Be brief.").contains("You are powered by the model Tiny (id: tiny,"
                + " provider: local).");
    }

    @Test
    void usageErrorsAndModeChecksExitWithOne() {
        assertThat(run("--thinking", "huge", "hi")).isEqualTo(1);
        assertThat(err()).contains("Invalid thinking level: huge");

        assertThat(run("--bogus")).isEqualTo(1);
        assertThat(err()).contains("Unknown option: '--bogus'").contains("Run 'piji --help' for usage.");

        assertThat(run("-p", "--model", "faux/nope", "hi")).isEqualTo(1);
        assertThat(err()).contains("Unknown model: faux/nope");

        assertThat(run("-p", "--model", "faux/faux-1")).isEqualTo(1);
        assertThat(err()).contains("No message given");

        terminal = true;
        assertThat(run("--model", "faux/faux-1", "hi")).isEqualTo(1);
        assertThat(err()).contains("Interactive mode is not available yet; use -p or --mode json");
    }

    @Test
    void helpAndVersion() {
        assertThat(run("--help")).isZero();
        assertThat(out()).contains("Usage: piji [options] [message ...]").contains("--append-system-prompt");

        assertThat(run("-v")).isZero();
        assertThat(out()).contains("piji ");
    }

    @Test
    void thinkingDefaultsToOffForOpenAiOnChatCompletions() {
        ModelRegistry registry = ModelRegistry.builtIn();

        assertThat(Cli.defaultThinking(registry.find("openai", "gpt-6.1-terra").orElseThrow()))
                .isEqualTo(ThinkingLevel.OFF);
        assertThat(Cli.defaultThinking(registry.find("deepseek", "deepseek-v4-pro").orElseThrow()))
                .isEqualTo(ThinkingLevel.MEDIUM);
        assertThat(Cli.defaultThinking(FauxProvider.SCRIPTED)).isEqualTo(ThinkingLevel.MEDIUM);
    }

    @Test
    void defaultModelIsThePreferredModelOfTheFirstProviderWithAKey() throws Exception {
        ModelRegistry registry = ModelRegistry.builtIn();
        Set<String> withKeys = Set.of("openai", "deepseek");

        assertThat(ModelSelection.select(registry, null, null, Settings.EMPTY, withKeys::contains).id())
                .isEqualTo("gpt-6.1-terra");
        assertThat(ModelSelection.select(registry, "deepseek", null, Settings.EMPTY, withKeys::contains).id())
                .isEqualTo("deepseek-v4-pro");
        assertThat(ModelSelection.select(registry, null, "claude-sonnet-5-5", Settings.EMPTY, p -> false).provider())
                .isEqualTo("anthropic");
        assertThat(ModelSelection.select(registry, null, null, Settings.EMPTY, p -> true).id())
                .isEqualTo("claude-opus-5-5");
    }

    @Test
    void settingsDefaultModelIsUsedOnlyWhenItsProviderHasAKey() throws Exception {
        ModelRegistry registry = ModelRegistry.builtIn();
        var settings = new Settings("deepseek", "deepseek-flash", null, null, null, null);

        assertThat(ModelSelection.select(registry, null, null, settings, p -> true).id())
                .isEqualTo("deepseek-flash");
        assertThat(ModelSelection.select(registry, null, null, settings, "anthropic"::equals).id())
                .isEqualTo("claude-opus-5-5");
        assertThat(ModelSelection.select(registry, null, "gpt-6.1-terra", settings, p -> true).id())
                .isEqualTo("gpt-6.1-terra");
    }

    @Test
    void settingsAndAuthFileChooseModelToolsThinkingAndKey() throws Exception {
        writeFile(home.resolve(".piji/settings.json"), """
                {"defaultProvider": "faux", "defaultModel": "faux-1", "defaultThinkingLevel": "high",
                 "defaultTools": ["read", "bash"]}""");
        writeFile(cwd.resolve(".piji/settings.json"), """
                {"defaultTools": ["-bash", "+write"]}""");
        writeFile(home.resolve(".piji/auth.json"), """
                {"faux": {"type": "api_key", "key": "stored-key"}}""");
        enqueue(FauxProvider.text("one"));
        enqueue(FauxProvider.text("two"));
        env = Map.of("FAUX_API_KEY", "env-key");

        assertThat(run("--mode", "json", "hi")).isZero();
        SystemMessage system = Transcripts.currentSystemMessage(requests.getFirst().messages()).orElseThrow();
        assertThat(system.toolsAdded()).extracting(Tool::name).containsExactly("read", "write");
        assertThat(apiKeys).containsExactly("stored-key");
        assertThat(thinkingLevels).containsExactly(ThinkingLevel.HIGH);

        assertThat(run("-p", "--api-key", "cli-key", "--thinking", "low", "hi")).isZero();
        assertThat(apiKeys).containsExactly("stored-key", "cli-key");
        assertThat(thinkingLevels).containsExactly(ThinkingLevel.HIGH, ThinkingLevel.LOW);
        assertThat(err()).isEmpty();
    }

    @Test
    void brokenSettingsWarnButBrokenAuthFileFails() throws Exception {
        writeFile(home.resolve(".piji/settings.json"), "{not json");
        writeFile(cwd.resolve(".piji/settings.json"), """
                {"defaultThinkingLevel": "huge"}""");
        enqueue(FauxProvider.text("ok"));

        assertThat(run("-p", "--model", "faux/faux-1", "hi")).isZero();
        assertThat(err()).contains("Warning: Ignoring " + home.resolve(".piji/settings.json"))
                .contains("Warning: Ignoring setting defaultThinkingLevel: unknown level huge");

        writeFile(home.resolve(".piji/auth.json"), """
                {"faux": {"type": "password"}}""");
        assertThat(run("-p", "--model", "faux/faux-1", "hi")).isEqualTo(1);
        assertThat(err()).contains("bad credential for provider \"faux\"");
    }

    @Test
    void unknownToolInSettingsIsAnError() throws Exception {
        writeFile(cwd.resolve(".piji/settings.json"), """
                {"defaultTools": ["read", "grep"]}""");

        assertThat(run("-p", "--model", "faux/faux-1", "hi")).isEqualTo(1);
        assertThat(err()).contains("Unknown tool in the defaultTools setting: grep");
    }

    @Test
    void contextFilesGoIntoTheSystemPromptUnlessDisabled() throws Exception {
        writeFile(home.resolve(".piji/AGENTS.md"), "Global rule.");
        writeFile(cwd.resolve("AGENTS.md"), "Project rule.");
        enqueue(FauxProvider.text("one"));
        enqueue(FauxProvider.text("two"));

        assertThat(run("-p", "--model", "faux/faux-1", "hi")).isZero();
        String prompt = Transcripts.systemText(
                Transcripts.currentSystemMessage(requests.get(0).messages()).orElseThrow());
        assertThat(prompt).contains("<project_instructions path=\"" + home.resolve(".piji/AGENTS.md")
                        + "\">\nGlobal rule.\n</project_instructions>")
                .contains("<project_instructions path=\"" + cwd.resolve("AGENTS.md") + "\">\nProject rule.");
        assertThat(prompt.indexOf("Global rule.")).isLessThan(prompt.indexOf("Project rule."));

        assertThat(run("-p", "-nc", "--model", "faux/faux-1", "hi")).isZero();
        String without = Transcripts.systemText(
                Transcripts.currentSystemMessage(requests.get(1).messages()).orElseThrow());
        assertThat(without).doesNotContain("Global rule.").doesNotContain("Project rule.");
    }

    @Test
    void httpProxySettingFillsUnsetProxyVariables() {
        Map<String, String> vars = Map.of("HTTPS_PROXY", "http://env:1", "OTHER", "x");
        UnaryOperator<@Nullable String> env = Cli.withProxy(vars::get, "http://setting:2");

        assertThat(env.apply("HTTP_PROXY")).isEqualTo("http://setting:2");
        assertThat(env.apply("HTTPS_PROXY")).isEqualTo("http://env:1");
        assertThat(env.apply("OTHER")).isEqualTo("x");
        assertThat(env.apply("NO_PROXY")).isNull();
        assertThat(Cli.withProxy(vars::get, null).apply("HTTP_PROXY")).isNull();
    }
}
