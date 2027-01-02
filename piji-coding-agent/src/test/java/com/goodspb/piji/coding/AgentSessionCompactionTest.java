package com.goodspb.piji.coding;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.goodspb.piji.agent.AgentMessage;
import com.goodspb.piji.agent.AgentTool;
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
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.UserMessage;
import com.goodspb.piji.ai.provider.FauxProvider;
import com.goodspb.piji.ai.schema.Schema;
import com.goodspb.piji.coding.session.SessionManager;
import com.goodspb.piji.session.CompactionEvent;
import com.goodspb.piji.session.CompactionEvent.Reason;
import com.goodspb.piji.session.SessionEntry;
import com.goodspb.piji.session.SessionEntry.CompactionEntry;
import com.goodspb.piji.session.SessionMessage;
import com.goodspb.piji.session.compaction.CompactionException;
import com.goodspb.piji.session.compaction.CompactionSettings;
import com.goodspb.piji.session.compaction.ContextTokens;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

class AgentSessionCompactionTest {

    /** Compacts past 3000 tokens: a 4000-token window with 1000 reserved. */
    private static final Model SMALL = new Model("small", "Small", FauxProvider.PROVIDER, Api.FAUX,
            "http://localhost:0", false, Set.of(InputType.TEXT), 4000, 1000, ModelCost.FREE, Map.of());
    private static final String TOO_LONG = "prompt is too long: 5000 tokens > 4000 maximum";

    @TempDir
    Path dir;

    private final FauxProvider faux = new FauxProvider();
    private final List<Context> requests = new CopyOnWriteArrayList<>();
    private final List<CompactionEvent> events = new CopyOnWriteArrayList<>();

    /** A tool that returns {@code size} characters. */
    record BigTool() implements AgentTool {
        @Override
        public String name() {
            return "big";
        }

        @Override
        public String label() {
            return "Big";
        }

        @Override
        public String description() {
            return "Return a long text.";
        }

        @Override
        public JsonNode parameters() {
            return Schema.object().prop("size", Schema.integer()).required("size").build();
        }

        @Override
        public ToolResult execute(String toolCallId, JsonNode args, ToolContext ctx) {
            return ToolResult.text("y".repeat(args.get("size").asInt()));
        }
    }

    private AgentSession session(CompactionSettings settings) {
        var session = AgentSession.create(SessionOptions.builder(SMALL)
                .ai(PijiAi.builder().provider(faux).build())
                .cwd(dir)
                .tools(List.of(new BigTool()))
                .customPrompt("You are a test.")
                .compaction(settings)
                .build());
        session.subscribeCompaction(events::add);
        return session;
    }

