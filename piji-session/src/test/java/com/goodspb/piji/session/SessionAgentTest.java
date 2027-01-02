package com.goodspb.piji.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.goodspb.piji.agent.AgentMessage;
import com.goodspb.piji.agent.AgentOptions;
import com.goodspb.piji.agent.AgentTool;
import com.goodspb.piji.agent.AppMessage;
import com.goodspb.piji.agent.LlmMessage;
import com.goodspb.piji.agent.ToolContext;
import com.goodspb.piji.agent.ToolResult;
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
import com.goodspb.piji.ai.schema.Schema;
import com.goodspb.piji.session.CompactionEvent.Reason;
import com.goodspb.piji.session.SessionMessage.CustomMessage;
import com.goodspb.piji.session.compaction.CompactionDetails;
import com.goodspb.piji.session.compaction.CompactionException;
import com.goodspb.piji.session.compaction.CompactionPrompts;
import com.goodspb.piji.session.compaction.CompactionSettings;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

class SessionAgentTest {

    /** Compacts past 3000 tokens: a 4000-token window with 1000 reserved. */
    private static final Model SMALL = new Model("small", "Small", FauxProvider.PROVIDER, Api.FAUX,
            "http://localhost:0", false, Set.of(InputType.TEXT), 4000, 1000, ModelCost.FREE, Map.of());
    private static final CompactionSettings SETTINGS = new CompactionSettings(true, 1000, 50);

    /** A store that keeps JSON text, as a database would, and can be told to fail. */
    private static final class JsonStore implements SessionStore {

        private final Map<String, List<String>> rows = new HashMap<>();
        private int failures;

        @Override
        public synchronized List<SessionEntry> load(String sessionId) {
            return rows.getOrDefault(sessionId, List.of()).stream().map(SessionEntryCodec.DEFAULT::read).toList();
        }

        @Override
        public synchronized void append(String sessionId, int position, List<SessionEntry> entries) {
            if (failures > 0) {
                failures--;
                throw new SessionException("database is down");
            }
            List<String> session = rows.computeIfAbsent(sessionId, id -> new ArrayList<>());
            if (session.size() != position) {
                throw new SessionException("Session " + sessionId + " was changed by another writer");
            }
            entries.forEach(entry -> session.add(SessionEntryCodec.DEFAULT.write(entry)));
        }

        synchronized void failNext(int count) {
            failures = count;
        }
    }

    /** A tool that runs a hook. */
    private record HookTool(String name, Runnable hook) implements AgentTool {
        @Override
        public String label() {
            return name;
        }

        @Override
        public String description() {
            return "Does " + name + ".";
        }

        @Override
        public JsonNode parameters() {
            return Schema.object().build();
        }

        @Override
        public ToolResult execute(String toolCallId, JsonNode args, ToolContext ctx) {
            hook.run();
            return ToolResult.text("done");
        }
    }

    private final JsonStore store = new JsonStore();
    private final FauxProvider faux = new FauxProvider();
    private final List<Context> requests = new CopyOnWriteArrayList<>();
    private final List<CompactionEvent> events = new CopyOnWriteArrayList<>();

    private AgentOptions.Builder agent(String prompt) {
        return AgentOptions.builder(SMALL).ai(PijiAi.builder().provider(faux).build()).systemPrompt(prompt);
    }

    private SessionAgent open(AgentOptions agent, Consumer<SessionAgentOptions.Builder> change) {
        var options = SessionAgentOptions.builder(agent, Session.open(store, "chat")).compaction(SETTINGS);
        change.accept(options);
        var result = SessionAgent.create(options.build());
        result.subscribeCompaction(events::add);
        return result;
    }

    private SessionAgent open() {
        return open(agent("You help.").build(), options -> { });
    }

    private void reply(AssistantMessage message) {
        faux.enqueue((context, model) -> {
            requests.add(context);
            return message;
        });
    }

    private void reply(String text) {
        reply(FauxProvider.text(text));
    }

    private static String tokens(int count) {
        return "t".repeat(count * 4);
    }

    private static String textOf(Message message) {
        return switch (message) {
            case UserMessage user -> ((TextContent) user.content().getFirst()).text();
            case AssistantMessage assistant -> assistant.text();
            default -> "";
        };
    }

    private static List<String> conversation(Context request) {
        return request.messages().stream().filter(m -> !(m instanceof SystemMessage))
                .map(SessionAgentTest::textOf).toList();
    }

