package com.goodspb.piji.coding;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.goodspb.piji.agent.AgentMessage;
import com.goodspb.piji.agent.QueuedMessages;
import com.goodspb.piji.ai.Api;
import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.Context;
import com.goodspb.piji.ai.InputType;
import com.goodspb.piji.ai.Message;
import com.goodspb.piji.ai.Model;
import com.goodspb.piji.ai.ModelCost;
import com.goodspb.piji.ai.PijiAi;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.SystemMessage;
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.ThinkingLevel;
import com.goodspb.piji.ai.Tool;
import com.goodspb.piji.ai.Transcripts;
import com.goodspb.piji.ai.UserMessage;
import com.goodspb.piji.ai.provider.FauxProvider;
import com.goodspb.piji.coding.session.MessageJson;
import com.goodspb.piji.coding.session.SessionContext;
import com.goodspb.piji.coding.session.SessionEntry;
import com.goodspb.piji.coding.session.SessionException;
import com.goodspb.piji.coding.session.SessionManager;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import com.goodspb.piji.coding.resources.Prompt;
import com.goodspb.piji.coding.resources.ResourceSource;
import com.goodspb.piji.coding.resources.Skill;
import com.goodspb.piji.coding.resources.SkillInvocation;
import com.goodspb.piji.session.SessionMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

