package com.goodspb.piji.coding.compaction;

import static com.goodspb.piji.coding.compaction.Messages.assistant;
import static com.goodspb.piji.coding.compaction.Messages.call;
import static com.goodspb.piji.coding.compaction.Messages.result;
import static com.goodspb.piji.coding.compaction.Messages.toolCalls;
import static com.goodspb.piji.coding.compaction.Messages.user;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.goodspb.piji.agent.AgentMessage;
import com.goodspb.piji.ai.Context;
import com.goodspb.piji.ai.PijiAi;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.StreamOptions;
import com.goodspb.piji.ai.SystemMessage;
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.UserMessage;
import com.goodspb.piji.ai.provider.FauxProvider;
import com.goodspb.piji.session.compaction.CompactionDetails;
import com.goodspb.piji.session.compaction.CompactionException;
import com.goodspb.piji.session.compaction.CompactionPreparation;
import com.goodspb.piji.session.compaction.CompactionPrompts;
import com.goodspb.piji.session.compaction.CompactionResult;
import com.goodspb.piji.session.compaction.Summarizer;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.JsonNodeFactory;

class CompactorTest {

    private final FauxProvider faux = new FauxProvider();
    private final PijiAi ai = PijiAi.builder().provider(faux).build();
    private final List<Context> requests = new ArrayList<>();

    private void reply(String text) {
        faux.enqueue((context, model) -> {
            requests.add(context);
            return FauxProvider.text(text);
        });
    }

    private static String prompt(Context context) {
        return ((TextContent) ((UserMessage) context.messages().get(1)).content().getFirst()).text();
    }

    private static CompactionPreparation preparation(List<AgentMessage> toSummarize, List<AgentMessage> prefix,
            String previousSummary) {
        return new CompactionPreparation("kept", toSummarize, prefix, !prefix.isEmpty(), 1234, previousSummary,
                null);
    }

    private CompactionResult compact(CompactionPreparation preparation, String instructions) {
        return compact(preparation, FileOperations.NONE, instructions);
    }

    private CompactionResult compact(CompactionPreparation preparation, FileOperations files, String instructions) {
        return new Summarizer(ai, FauxProvider.SCRIPTED, StreamOptions.defaults())
                .withDetails((messages, previous) -> new CompactionDetails.Collected(files.format(), files.details()))
                .summarize(preparation, instructions);
    }

    @Test
    void summarizesTheSerializedConversationWithPisPrompt() {
        reply("## Goal\nFix it");
        var files = new FileOperations(List.of("a.txt"), List.of("b.txt"));

        var result = compact(preparation(List.of(user("Fix the bug"), assistant("Done.", 10)), List.of(), null),
                files, null);

        assertThat(result.summary()).isEqualTo("## Goal\nFix it" + files.format());
        assertThat(result.firstKeptEntryId()).isEqualTo("kept");
        assertThat(result.tokensBefore()).isEqualTo(1234);
        assertThat(result.details()).isEqualTo(files.details());
        assertThat(result.usage().output()).isPositive();
        Context request = requests.getFirst();
        assertThat(request.messages().getFirst()).isInstanceOfSatisfying(SystemMessage.class,
                system -> assertThat(system.content()).isEqualTo(CompactionPrompts.SYSTEM));
        assertThat(prompt(request)).isEqualTo("<conversation>\n[User]: Fix the bug\n\n[Assistant]: Done.\n"
                + "</conversation>\n\n" + CompactionPrompts.SUMMARIZE);
    }

    @Test
    void updatesThePreviousSummaryAndAddsTheFocus() {
        reply("updated");

        compact(preparation(List.of(user("more")), List.of(), "old summary"), "the tests");

        assertThat(prompt(requests.getFirst())).isEqualTo("<conversation>\n[User]: more\n</conversation>\n\n"
                + "<previous-summary>\nold summary\n</previous-summary>\n\n" + CompactionPrompts.UPDATE
                + "\n\nAdditional focus: the tests");
    }

    @Test
    void aSplitTurnAppendsTheSummaryOfTheTurnsStart() {
        reply("history");
        reply("turn start");
        List<AgentMessage> prefix = List.of(user("Do it"), toolCalls(call("c1", "read", "a.txt")), result("c1", "x"));

        var result = compact(preparation(List.of(user("earlier")), prefix, null), null);

        assertThat(result.summary()).isEqualTo("history\n\n---\n\n**Turn Context (split turn):**\n\nturn start");
        assertThat(prompt(requests.get(1))).isEqualTo("# Conversation\n[User]: Do it\n\n"
                + "[Assistant tool calls]: read(path=\"a.txt\")\n\n[Tool result]: x\n\n# Instructions\n"
                + CompactionPrompts.TURN_PREFIX);
    }

    @Test
    void aSplitTurnWithNothingBeforeItKeepsThePreviousSummary() {
        reply("turn start");

        var withPrevious = compact(preparation(List.of(), List.of(user("Do it")), "old"), null);
        assertThat(withPrevious.summary()).startsWith("old\n\n---\n\n");
        assertThat(requests).hasSize(1);

        reply("turn start");
        var withoutPrevious = compact(preparation(List.of(), List.of(user("Do it")), null),
                null);
        assertThat(withoutPrevious.summary()).startsWith("No prior history.\n\n---\n\n");
    }

    @Test
    void rejectsResponsesThatCannotBecomeACheckpoint() {
        var preparation = preparation(List.of(user("hi")), List.of(), null);

        faux.enqueue(FauxProvider.failure(StopReason.ERROR, "boom"));
        assertThatThrownBy(() -> compact(preparation, null)).isInstanceOf(CompactionException.class)
                .hasMessage("Summarization failed: boom");

        faux.enqueue(FauxProvider.reply(StopReason.LENGTH, new TextContent("partial")));
        assertThatThrownBy(() -> compact(preparation, null))
                .hasMessage("Summarization failed: generation hit the token cap and the summary is incomplete");

        faux.enqueue(FauxProvider.reply(FauxProvider.toolCall("read",
                JsonNodeFactory.instance.objectNode().put("path", "a"))));
        assertThatThrownBy(() -> compact(preparation, null)).hasMessage("Summarization attempted to call a tool");
    }
}