    private AgentSession session() {
        return session(new CompactionSettings(true, 1000, 50));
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

    private static String lastUserText(Context request) {
        Message last = request.messages().getLast();
        return last instanceof UserMessage user ? ((TextContent) user.content().getFirst()).text() : "";
    }

    private static List<String> assistantTexts(AgentSession session) {
        return session.state().messages().stream()
                .filter(m -> m instanceof LlmMessage(AssistantMessage a))
                .map(m -> ((AssistantMessage) ((LlmMessage) m).message()).text())
                .toList();
    }

    @Test
    void compactsAfterARunThatPassedTheThreshold() {
        var session = session();
        reply("first");
        session.prompt(tokens(1200)).join();
        assertThat(events).isEmpty();

        reply("second");
        reply("SUMMARY");
        session.prompt(tokens(2000)).join();

        assertThat(events).hasSize(2);
        assertThat(events.getFirst()).isEqualTo(new CompactionEvent.Start(Reason.THRESHOLD));
        assertThat(events.get(1)).isInstanceOfSatisfying(CompactionEvent.End.class, end -> {
            assertThat(end.result()).isNotNull();
            assertThat(end.willRetry()).isFalse();
            assertThat(end.errorMessage()).isNull();
        });
        assertThat(lastUserText(requests.get(2))).startsWith("<conversation>\n[User]: tttt");
        assertThat(session.sessionManager().branchPath().getLast()).isInstanceOf(CompactionEntry.class);
        assertThat(session.state().messages()).anySatisfy(m -> assertThat(m)
                .isInstanceOfSatisfying(SessionMessage.CompactionSummary.class,
                        summary -> assertThat(summary.summary()).isEqualTo("SUMMARY")));
        assertThat(assistantTexts(session)).containsExactly("second");
        assertThat(session.isCompacting()).isFalse();
    }

    @Test
    void manualCompactionUsesTheInstructionsWhateverTheSettings() {
        var session = session(new CompactionSettings(false, 1000, 50));
        assertThatThrownBy(() -> session.compact(null)).isInstanceOf(CompactionException.class)
                .hasMessage("Nothing to compact (session too small)");
        assertThat(events).containsExactly(new CompactionEvent.Start(Reason.MANUAL), new CompactionEvent.End(
                Reason.MANUAL, null, false, false, "Compaction failed: Nothing to compact (session too small)"));

        reply("one");
        session.prompt(tokens(100)).join();
        reply("two");
        session.prompt(tokens(100)).join();
        reply("MANUAL SUMMARY");
        events.clear();

        var result = session.compact("the tests");

        assertThat(result.summary()).isEqualTo("MANUAL SUMMARY");
        assertThat(lastUserText(requests.getLast())).endsWith("Additional focus: the tests");
        assertThat(events).hasSize(2).last().isInstanceOfSatisfying(CompactionEvent.End.class,
                end -> assertThat(end.result()).isEqualTo(result));
        assertThat(assistantTexts(session)).containsExactly("two");
        assertThatThrownBy(() -> session.compact(null)).hasMessage("Already compacted");
    }

    @Test
    void anOverflowIsCompactedAndTheTurnRetriedOnce() {
        var session = session();
        reply("first");
        session.prompt(tokens(100)).join();
        reply("second");
        session.prompt(tokens(100)).join();
        reply(FauxProvider.failure(StopReason.ERROR, TOO_LONG));
        reply("SUMMARY");
        reply("recovered");

        session.prompt("again").join();

        assertThat(events).hasSize(2).first().isEqualTo(new CompactionEvent.Start(Reason.OVERFLOW));
        assertThat(events.get(1)).isInstanceOfSatisfying(CompactionEvent.End.class,
                end -> assertThat(end.willRetry()).isTrue());
        assertThat(lastUserText(requests.getLast())).isEqualTo("again");
        assertThat(assistantTexts(session)).containsExactly("second", "recovered");
        // The failed response stays in the file, on a branch of its own.
        assertThat(session.sessionManager().entries()).anySatisfy(entry -> assertThat(entry)
                .isInstanceOfSatisfying(SessionEntry.MessageEntry.class, message -> assertThat(message.message())
                        .isInstanceOfSatisfying(LlmMessage.class, llm -> assertThat(llm.message())
                                .isInstanceOfSatisfying(AssistantMessage.class,
                                        a -> assertThat(a.errorMessage()).isEqualTo(TOO_LONG)))));
    }

    @Test
    void aSecondOverflowInARowGivesUp() {
        var session = session();
        reply("first");
        session.prompt(tokens(100)).join();
        reply("second");
        session.prompt(tokens(100)).join();
        reply(FauxProvider.failure(StopReason.ERROR, TOO_LONG));
        reply("SUMMARY");
        reply(FauxProvider.failure(StopReason.ERROR, TOO_LONG));

        session.prompt("again").join();

        assertThat(events).hasSize(3).last().isEqualTo(new CompactionEvent.End(Reason.OVERFLOW, null, false, false,
                "Context overflow recovery failed after one compact-and-retry attempt. Try reducing context or "
                        + "switching to a larger-context model."));
        assertThat(faux.pendingResponses()).isZero();
    }

    @Test
    void compactsBetweenTurnsOfALongRun() {
        var session = session(new CompactionSettings(true, 1000, 200));
        reply("ok");
        session.prompt(tokens(1500)).join();
        reply(FauxProvider.reply(FauxProvider.toolCall("big",
                JsonNodeFactory.instance.objectNode().put("size", 8000))));
        reply("HISTORY");
        reply("TURN START");
        reply("done");

        session.prompt("go").join();

        assertThat(events).hasSize(2).first().isEqualTo(new CompactionEvent.Start(Reason.THRESHOLD));
        Context last = requests.getLast();
        assertThat(last.messages()).anySatisfy(m -> assertThat(m).isInstanceOfSatisfying(UserMessage.class,
                user -> assertThat(((TextContent) user.content().getFirst()).text())
                        .contains("HISTORY\n\n---\n\n**Turn Context (split turn):**\n\nTURN START")));
        assertThat(assistantTexts(session)).last().isEqualTo("done");
        assertThat(faux.pendingResponses()).isZero();
    }

    private static AssistantMessage bigCall(int size) {
        return FauxProvider.reply(FauxProvider.toolCall("big",
                JsonNodeFactory.instance.objectNode().put("size", size)));
    }

    private static void assertFailed(CompactionEvent event, Reason reason) {
        assertThat(event).isInstanceOfSatisfying(CompactionEvent.End.class, end -> {
            assertThat(end.reason()).isEqualTo(reason);
            assertThat(end.result()).isNull();
            assertThat(end.errorMessage()).contains("summary rejected");
        });
    }

    @Test
    void aFailedThresholdCompactionIsNotRepeatedInTheSameRun() {
        var session = session(new CompactionSettings(true, 1000, 200));
        reply("ok");
        session.prompt(tokens(1500)).join();
        reply(bigCall(6800));
        reply(FauxProvider.failure(StopReason.ERROR, "summary rejected"));
        reply(bigCall(40));
        reply(bigCall(40));
        reply("done");

        session.prompt("go").join();

        // One attempt, neither repeated after the later tool calls nor when the run ended.
        assertThat(events).hasSize(2).first().isEqualTo(new CompactionEvent.Start(Reason.THRESHOLD));
        assertFailed(events.get(1), Reason.THRESHOLD);
        assertThat(assistantTexts(session)).last().isEqualTo("done");
        assertThat(faux.pendingResponses()).isZero();

        // The next prompt may try again.
        events.clear();
        reply("HISTORY");
        reply("TURN START");
        reply("after");
        session.prompt("next").join();

        assertThat(events).hasSize(2).last().isInstanceOfSatisfying(CompactionEvent.End.class,
                end -> assertThat(end.result()).isNotNull());
        assertThat(assistantTexts(session)).last().isEqualTo("after");
        assertThat(faux.pendingResponses()).isZero();
    }

    @Test
    void aFailedCompactionBeforeAPromptIsNotRepeatedDuringItsRun() {
        var session = session();
        reply("first");
        session.prompt(tokens(1200)).join();
        reply("second");
        reply(FauxProvider.failure(StopReason.ERROR, "summary rejected"));
        session.prompt(tokens(2000)).join();
        events.clear();

        reply(FauxProvider.failure(StopReason.ERROR, "summary rejected"));
        reply(bigCall(40));
        reply("done");
        session.prompt("go").join();

        assertThat(events).hasSize(2);
        assertFailed(events.get(1), Reason.THRESHOLD);
        assertThat(assistantTexts(session)).last().isEqualTo("done");
        assertThat(faux.pendingResponses()).isZero();
    }

    @Test
    void manualCompactionWorksAfterAFailedAutomaticOne() {
        var session = session();
        reply("first");
        session.prompt(tokens(1200)).join();
        reply("second");
        reply(FauxProvider.failure(StopReason.ERROR, "summary rejected"));
        session.prompt(tokens(2000)).join();
        assertFailed(events.getLast(), Reason.THRESHOLD);

        reply("MANUAL SUMMARY");
        assertThat(session.compact(null).summary()).isEqualTo("MANUAL SUMMARY");
    }

    @Test
    void anOverflowIsStillRecoveredAfterAFailedThresholdCompaction() {
        var session = session(new CompactionSettings(true, 1000, 200));
        reply("ok");
        session.prompt(tokens(1500)).join();
        reply(bigCall(6800));
        reply(FauxProvider.failure(StopReason.ERROR, "summary rejected"));
        reply(FauxProvider.failure(StopReason.ERROR, TOO_LONG));
        reply("HISTORY");
        reply("TURN START");
        reply("recovered");

        session.prompt("go").join();

        assertThat(events).hasSize(4).element(2).isEqualTo(new CompactionEvent.Start(Reason.OVERFLOW));
        assertThat(assistantTexts(session)).last().isEqualTo("recovered");
        assertThat(faux.pendingResponses()).isZero();
    }

    @Test
    void abortWhenIdleDoesNotStopTheNextPrompt() {
        var session = session();
        reply("first");
        session.prompt(tokens(10)).join();
        session.abort();
        session.waitForIdle();

        reply("second");
        session.prompt("next").join();
        assertThat(assistantTexts(session)).containsExactly("first", "second");
        assertThat(events).isEmpty();
    }

    @Test
    void disabledCompactionNeverRunsAutomatically() {
        var session = session(new CompactionSettings(false, 1000, 50));
        reply("first");
        session.prompt(tokens(1200)).join();
        reply("second");
        session.prompt(tokens(2000)).join();
        assertThat(events).isEmpty();
        assertThat(session.state().messages()).noneMatch(SessionMessage.CompactionSummary.class::isInstance);
    }

    /**
     * M5 acceptance: a conversation several times longer than the context window keeps going. It is compacted
     * again and again, each summary updating the previous one, no request ever exceeds the window, and the
     * session file reopens to the compacted context.
     */
    @Test
    void aConversationLongerThanTheWindowIsCompactedAndContinues() {
        var sessions = SessionManager.create(dir, dir.resolve("sessions"));
        var session = AgentSession.create(SessionOptions.builder(SMALL)
                .ai(PijiAi.builder().provider(faux).build())
                .cwd(dir)
                .tools(List.of())
                .customPrompt("You are a test.")
                .compaction(new CompactionSettings(true, 1000, 800))
                .sessionManager(sessions)
                .build());
        session.subscribeCompaction(events::add);
        List<String> summaryPrompts = new CopyOnWriteArrayList<>();
        for (int i = 0; i < 200; i++) {
            faux.enqueue((context, model) -> {
                requests.add(context);
                String last = lastUserText(context);
                if (last.startsWith("<conversation>")) {
                    summaryPrompts.add(last);
                    return FauxProvider.text("## Goal\nKeep talking. " + tokens(100));
                }
                return FauxProvider.text("answer to " + last.substring(0, last.indexOf(':')) + " " + tokens(100));
            });
        }

        int turns = 30;
        for (int turn = 1; turn <= turns; turn++) {
            session.prompt("turn " + turn + ": " + tokens(300)).join();
        }

        // 30 turns of about 400 tokens are three times the 4000-token window.
        var ends = events.stream().filter(CompactionEvent.End.class::isInstance)
                .map(CompactionEvent.End.class::cast).toList();
        assertThat(ends).hasSizeGreaterThanOrEqualTo(3).allSatisfy(end -> {
            assertThat(end.result()).isNotNull();
            assertThat(end.errorMessage()).isNull();
        });
        assertThat(summaryPrompts).hasSize(ends.size());
        assertThat(summaryPrompts.subList(1, summaryPrompts.size()))
                .allSatisfy(prompt -> assertThat(prompt).contains("<previous-summary>\n## Goal"));
        for (Context request : requests) {
            long size = request.messages().stream().mapToLong(m -> ContextTokens.estimate(AgentMessage.of(m))).sum();
            assertThat(size).isLessThan(SMALL.contextWindow());
        }
        assertThat(assistantTexts(session).getLast()).startsWith("answer to turn 30 ");

        var reopened = SessionManager.open(sessions.sessionFile(), dir, dir.resolve("sessions"));
        List<AgentMessage> context = reopened.buildContext().messages();
        assertThat(context).element(1).isInstanceOf(SessionMessage.CompactionSummary.class);
        assertThat(context.getLast()).isInstanceOfSatisfying(LlmMessage.class, last -> assertThat(
                ((AssistantMessage) last.message()).text()).startsWith("answer to turn 30 "));
        assertThat(ContextTokens.sum(context)).isLessThan(SMALL.contextWindow());
    }
}