    private static CustomMessage note(String text) {
        return new CustomMessage("note", List.of(new TextContent(text)), true, null,
                Instant.ofEpochMilli(1_700_000_000_000L));
    }

    /** The agent's context is what another process would read; JSON keeps milliseconds only. */
    private void assertSameAsStored(SessionAgent agent) {
        assertSame(agent.state().messages(), Session.open(store, "chat").buildContext().messages());
    }

    private static void assertSame(List<?> actual, List<?> expected) {
        assertThat(actual).usingRecursiveComparison()
                .withEqualsForType((a, b) -> a.toEpochMilli() == b.toEpochMilli(), Instant.class)
                .withEqualsForType(Object::equals, ObjectNode.class)
                .isEqualTo(expected);
    }

    @Test
    void continuesAConversationFromTheStore() {
        var first = open();
        reply("Hello Ann");
        first.prompt("I am Ann").join();

        var second = open();
        reply("You are Ann");
        second.prompt("Who am I?").join();

        assertThat(conversation(requests.getLast())).containsExactly("I am Ann", "Hello Ann", "Who am I?");
        // The prompt did not change, so nothing is sent again.
        assertThat(requests.getLast().messages()).filteredOn(SystemMessage.class::isInstance).hasSize(1);
        assertThat(second.systemPrompt()).isEqualTo("You help.");
        assertThat(second.lastAssistantText()).contains("You are Ann");
        assertSameAsStored(second);
    }

    @Test
    void sendsOnlyWhatChangedInThePromptAndTheTools() {
        PromptSections before = model -> sections("role", "You help.", "customer", "<customer>Ann</customer>");
        PromptSections after = model -> sections("role", "You help.", "customer", "<customer>Bob</customer>");
        var first = open(agent(null).tools(List.of(new HookTool("orders", () -> { }))).build(),
                options -> options.prompt(before));
        reply("one");
        first.prompt("hi").join();

        var second = open(agent(null).tools(List.of(new HookTool("refunds", () -> { }))).build(),
                options -> options.prompt(after));
        reply("two");
        second.prompt("again").join();

        List<SystemMessage> system = requests.getLast().messages().stream()
                .filter(SystemMessage.class::isInstance).map(SystemMessage.class::cast).toList();
        assertThat(system.getFirst().sections()).containsOnlyKeys("role", "customer");
        assertThat(system.get(1).sections()).containsOnlyKeys("customer")
                .containsEntry("customer", "<customer>Bob</customer>");
        assertThat(Transcripts.currentTools(requests.getLast().messages())).extracting(Tool::name)
                .containsExactly("refunds");
        assertSameAsStored(second);
    }

    private static LinkedHashMap<String, String> sections(String... keysAndTexts) {
        var sections = new LinkedHashMap<String, String>();
        for (int i = 0; i < keysAndTexts.length; i += 2) {
            sections.put(keysAndTexts[i], keysAndTexts[i + 1]);
        }
        return sections;
    }

    @Test
    void worksWithoutAPromptAndTools() {
        var agent = open(agent(null).build(), options -> { });
        assertThat(agent.state().messages()).isEmpty();
        reply("hello");
        agent.prompt("hi").join();

        assertThat(requests.getFirst().messages()).hasSize(1);
        assertSameAsStored(agent);
    }

    @Test
    void aLongConversationIsCompactedAndContinuesFromItsSummary() {
        var agent = open();
        reply("first");
        agent.prompt(tokens(1200)).join();
        reply("second");
        reply("SUMMARY");
        agent.prompt(tokens(2000)).join();

        assertThat(events).hasSize(2).first().isEqualTo(new CompactionEvent.Start(Reason.THRESHOLD));
        assertSameAsStored(agent);

        // The builder makes the model see the summary although the agent's converter knows nothing of it.
        var reopened = open();
        reply("third");
        reopened.prompt("go on").join();
        assertThat(conversation(requests.getLast())).first().asString()
                .startsWith(SessionMessage.COMPACTION_SUMMARY_PREFIX).contains("SUMMARY");
        assertThat(conversation(requests.getLast())).last().isEqualTo("go on");
    }

