package com.goodspb.piji.cli;

import static org.assertj.core.api.Assertions.assertThat;

import com.goodspb.piji.ai.Api;
import com.goodspb.piji.ai.ApiProvider;
import com.goodspb.piji.ai.AssistantEventStream;
import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.Context;
import com.goodspb.piji.ai.ImageContent;
import com.goodspb.piji.ai.Message;
import com.goodspb.piji.ai.Model;
import com.goodspb.piji.ai.ModelRegistry;
import com.goodspb.piji.ai.PijiAi;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.StreamOptions;
import com.goodspb.piji.ai.SystemMessage;
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.ThinkingLevel;
import com.goodspb.piji.ai.Tool;
import com.goodspb.piji.ai.Transcripts;
import com.goodspb.piji.ai.UserMessage;
import com.goodspb.piji.ai.provider.FauxProvider;
import com.goodspb.piji.coding.Settings;
import com.goodspb.piji.coding.session.SessionContext;
import com.goodspb.piji.coding.session.SessionManager;
import com.goodspb.piji.session.compaction.CompactionSettings;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.UnaryOperator;
import org.jline.terminal.Attributes;
import org.jline.terminal.Terminal;
import org.jline.terminal.TerminalBuilder;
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
                ModelRegistry.empty().withModels(List.of(FauxProvider.SCRIPTED, FauxProvider.ECHO)),
                // A dumb terminal on the same streams stands in for the user's terminal.
                () -> TerminalBuilder.builder().system(false).type(Terminal.TYPE_DUMB).attributes(noEcho())
                        .streams(new ByteArrayInputStream(stdin.getBytes(StandardCharsets.UTF_8)), out).build(),
                (command, input) -> false,
                "Mac OS X");
        return new Cli(environment).run(args);
    }

    /** Without echo, so the dumb terminal does not copy the scripted input into the output. */
    private static Attributes noEcho() {
        var attributes = new Attributes();
        attributes.setLocalFlag(Attributes.LocalFlag.ECHO, false);
        return attributes;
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
        List<JsonNode> lines = out().lines().map(JSON::readTree).toList();
        JsonNode header = lines.getFirst();
        assertThat(header.get("type").asString()).isEqualTo("session");
        assertThat(header.get("version").asInt()).isEqualTo(3);
        assertThat(header.get("cwd").asString()).isEqualTo(cwd.toString());
        List<JsonNode> events = lines.subList(1, lines.size());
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
    void rpcModeReadsCommandsFromStdinAndFinishesTheRunAtEndOfInput() {
        enqueue(FauxProvider.text("hello"));
        stdin = "{\"id\":\"1\",\"type\":\"prompt\",\"message\":\"Say hello\"}\n";

        int code = run("--mode", "rpc", "--model", "faux/faux-1");

        assertThat(code).isZero();
        assertThat(err()).isEmpty();
        List<JsonNode> lines = out().lines().map(JSON::readTree).toList();
        assertThat(lines.getFirst().toString())
                .isEqualTo("{\"id\":\"1\",\"type\":\"response\",\"command\":\"prompt\",\"success\":true,"
                        + "\"data\":{\"disposition\":\"started\"}}");
        assertThat(lines.getLast().get("type").asString()).isEqualTo("agent_end");
        assertThat(lastUserText(requests.getFirst())).isEqualTo("Say hello");
    }

    @Test
    void rpcModeTakesNoPromptArguments() {
        int code = run("--mode", "rpc", "--model", "faux/faux-1", "Say hello");

        assertThat(code).isEqualTo(1);
        assertThat(err()).contains("--mode rpc takes prompts as commands on stdin, not as arguments");
        assertThat(out()).isEmpty();
    }

    @Test
    void compactionSettingsApplyAndJsonModeReportsCompactions() throws Exception {
        // Past 10 tokens the context is compacted, keeping only the newest one.
        writeFile(home.resolve(".piji/settings.json"), """
                {"compaction": {"reserveTokens": 127990, "keepRecentTokens": 1}}""");
        enqueue(FauxProvider.text("hello"));
        enqueue(FauxProvider.text("SUMMARY"));

        int code = run("--mode", "json", "--model", "faux/faux-1", "Say hello");

        assertThat(code).isZero();
        List<JsonNode> events = out().lines().map(JSON::readTree).toList();
        var types = events.stream().map(e -> e.get("type").asString()).toList();
        assertThat(types).endsWith("agent_end", "compaction_start", "compaction_end");
        assertThat(events.get(events.size() - 2).get("reason").asString()).isEqualTo("threshold");
        JsonNode end = events.getLast();
        assertThat(end.get("result").get("summary").asString()).startsWith("No prior history.");
        assertThat(end.get("result").get("summary").asString()).endsWith("SUMMARY");
        assertThat(end.get("result").get("tokensBefore").asLong()).isPositive();
        assertThat(end.get("aborted").asBoolean()).isFalse();
        assertThat(end.get("willRetry").asBoolean()).isFalse();
        assertThat(end.has("errorMessage")).isFalse();
    }

    @Test
    void versionComesFromTheResourceTheBuildFillsIn() {
        int code = run("--version");

        assertThat(code).isZero();
        assertThat(out()).matches("piji \\d+\\.\\d+\\.\\d+(-SNAPSHOT)?\n");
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

        assertThat(run("-p", "-r", "--model", "faux/faux-1", "hi")).isEqualTo(1);
        assertThat(err()).contains("--resume needs an interactive terminal");
    }

    @Test
    void helpAndVersion() {
        assertThat(run("--help")).isZero();
        assertThat(out()).contains("Usage: piji [options] [@file ...] [message ...]")
                .contains("--append-system-prompt", "--continue");

        assertThat(run("-v")).isZero();
        assertThat(out()).contains("piji ");
    }

    @Test
    void thinkingDefaultsToMediumForReasoningModels() {
        ModelRegistry registry = ModelRegistry.builtIn();

        assertThat(Cli.defaultThinking(registry.find("openai", "gpt-6.2-sol").orElseThrow()))
                .isEqualTo(ThinkingLevel.MEDIUM);
        assertThat(Cli.defaultThinking(registry.find("deepseek", "deepseek-v4-pro").orElseThrow()))
                .isEqualTo(ThinkingLevel.MEDIUM);
        assertThat(Cli.defaultThinking(FauxProvider.SCRIPTED)).isEqualTo(ThinkingLevel.MEDIUM);
    }

    @Test
    void defaultModelIsThePreferredModelOfTheFirstProviderWithAKey() throws Exception {
        ModelRegistry registry = ModelRegistry.builtIn();
        Set<String> withKeys = Set.of("openai", "deepseek");

        assertThat(ModelSelection.select(registry, null, null, Settings.EMPTY, withKeys::contains).id())
                .isEqualTo("gpt-6.2-sol");
        assertThat(ModelSelection.select(registry, "deepseek", null, Settings.EMPTY, withKeys::contains).id())
                .isEqualTo("deepseek-v4-pro");
        assertThat(ModelSelection.select(registry, "google", null, Settings.EMPTY, p -> true).id())
                .isEqualTo("gemini-4-argon");
        assertThat(ModelSelection.select(registry, null, "claude-sonnet-5-5", Settings.EMPTY, p -> false).provider())
                .isEqualTo("anthropic");
        assertThat(ModelSelection.select(registry, null, null, Settings.EMPTY, p -> true).id())
                .isEqualTo("claude-opus-5-5");
    }

    @Test
    void googleReadsGeminiApiKey() {
        assertThat(ModelSelection.hasEnvKey("google", name -> name.equals("GEMINI_API_KEY") ? "g" : null)).isTrue();
        assertThat(ModelSelection.hasEnvKey("google", name -> name.equals("GOOGLE_API_KEY") ? "g" : null)).isFalse();
    }

    @Test
    void settingsDefaultModelIsUsedOnlyWhenItsProviderHasAKey() throws Exception {
        ModelRegistry registry = ModelRegistry.builtIn();
        var settings = new Settings("deepseek", "deepseek-flash", null, null, null, null, CompactionSettings.DEFAULT,
                List.of(), List.of());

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
    void skillsGoIntoTheSystemPromptAndNoSkillsKeepsOnlyExplicitOnes() throws Exception {
        writeFile(cwd.resolve(".piji/skills/project-skill/SKILL.md"), """
                ---
                name: project-skill
                description: >
                  Project skill,
                  folded.
                metadata:
                  author: someone
                ---
                Body.""");
        writeFile(home.resolve(".piji/skills/broken/SKILL.md"), "---\ndescription: [oops\n---\n");
        writeFile(cwd.resolve("extra/SKILL.md"), "---\nname: extra\ndescription: Extra skill.\n---\n");
        enqueue(FauxProvider.text("one"));
        enqueue(FauxProvider.text("two"));

        assertThat(run("-p", "--skill", "extra", "--model", "faux/faux-1", "hi")).isZero();
        String prompt = Transcripts.systemText(
                Transcripts.currentSystemMessage(requests.get(0).messages()).orElseThrow());
        assertThat(prompt).contains("<name>extra</name>").contains("<name>project-skill</name>")
                .contains("<description>Project skill, folded.\n</description>")
                .contains("<location>" + cwd.resolve(".piji/skills/project-skill/SKILL.md") + "</location>");
        assertThat(prompt.indexOf("<name>extra</name>")).isLessThan(prompt.indexOf("<name>project-skill</name>"));
        assertThat(err()).contains("Warning: Skill " + home.resolve(".piji/skills/broken/SKILL.md")
                + ": expected ',' or ']', but got <stream end> at line 1");

        assertThat(run("-p", "-ns", "--skill", "extra", "--model", "faux/faux-1", "hi")).isZero();
        String without = Transcripts.systemText(
                Transcripts.currentSystemMessage(requests.get(1).messages()).orElseThrow());
        assertThat(without).contains("<name>extra</name>").doesNotContain("project-skill");
    }

    @Test
    void promptsExpandInPrintModeAndNoPromptsKeepsOnlyExplicitOnes() throws Exception {
        writeFile(cwd.resolve(".piji/prompts/review.md"), """
                ---
                description: Review the code
                argument-hint: "[focus]"
                ---
                Review the code. Focus: ${1:-bugs}.""");
        writeFile(home.resolve(".piji/prompts/broken.md"), "---\ndescription: [oops\n---\n");
        writeFile(cwd.resolve("extra/fix.md"), "Fix $@ now.");
        enqueue(FauxProvider.text("one"));
        enqueue(FauxProvider.text("two"));
        enqueue(FauxProvider.text("three"));

        assertThat(run("-p", "--prompt", "extra/fix.md", "--model", "faux/faux-1", "/review \"error handling\""))
                .isZero();
        assertThat(run("-p", "--prompt", "extra", "--model", "faux/faux-1", "/fix the \"login bug\""))
                .isZero();
        assertThat(run("-p", "-np", "--model", "faux/faux-1", "/review")).isZero();

        assertThat(lastUserText(0)).isEqualTo("Review the code. Focus: error handling.");
        assertThat(lastUserText(1)).isEqualTo("Fix the login bug now.");
        assertThat(lastUserText(2)).isEqualTo("/review");
        assertThat(Transcripts.systemText(Transcripts.currentSystemMessage(requests.get(0).messages()).orElseThrow()))
                .doesNotContain("Review the code");
        assertThat(err()).contains("Warning: Prompt " + home.resolve(".piji/prompts/broken.md")
                + ": expected ',' or ']', but got <stream end> at line 1");
    }

    @Test
    @Timeout(60)
    void extensionJarsLoadFromTheProjectAndMinusEUnlessDiscoveryIsOff() throws Exception {
        TestJars.greeter(home, cwd.resolve(".piji/extensions/greeter.jar"));
        Path explicit = Files.copy(cwd.resolve(".piji/extensions/greeter.jar"), home.resolve("greeter.jar"));
        writeFile(home.resolve(".piji/settings.json"), "{\"extensions\": [\"missing.jar\"]}");
        enqueue(FauxProvider.text("model answer"));

        assertThat(run("-p", "--model", "faux/faux-1", "/hello there")).isZero();
        String first = err();
        err.reset();
        assertThat(run("-p", "-ne", "--model", "faux/faux-1", "/hello there")).isZero();
        String second = err();
        err.reset();
        assertThat(run("-p", "-ne", "-e", explicit.toString(), "--model", "faux/faux-1", "/hello again")).isZero();

        assertThat(first).contains("hello there")
                .contains("Warning: Extension path not found: " + home.resolve(".piji/missing.jar"));
        assertThat(second).doesNotContain("hello").doesNotContain("missing.jar");
        assertThat(lastUserText(0)).isEqualTo("/hello there");
        assertThat(requests).hasSize(1);
        assertThat(err()).contains("hello again");
    }

    /** A process extension in plain Java: a command /ping that notifies "pong" and its working directory. */
    private static final String PING = """
            import java.io.BufferedReader;
            import java.io.InputStreamReader;
            import java.nio.file.Path;
            import java.util.regex.Matcher;
            import java.util.regex.Pattern;

            public class Ping {
                public static void main(String[] args) throws Exception {
                    var in = new BufferedReader(new InputStreamReader(System.in));
                    Pattern id = Pattern.compile("\\"id\\":(\\\\d+)");
                    String line;
                    while ((line = in.readLine()) != null) {
                        Matcher match = id.matcher(line);
                        if (!match.find()) {
                            continue;
                        }
                        String request = match.group(1);
                        if (line.contains("\\"method\\":\\"initialize\\"")) {
                            send(request, "{\\"commands\\":[{\\"name\\":\\"ping\\",\\"description\\":\\"Ping\\"}]}");
                        } else if (line.contains("\\"method\\":\\"command/run\\"")) {
                            String dir = Path.of("").toAbsolutePath().getFileName().toString();
                            System.out.println("{\\"jsonrpc\\":\\"2.0\\",\\"id\\":1000,\\"method\\":\\"notify\\","
                                    + "\\"params\\":{\\"message\\":\\"pong in " + dir + "\\"}}");
                            System.out.flush();
                            in.readLine();
                            send(request, "null");
                        }
                    }
                }

                static void send(String id, String result) {
                    System.out.println("{\\"jsonrpc\\":\\"2.0\\",\\"id\\":" + id + ",\\"result\\":" + result + "}");
                    System.out.flush();
                }
            }
            """;

    @Test
    @Timeout(60)
    void extensionProcessesStartFromTheSettingsInTheirDirectoryUnlessDiscoveryIsOff() throws Exception {
        writeFile(cwd.resolve(".piji/Ping.java"), PING);
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        writeFile(cwd.resolve(".piji/settings.json"),
                "{\"extensions\": [{\"command\": [\"" + java.replace("\\", "\\\\") + "\", \"Ping.java\"]}]}");
        enqueue(FauxProvider.text("model answer"));

        assertThat(run("-p", "--model", "faux/faux-1", "/ping")).isZero();
        String first = err();
        err.reset();
        assertThat(run("-p", "-ne", "--model", "faux/faux-1", "/ping")).isZero();

        assertThat(first).contains("pong in .piji");
        assertThat(err()).doesNotContain("pong");
        assertThat(requests).hasSize(1);
        assertThat(lastUserText(0)).isEqualTo("/ping");
    }

    private String lastUserText(int request) {
        Message last = requests.get(request).messages().getLast();
        return last instanceof UserMessage user && user.content().getFirst() instanceof TextContent text
                ? text.text() : "";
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

    @Test
    void sessionsAreSavedAndContinueRestoresTheModelAndThinkingLevel() throws Exception {
        env = Map.of("FAUX_API_KEY", "key");
        assertThat(run("-p", "--model", "faux/echo", "--thinking", "high", "first")).isZero();
        Path sessions = home.resolve(".piji/sessions")
                .resolve("--" + cwd.toString().replaceFirst("^/", "").replaceAll("[/\\\\:]", "-") + "--");
        List<Path> files = sessionFiles(sessions);
        assertThat(files).hasSize(1);

        assertThat(run("-c", "-p", "second")).isZero();
        assertThat(out()).isEqualTo("first\nsecond\n");
        assertThat(thinkingLevels).containsExactly(ThinkingLevel.HIGH, ThinkingLevel.HIGH);
        assertThat(sessionFiles(sessions)).isEqualTo(files);
        SessionManager saved = SessionManager.open(files.getFirst(), cwd, sessions);
        assertThat(saved.buildContext().messages()).hasSize(5);

        String prefix = saved.sessionId().substring(0, 8);
        assertThat(run("--session", prefix, "-p", "--thinking", "low", "third")).isZero();
        assertThat(SessionManager.open(files.getFirst(), cwd, sessions).buildContext().thinkingLevel())
                .isEqualTo(ThinkingLevel.LOW);

        assertThat(run("--no-session", "-p", "--model", "faux/echo", "fourth")).isZero();
        assertThat(sessionFiles(sessions)).isEqualTo(files);
        assertThat(err()).isEmpty();
    }

    @Test
    void sessionFlagTakesAPathAndUnknownSessionsAreErrors() throws Exception {
        env = Map.of("FAUX_API_KEY", "key");
        Path file = cwd.resolve("chat.jsonl");
        assertThat(run("--session", "chat.jsonl", "-p", "--model", "faux/echo", "hello")).isZero();
        assertThat(file).exists();
        assertThat(SessionManager.open(file, cwd, cwd).buildContext().model())
                .isEqualTo(new SessionContext.ModelRef("faux", "echo"));

        assertThat(run("--session", "nope", "-p", "x")).isEqualTo(Cli.EXIT_ERROR);
        assertThat(err()).isEqualTo("Error: No session found matching 'nope'\n");
    }

    @Test
    void fileArgumentsJoinTheFirstPrompt() throws Exception {
        writeFile(cwd.resolve("notes.txt"), "\uFEFFhello world");
        byte[] png = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n', 0, 0};
        Files.write(cwd.resolve("pic.png"), png);
        Files.createFile(cwd.resolve("empty.txt"));
        enqueue(FauxProvider.text("ok"));

        assertThat(run("-p", "--model", "faux/faux-1", "@notes.txt", "@pic.png", "@empty.txt", "Describe")).isZero();

        UserMessage user = (UserMessage) requests.getFirst().messages().stream()
                .filter(UserMessage.class::isInstance).toList().getLast();
        assertThat(((TextContent) user.content().getFirst()).text()).isEqualTo(
                "<file name=\"" + cwd.resolve("notes.txt") + "\">\nhello world\n</file>\n"
                        + "<file name=\"" + cwd.resolve("pic.png") + "\"></file>\nDescribe");
        assertThat(user.content().get(1)).isEqualTo(
                new ImageContent("image/png", Base64.getEncoder().encodeToString(png)));

        assertThat(run("-p", "--model", "faux/faux-1", "@missing.txt", "x")).isEqualTo(Cli.EXIT_ERROR);
        assertThat(err()).isEqualTo("Error: File not found: " + cwd.resolve("missing.txt") + "\n");
    }

    @Test
    void atArgumentsAreNotExpandedAsArgumentFiles() throws Exception {
        // picocli resolves argument files against the process directory, so use an absolute path.
        Path file = cwd.resolve("two-words.txt");
        writeFile(file, "hello world");

        CliArgs args = CliArgs.parse("@" + file, "question");

        assertThat(args.fileArgs()).containsExactly(file.toString());
        assertThat(args.messages()).containsExactly("question");
    }

    @Test
    void listModelsShowsModelsWithCredentialsAndSearches() {
        assertThat(run("--list-models")).isZero();
        assertThat(out()).isEqualTo(ModelSelection.NO_MODELS + "\n");

        out.reset();
        env = Map.of("FAUX_API_KEY", "key");
        assertThat(run("--list-models")).isZero();
        assertThat(out()).startsWith("provider  model   context  max-out  thinking  images\n")
                .contains("faux      echo    ", "faux      faux-1  ");

        out.reset();
        assertThat(run("--list-models", "echo")).isZero();
        assertThat(out().lines().toList()).hasSize(2).last().asString().startsWith("faux      echo");
        assertThat(cwd.resolve("../.piji")).doesNotExist();
        assertThat(home.resolve(".piji/sessions")).doesNotExist();
    }

    private static List<Path> sessionFiles(Path dir) throws Exception {
        try (var stream = Files.list(dir)) {
            return stream.sorted().toList();
        }
    }
}