@Timeout(10)
class AgentSessionTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @TempDir
    Path dir;

    /** A faux model without reasoning. */
    private static final Model PLAIN = new Model("plain", "Plain", FauxProvider.PROVIDER, Api.FAUX,
            "http://localhost:0", false, Set.of(InputType.TEXT), 128_000, 1_000, ModelCost.FREE, Map.of());

    private final FauxProvider faux = new FauxProvider();
    private final List<Context> requests = new CopyOnWriteArrayList<>();

    private AgentSession session() {
        return AgentSession.create(SessionOptions.builder(FauxProvider.SCRIPTED)
                .ai(PijiAi.builder().provider(faux).build())
                .cwd(dir)
                .build());
    }

    private void enqueue(AssistantMessage reply) {
        faux.enqueue((context, model) -> {
            requests.add(context);
            return reply;
        });
    }

    private static List<SystemMessage> systemMessages(List<AgentMessage> messages) {
        return AgentMessage.llmMessages(messages).stream()
                .filter(SystemMessage.class::isInstance)
                .map(SystemMessage.class::cast)
                .toList();
    }

    @Test
    void skillCommandsAreExpandedInPromptsAndQueuedMessages() throws Exception {
        Path file = dir.resolve(".piji/skills/haiku/SKILL.md");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "---\nname: haiku\ndescription: Write a haiku.\n---\nThree lines.\n");
        var skill = new Skill("haiku", "Write a haiku.", file, file.getParent(), ResourceSource.PROJECT, false);
        var session = AgentSession.create(SessionOptions.builder(FauxProvider.SCRIPTED)
                .ai(PijiAi.builder().provider(faux).build())
                .cwd(dir)
                .skills(List.of(skill))
                .build());
        faux.enqueue((context, model) -> {
            requests.add(context);
            session.followUp("/skill:haiku again");
            return FauxProvider.text("one");
        });
        enqueue(FauxProvider.text("two"));

        session.prompt("/skill:haiku about Java").join();

        assertThat(session.skills()).containsExactly(skill);
        assertThat(session.systemPrompt()).contains("<name>haiku</name>");
        List<String> users = AgentMessage.llmMessages(session.state().messages()).stream()
                .filter(UserMessage.class::isInstance)
                .map(m -> ((TextContent) ((UserMessage) m).content().getFirst()).text())
                .toList();
        assertThat(users).hasSize(2);
        assertThat(SkillInvocation.parse(users.get(0))).get().extracting(SkillInvocation::userMessage)
                .isEqualTo("about Java");
        assertThat(users.get(0)).contains("Three lines.");
        assertThat(SkillInvocation.parse(users.get(1))).get().extracting(SkillInvocation::userMessage)
                .isEqualTo("again");

        Files.delete(file);
        assertThat(session.prompt("/skill:haiku")).failsWithin(java.time.Duration.ofSeconds(5))
                .withThrowableThat().withMessageContaining("Could not read skill " + file);
        assertThat(requests).hasSize(2);
    }

    @Test
    void promptCommandsAreExpandedButNotShownToTheModel() {
        var review = new Prompt("review", "Review", "[focus]", "Review the code. Focus: ${1:-bugs}.",
                dir.resolve("review.md"), ResourceSource.PROJECT);
        var session = AgentSession.create(SessionOptions.builder(FauxProvider.SCRIPTED)
                .ai(PijiAi.builder().provider(faux).build())
                .cwd(dir)
                .prompts(List.of(review))
                .build());
        faux.enqueue((context, model) -> {
            requests.add(context);
            session.steer("/review \"error handling\"");
            return FauxProvider.reply(StopReason.TOOL_USE, FauxProvider.toolCall("read",
                    JSON.createObjectNode().put("path", "missing.txt")));
        });
        enqueue(FauxProvider.text("done"));

        session.prompt("/review").join();

        assertThat(session.prompts()).containsExactly(review);
        assertThat(session.systemPrompt()).doesNotContain("review");
        List<String> users = AgentMessage.llmMessages(session.state().messages()).stream()
                .filter(UserMessage.class::isInstance)
                .map(m -> ((TextContent) ((UserMessage) m).content().getFirst()).text())
                .toList();
        assertThat(users).containsExactly("Review the code. Focus: bugs.", "Review the code. Focus: error handling.");
    }

    @Test
    void transcriptStartsWithEverySectionAndTheDefaultTools() {
        var session = session();

        var head = systemMessages(session.state().messages());

        assertThat(head).hasSize(1);
        assertThat(head.getFirst().sections().keySet()).containsExactly("preamble", "tools", "rules", "model", "cwd");
        assertThat(head.getFirst().toolsAdded()).extracting(Tool::name).containsExactly("read", "bash", "edit", "write");
        assertThat(session.systemPrompt())
                .startsWith(SystemPrompt.PREAMBLE)
                .endsWith("<cwd>\n" + dir.toString().replace('\\', '/') + "\n</cwd>");
    }

    @Test
    void runsToolsInTheWorkingDirectoryAndSendsThePrompt() throws Exception {
        var args = JSON.createObjectNode().put("path", "hello.txt").put("content", "hi");
        enqueue(FauxProvider.reply(StopReason.TOOL_USE, FauxProvider.toolCall("write", args)));
        enqueue(FauxProvider.text("Done."));
        var session = session();

        session.prompt("Create hello.txt").join();

        assertThat(Files.readString(dir.resolve("hello.txt"))).isEqualTo("hi");
        List<Message> first = Transcripts.collapse(requests.getFirst()).messages();
        assertThat(first.getFirst()).isInstanceOf(SystemMessage.class);
        assertThat(Transcripts.systemText((SystemMessage) first.getFirst())).isEqualTo(session.systemPrompt());
        assertThat(first.get(1)).isInstanceOf(UserMessage.class);
        // An unchanged prompt adds no system message.
        assertThat(systemMessages(session.state().messages())).hasSize(1);
    }

    @Test
    void switchingModelsAppendsOnlyTheModelSection() {
        enqueue(FauxProvider.text("one"));
        enqueue(FauxProvider.text("two"));
        var session = session();
        session.prompt("first").join();

        session.setModel(FauxProvider.ECHO);
        session.prompt("second").join();

        var systems = systemMessages(session.state().messages());
        assertThat(systems).hasSize(2);
        assertThat(systems.get(1).sections())
                .containsOnlyKeys("model")
                .containsValue("<model>\nYou are powered by the model Faux (echo) (id: echo, provider: faux).\n</model>");
        assertThat(systems.get(1).toolsAdded()).isEmpty();
        assertThat(session.systemPrompt()).contains("Faux (echo)").doesNotContain("Faux (scripted)");
    }

    @Test
    void customPromptReplacesThePreambleAndListsNoTools() {
        var session = AgentSession.create(SessionOptions.builder(FauxProvider.SCRIPTED)
                .ai(PijiAi.builder().provider(faux).build())
                .cwd(dir)
                .customPrompt("You review code.")
                .appendSystemPrompt("Reply in English.")
                .build());

        assertThat(session.systemPrompt())
                .startsWith("You review code.\n\n<addendum>\nReply in English.\n</addendum>")
                .doesNotContain("<tools>");
        // The tools are still declared.
        assertThat(session.state().tools()).hasSize(4);
    }

    @Test
    void messagesAreRecordedAndAResumedSessionContinuesTheTranscript() throws Exception {
        enqueue(FauxProvider.text("hello"));
        enqueue(FauxProvider.text("again"));
        Path sessions = dir.resolve("sessions");
        var first = AgentSession.create(options().sessionManager(SessionManager.create(dir, sessions)).build());
        first.prompt("hi").join();
        Path file = first.sessionManager().sessionFile();

        List<SessionEntry> recorded = SessionManager.open(file, dir, sessions).entries();
        assertThat(recorded).extracting(entry -> entry.getClass().getSimpleName()).containsExactly(
                "ModelChangeEntry", "ThinkingLevelChangeEntry", "MessageEntry", "MessageEntry", "MessageEntry");
        // The file keeps millisecond timestamps, as Pi does, so compare what was written.
        assertThat(recorded.subList(2, 5)).extracting(entry -> json(((SessionEntry.MessageEntry) entry).message()))
                .isEqualTo(json(first.state().messages()));

        var resumed = AgentSession.create(options().thinking(ThinkingLevel.HIGH)
                .sessionManager(SessionManager.open(file, dir, sessions)).build());
        assertThat(json(resumed.state().messages())).isEqualTo(json(first.state().messages()));
        resumed.prompt("more").join();

        List<Message> sent = requests.get(1).messages();
        assertThat(sent).filteredOn(UserMessage.class::isInstance).hasSize(2);
        assertThat(systemMessages(resumed.state().messages())).hasSize(1);
        SessionContext context = SessionManager.open(file, dir, sessions).buildContext();
        assertThat(context.thinkingLevel()).isEqualTo(ThinkingLevel.HIGH);
        assertThat(json(context.messages())).isEqualTo(json(resumed.state().messages()));
    }

    @Test
    void modelAndThinkingChangesAreRecordedOnlyWhenTheyChange() {
        var session = session();
        SessionManager sessions = session.sessionManager();
        int before = sessions.entries().size();

        session.setThinkingLevel(ThinkingLevel.OFF);
        session.setModel(FauxProvider.SCRIPTED);
        assertThat(sessions.entries()).hasSize(before);

        session.setThinkingLevel(ThinkingLevel.LOW);
        session.setModel(FauxProvider.ECHO);
        SessionContext context = sessions.buildContext();
        assertThat(sessions.entries()).hasSize(before + 2);
        assertThat(context.thinkingLevel()).isEqualTo(ThinkingLevel.LOW);
        assertThat(context.model()).isEqualTo(new SessionContext.ModelRef("faux", "echo"));
    }

    @Test
    void thinkingCyclesThroughTheModelsLevelsAndIsClampedForAModelWithoutReasoning() {
        var session = session();
        session.setThinkingLevel(ThinkingLevel.HIGH);

        assertThat(session.cycleThinkingLevel()).contains(ThinkingLevel.OFF);
        assertThat(session.cycleThinkingLevel()).contains(ThinkingLevel.MINIMAL);
        assertThat(session.setThinkingLevel(ThinkingLevel.XHIGH)).isEqualTo(ThinkingLevel.HIGH);

        session.setModel(PLAIN);
        assertThat(session.state().thinking()).isEqualTo(ThinkingLevel.OFF);
        assertThat(session.thinkingLevels()).containsExactly(ThinkingLevel.OFF);
        assertThat(session.cycleThinkingLevel()).isEmpty();
        assertThat(session.sessionManager().buildContext().thinkingLevel()).isEqualTo(ThinkingLevel.OFF);
    }

    @Test
    void aLevelTheModelCannotUseIsClampedWhenTheSessionStarts() {
        var session = AgentSession.create(SessionOptions.builder(PLAIN).thinking(ThinkingLevel.HIGH)
                .ai(PijiAi.builder().provider(faux).build()).cwd(dir).build());

        assertThat(session.state().thinking()).isEqualTo(ThinkingLevel.OFF);
        assertThat(session.sessionManager().buildContext().thinkingLevel()).isEqualTo(ThinkingLevel.OFF);
    }

    @Test
    void clearingTheQueueReturnsTheQueuedMessages() {
        var session = session();
        session.steer("now");
        session.followUp("later");

        QueuedMessages dropped = session.clearQueue();

        assertThat(dropped.steering()).hasSize(1);
        assertThat(dropped.followUps()).hasSize(1);
        assertThat(session.clearQueue().isEmpty()).isTrue();
    }

    @Test
    void navigatingToAUserMessageMovesBeforeItAndReturnsItsText() {
        enqueue(FauxProvider.text("one"));
        enqueue(FauxProvider.text("two"));
        enqueue(FauxProvider.text("three"));
        var session = session();
        session.prompt("first").join();
        session.prompt("second").join();
        var forks = session.userMessagesForForking();
        assertThat(forks).extracting(AgentSession.ForkMessage::text).containsExactly("first", "second");

        var navigation = session.navigateTree(forks.get(1).entryId());

        assertThat(navigation).isEqualTo(new AgentSession.TreeNavigation(true, "second"));
        assertThat(texts(session.state().messages())).containsExactly("first", "one");
        assertThat(session.lastAssistantText()).contains("one");
        // The next prompt continues the new branch; the old one stays in the session.
        session.prompt("again").join();
        assertThat(texts(session.state().messages())).containsExactly("first", "one", "again", "three");
        assertThat(session.userMessagesForForking()).extracting(AgentSession.ForkMessage::text)
                .containsExactly("first", "second", "again");
    }

    @Test
    void navigatingToTheLeafIsANoOpAndToAnotherEntryMakesItTheLeaf() {
        enqueue(FauxProvider.text("one"));
        enqueue(FauxProvider.text("two"));
        var session = session();
        session.prompt("first").join();
        String firstReply = session.sessionManager().leafId();
        session.prompt("second").join();
        String leaf = session.sessionManager().leafId();

        assertThat(session.navigateTree(leaf)).isEqualTo(new AgentSession.TreeNavigation(false, null));
        assertThat(session.navigateTree(firstReply)).isEqualTo(new AgentSession.TreeNavigation(true, null));
        assertThat(session.sessionManager().leafId()).isEqualTo(firstReply);
        assertThat(texts(session.state().messages())).containsExactly("first", "one");
        assertThatThrownBy(() -> session.navigateTree("missing")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void lastAssistantTextSkipsRepliesThatEndedWithoutText() {
        enqueue(FauxProvider.text("answer"));
        var session = session();
        assertThat(session.lastAssistantText()).isEmpty();
        session.prompt("question").join();
        enqueue(FauxProvider.reply(StopReason.ERROR));
        session.prompt("again").join();

        assertThat(session.lastAssistantText()).contains("answer");
    }

    private static List<String> texts(List<AgentMessage> messages) {
        return AgentMessage.llmMessages(messages).stream()
                .flatMap(message -> switch (message) {
                    case UserMessage user -> user.content().stream();
                    case AssistantMessage assistant -> assistant.content().stream();
                    default -> java.util.stream.Stream.empty();
                })
                .filter(TextContent.class::isInstance)
                .map(c -> ((TextContent) c).text())
                .toList();
    }

    @Test
    void aCompactedSessionSendsTheSummaryAsAUserMessage() {
        enqueue(FauxProvider.text("ok"));
        var sessions = SessionManager.inMemory(dir);
        sessions.appendMessage(AgentMessage.of(UserMessage.of("old question")));
        String kept = sessions.appendMessage(AgentMessage.of(UserMessage.of("kept question")));
        sessions.appendCompaction("we fixed the bug", kept, 100, null);
        var session = AgentSession.create(options().sessionManager(sessions).build());

        session.prompt("next").join();

        List<String> texts = requests.getFirst().messages().stream()
                .filter(UserMessage.class::isInstance)
                .map(message -> ((TextContent) ((UserMessage) message).content().getFirst()).text())
                .toList();
        assertThat(texts).containsExactly(
                SessionMessage.COMPACTION_SUMMARY_PREFIX + "we fixed the bug" + SessionMessage.COMPACTION_SUMMARY_SUFFIX,
                "kept question", "next");
    }

    @Test
    void aSessionFileThatCannotBeWrittenFailsTheRun() throws Exception {
        enqueue(FauxProvider.text("never sent"));
        Path blocked = Files.writeString(dir.resolve("not-a-directory"), "");
        var session = AgentSession.create(options().sessionManager(SessionManager.create(dir, blocked)).build());

        var run = session.prompt("hi");
        session.waitForIdle();

        assertThat(run).failsWithin(1, TimeUnit.SECONDS).withThrowableThat()
                .havingCause().isInstanceOf(SessionException.class).withMessageStartingWith("Failed to write");
        assertThat(requests).isEmpty();
        assertThat(session.state().isStreaming()).isFalse();
    }

    private static List<String> json(List<AgentMessage> messages) {
        return messages.stream().map(AgentSessionTest::json).toList();
    }

    private static String json(AgentMessage message) {
        return MessageJson.encode(message).toString();
    }

    private SessionOptions.Builder options() {
        return SessionOptions.builder(FauxProvider.SCRIPTED)
                .ai(PijiAi.builder().provider(faux).build())
                .cwd(dir);
    }
}