    @Test
    void usesTheApplicationsSummaryPromptsAndCarriesItsDetails() {
        var prompts = new CompactionPrompts("You summarize chats.", "Summarize.", "Update.", "The start.");
        CompactionDetails count = (messages, previous) -> {
            int compactions = previous == null ? 1 : previous.path("compactions").asInt() + 1;
            return new CompactionDetails.Collected("\n\n#" + compactions,
                    JsonNodeFactory.instance.objectNode().put("compactions", compactions));
        };
        Consumer<SessionAgentOptions.Builder> custom =
                options -> options.compactionPrompts(prompts).compactionDetails(count);
        var agent = open(agent("You help.").build(), custom);
        for (String text : List.of("one", "two")) {
            reply(text);
            agent.prompt(tokens(100)).join();
        }
        reply("S1");
        assertThat(agent.compact(null).summary()).isEqualTo("S1\n\n#1");
        assertThat(textOf(requests.getLast().messages().getLast())).endsWith("Summarize.");

        var reopened = open(agent("You help.").build(), custom);
        reply("three");
        reopened.prompt(tokens(100)).join();
        reply("S2");
        var result = reopened.compact("refunds");

        assertThat(result.summary()).isEqualTo("S2\n\n#2");
        assertThat(result.details()).isEqualTo(JsonNodeFactory.instance.objectNode().put("compactions", 2));
        assertThat(textOf(requests.getLast().messages().getLast()))
                .endsWith("Update.\n\nAdditional focus: refunds");
        assertThatThrownBy(() -> reopened.compact(null)).isInstanceOf(CompactionException.class)
                .hasMessage("Already compacted");
    }

    @Test
    void anOverflowIsCompactedAndRetriedOnce() {
        var agent = open();
        for (String text : List.of("one", "two")) {
            reply(text);
            agent.prompt(tokens(100)).join();
        }
        reply(FauxProvider.failure(StopReason.ERROR, "prompt is too long: 5000 tokens > 4000 maximum"));
        reply("SUMMARY");
        reply("recovered");

        agent.prompt("again").join();

        assertThat(events).hasSize(2).last().isInstanceOfSatisfying(CompactionEvent.End.class, end -> {
            assertThat(end.reason()).isEqualTo(Reason.OVERFLOW);
            assertThat(end.willRetry()).isTrue();
        });
        assertThat(agent.lastAssistantText()).contains("recovered");
        assertSameAsStored(agent);
    }

    @Test
    void aFailedWriteLeavesTheContextAsStored() {
        var agent = open();
        reply("one");
        agent.prompt("first").join();
        store.failNext(1);
        agent.prompt("lost").join();

        assertThat(agent.state().errorMessage()).contains("database is down");
        assertSameAsStored(agent);

        store.failNext(Integer.MAX_VALUE);
        assertThatThrownBy(() -> agent.prompt("lost too").join()).hasRootCauseMessage("database is down");
        assertSameAsStored(agent);

        store.failNext(0);
        reply("two");
        agent.prompt("second").join();
        assertThat(conversation(requests.getLast())).contains("first", "one", "second")
                .doesNotContain("lost", "lost too");
        assertSameAsStored(agent);
    }

    @Test
    void aSecondWriterCannotForkTheConversation() {
        var first = open();
        var second = open();
        reply("one");
        first.prompt("from the first").join();

        assertThatThrownBy(() -> second.prompt("from the second").join()).hasRootCauseInstanceOf(
                SessionException.class);

        assertSame(Session.open(store, "chat").entries(), first.session().entries());
        var reopened = open();
        reply("two");
        reopened.prompt("from the second").join();
        assertThat(conversation(requests.getLast())).containsExactly("from the first", "one", "from the second");
    }

