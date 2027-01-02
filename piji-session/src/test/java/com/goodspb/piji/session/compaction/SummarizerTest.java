package com.goodspb.piji.session.compaction;

import static com.goodspb.piji.session.compaction.Messages.assistant;
import static com.goodspb.piji.session.compaction.Messages.user;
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
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.JsonNodeFactory;

class SummarizerTest {

    private static final AgentMessage EARLIER = user("My order is late");
    private static final AgentMessage START = user("Cancel it");
    private static final List<AgentMessage> MESSAGES =
            List.of(EARLIER, assistant("Sorry.", 10), user(100), assistant(100));

    private final FauxProvider faux = new FauxProvider();
    private final Summarizer summarizer = new Summarizer(
            PijiAi.builder().provider(faux).build(), FauxProvider.SCRIPTED, StreamOptions.defaults());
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

    private static CompactionPlan plan() {
        return CompactionPlan.of(MESSAGES, 150).orElseThrow();
    }

    @Test
    void summarizesAPlanWithoutDetailsByDefault() {
        reply("the summary");

        var summary = summarizer.summarize(plan(), null);

        assertThat(summary.text()).isEqualTo("the summary");
        assertThat(summary.details()).isNull();
        assertThat(summary.usage().output()).isPositive();
        assertThat(prompt(requests.getFirst())).startsWith("<conversation>\n[User]: My order is late")
                .endsWith(CompactionPrompts.SUMMARIZE);
    }

    @Test
    void usesTheApplicationsPrompts() {
        var prompts = new CompactionPrompts("You summarize chats.", "Summarize.", "Update.", "The start.");
        var custom = summarizer.withPrompts(prompts);
        reply("first");
        reply("second");
        reply("prefix");

        custom.summarize(plan(), "  ");
        custom.summarize(List.of(EARLIER), List.of(START), "old", null, "refunds");

        assertThat(requests.getFirst().messages().getFirst()).isInstanceOfSatisfying(SystemMessage.class,
                system -> assertThat(system.content()).isEqualTo("You summarize chats."));
        assertThat(prompt(requests.get(0))).endsWith("</conversation>\n\nSummarize.");
        assertThat(prompt(requests.get(1)))
                .endsWith("</previous-summary>\n\nUpdate.\n\nAdditional focus: refunds");
        assertThat(prompt(requests.get(2))).endsWith("# Instructions\nThe start.\n\nAdditional focus: refunds");
    }

    @Test
    void detailsSeeEverySummarizedMessageAndEndTheSummary() {
        var seen = new ArrayList<AgentMessage>();
        var data = JsonNodeFactory.instance.objectNode().put("orders", 1);
        reply("history");
        reply("prefix");

        var summary = summarizer.withDetails((messages, previous) -> {
            assertThat(previous).isEqualTo(JsonNodeFactory.instance.stringNode("before"));
            seen.addAll(messages);
            return new CompactionDetails.Collected("\n\n<orders>42</orders>", data);
        }).summarize(List.of(EARLIER), List.of(START), null, JsonNodeFactory.instance.stringNode("before"), null);

        assertThat(seen).containsExactly(EARLIER, START);
        assertThat(summary.text()).startsWith("history\n\n---\n\n").endsWith("prefix\n\n<orders>42</orders>");
        assertThat(summary.details()).isEqualTo(data);
    }

    @Test
    void failsInsteadOfReturningAnUnusableSummary() {
        faux.enqueue(FauxProvider.failure(StopReason.ERROR, "boom"));
        assertThatThrownBy(() -> summarizer.summarize(plan(), null)).isInstanceOf(CompactionException.class)
                .hasMessage("Summarization failed: boom");
    }
}
