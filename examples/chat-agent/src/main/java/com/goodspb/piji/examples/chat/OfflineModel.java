package com.goodspb.piji.examples.chat;

import com.goodspb.piji.ai.Api;
import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.InputType;
import com.goodspb.piji.ai.Message;
import com.goodspb.piji.ai.Model;
import com.goodspb.piji.ai.ModelCost;
import com.goodspb.piji.ai.SystemMessage;
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.ToolResultMessage;
import com.goodspb.piji.ai.UserContent;
import com.goodspb.piji.ai.UserMessage;
import com.goodspb.piji.ai.provider.FauxProvider;
import com.goodspb.piji.session.SessionMessage;
import com.goodspb.piji.session.compaction.CompactionSettings;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.databind.node.JsonNodeFactory;

/**
 * A scripted model for trying the chat without an API key. It looks up the order when a message has a number like
 * 1001, and otherwise says what it can see of the chat. Its context window is tiny, so a few messages are enough to
 * watch a compaction.
 */
final class OfflineModel {

    /** The model, with room for about a dozen short messages. */
    static final Model MODEL = new Model("offline", "Offline demo", FauxProvider.PROVIDER, Api.FAUX,
            "http://localhost:0", false, Set.of(InputType.TEXT), 800, 200, ModelCost.FREE, Map.of());

    /** Compaction settings to match the tiny window. */
    static final CompactionSettings COMPACTION = new CompactionSettings(true, 300, 100);

    private static final Pattern ORDER = Pattern.compile("\\b\\d{4}\\b");

    private OfflineModel() {}

    /**
     * Creates the provider; it answers every request, however many.
     *
     * @return the provider, to serve {@link #MODEL}
     */
    static FauxProvider provider() {
        var faux = new FauxProvider();
        return faux.enqueue(step(faux));
    }

    /** One reply, which queues the next so the queue never runs dry. */
    private static FauxProvider.Response step(FauxProvider faux) {
        return (context, model) -> {
            faux.enqueue(step(faux));
            return reply(context.messages());
        };
    }

    private static AssistantMessage reply(List<Message> messages) {
        if (messages.getFirst() instanceof SystemMessage system
                && system.content().equals(ChatSummary.PROMPTS.system())) {
            return FauxProvider.text("(offline demo) The customer chatted with the shop.");
        }
        Message last = messages.getLast();
        if (last instanceof ToolResultMessage result) {
            return FauxProvider.text("(offline demo) " + text(result.content()));
        }
        Matcher order = ORDER.matcher(last instanceof UserMessage user ? text(user.content()) : "");
        if (order.find()) {
            return FauxProvider.reply(FauxProvider.toolCall(OrderStatusTool.NAME,
                    JsonNodeFactory.instance.objectNode().put(OrderStatusTool.ORDER, order.group())));
        }
        long earlier = messages.stream().filter(UserMessage.class::isInstance).count() - 1;
        boolean summarized = messages.stream().anyMatch(message -> message instanceof UserMessage user
                && text(user.content()).startsWith(SessionMessage.COMPACTION_SUMMARY_PREFIX));
        return FauxProvider.text("(offline demo) I see " + (summarized ? "a summary and " + (earlier - 1) : earlier)
                + " earlier message(s) from you. Ask about order 1001, 1002 or 1003.");
    }

    private static String text(List<UserContent> content) {
        var text = new StringBuilder();
        for (UserContent block : content) {
            if (block instanceof TextContent part) {
                text.append(part.text());
            }
        }
        return text.toString();
    }
}