    @Test
    void aMessageAddedDuringARunIsRecordedAfterIt() {
        var running = new AtomicReference<SessionAgent>();
        var tool = new HookTool("orders", () -> running.get().addMessage(note("a colleague joined")));
        var agent = open(agent("You help.").tools(List.of(tool)).build(), options -> { });
        running.set(agent);
        agent.addMessage(note("the customer is on the phone"));
        reply(FauxProvider.reply(FauxProvider.toolCall("orders", JsonNodeFactory.instance.objectNode())));
        reply("done");

        agent.prompt("hi").join();

        assertThat(conversation(requests.getFirst())).containsExactly("the customer is on the phone", "hi");
        assertThat(conversation(requests.getLast())).doesNotContain("a colleague joined");
        assertThat(agent.state().messages().getLast()).isInstanceOfSatisfying(CustomMessage.class,
                message -> assertThat(message.content()).isEqualTo(note("a colleague joined").content()));
        assertSameAsStored(agent);
        assertThatThrownBy(() -> agent.addMessage(new SessionMessage.CompactionSummary("x", 1, Instant.EPOCH)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aMessageThatCannotBeRecordedAfterARunFailsIt() {
        var running = new AtomicReference<SessionAgent>();
        var tool = new HookTool("orders", () -> running.get().addMessage(new Unknown()));
        var agent = open(agent("You help.").tools(List.of(tool)).build(), options -> { });
        running.set(agent);
        reply(FauxProvider.reply(FauxProvider.toolCall("orders", JsonNodeFactory.instance.objectNode())));
        reply("done");

        assertThatThrownBy(() -> agent.prompt("hi").join()).hasCauseInstanceOf(IllegalArgumentException.class);

        reply("fine");
        agent.prompt("go on").join();
        assertSameAsStored(agent);
    }

    /** A message kind the store's codec does not know. */
    private record Unknown() implements AppMessage {
        @Override
        public String kind() {
            return "unknown";
        }
    }

    @Test
    void recordsOnlyTheChosenMessagesOfARun() {
        var agent = open(agent("You help.").build(), options -> options.recordedMessages(message -> false));
        reply("one");

        agent.prompt(List.of(new Unknown(), note("background"), AgentMessage.of(UserMessage.of("hi")))).join();

        assertThat(agent.state().errorMessage()).isNull();
        assertThat(conversation(requests.getLast())).containsExactly("background", "hi");
        assertThat(agent.state().messages()).contains(new Unknown());
        assertThat(Session.open(store, "chat").buildContext().messages()).doesNotContain(new Unknown())
                .hasAtLeastOneElementOfType(CustomMessage.class);
        assertThatThrownBy(() -> agent.prompt(List.of())).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void branchesFromAnEarlierEntry() {
        var agent = open();
        reply("one");
        agent.prompt("first").join();
        String reply = agent.session().leafId();
        reply("two");
        agent.prompt("second").join();

        agent.branch(reply);
        reply("three");
        agent.prompt("instead").join();
        assertThat(conversation(requests.getLast())).containsExactly("first", "one", "instead");

        agent.branch(null);
        assertThat(agent.state().messages()).isEmpty();
        assertThatThrownBy(() -> agent.branch("missing")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void recordsModelAndThinkingChanges() {
        var agent = open();
        var other = new Model("other", "Other", FauxProvider.PROVIDER, Api.FAUX, "http://localhost:0", true,
                Set.of(InputType.TEXT), 4000, 1000, ModelCost.FREE, Map.of());

        assertThat(agent.cycleThinkingLevel()).isEmpty();
        agent.setModel(other);
        assertThat(agent.setThinkingLevel(ThinkingLevel.HIGH)).isEqualTo(ThinkingLevel.HIGH);
        assertThat(agent.thinkingLevels()).contains(ThinkingLevel.HIGH);

        SessionContext stored = Session.open(store, "chat").buildContext();
        assertThat(stored.model()).isEqualTo(new SessionContext.ModelRef(FauxProvider.PROVIDER, "other"));
        assertThat(stored.thinkingLevel()).isEqualTo(ThinkingLevel.HIGH);
    }

    @Test
    void oneRunAtATime() {
        var running = new AtomicReference<SessionAgent>();
        var errors = new ArrayList<Throwable>();
        var tool = new HookTool("orders", () -> {
            errors.add(running.get().prompt("now").exceptionNow());
            try {
                running.get().branch(null);
            } catch (IllegalStateException e) {
                errors.add(e);
            }
            running.get().steer("quick");
            running.get().followUp("later");
        });
        var agent = open(agent("You help.").tools(List.of(tool)).build(), options -> { });
        running.set(agent);
        reply(FauxProvider.reply(FauxProvider.toolCall("orders", JsonNodeFactory.instance.objectNode())));
        reply("a");
        reply("b");

        agent.prompt("hi").join();

        assertThat(errors).hasSize(2).allMatch(IllegalStateException.class::isInstance);
        assertThat(agent.state().messages()).filteredOn(m -> m instanceof LlmMessage(UserMessage user)).hasSize(3);
        assertThat(agent.lastAssistantText()).contains("b");
    }
}
