package com.goodspb.piji.examples.http;

import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.Context;
import com.goodspb.piji.ai.Message;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.ToolResultMessage;
import com.goodspb.piji.ai.UserContent;
import com.goodspb.piji.ai.UserMessage;
import com.goodspb.piji.ai.provider.FauxProvider;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * A scripted model for trying the server without an API key. A message that mentions the time makes it call
 * {@code current_time}, with a time zone if the message names one such as {@code Asia/Tokyo}; any other message
 * is echoed. Replies stream slowly enough to watch.
 */
final class OfflineModel {

    private static final Pattern ZONE = Pattern.compile("\\b[A-Z][a-z]+/[A-Z][A-Za-z_]+\\b");
    private static final Duration CHUNK_DELAY = Duration.ofMillis(40);

    private OfflineModel() {}

    /**
     * Creates the provider; it answers every request, however many.
     *
     * @param chunkDelay the pause between streamed chunks
     * @return the provider, to serve {@link FauxProvider#SCRIPTED}
     */
    static FauxProvider provider(Duration chunkDelay) {
        var faux = new FauxProvider(new FauxProvider.Options(3, 5, 0, chunkDelay));
        return faux.enqueue(step(faux));
    }

    /**
     * Creates the provider with the default pause between chunks.
     *
     * @return the provider
     */
    static FauxProvider provider() {
        return provider(CHUNK_DELAY);
    }

    /** One reply, which queues the next so the queue never runs dry. */
    private static FauxProvider.Response step(FauxProvider faux) {
        return (context, model) -> {
            faux.enqueue(step(faux));
            return reply(context);
        };
    }

    private static AssistantMessage reply(Context context) {
        Message last = context.messages().getLast();
        if (last instanceof ToolResultMessage result) {
            return FauxProvider.text("(offline demo) It is " + text(result) + ".");
        }
        String asked = last instanceof UserMessage user ? text(user) : "";
        if (!asked.toLowerCase(Locale.ROOT).contains("time")) {
            return FauxProvider.text("(offline demo) You said: " + asked);
        }
        ObjectNode args = JsonNodeFactory.instance.objectNode();
        Matcher zone = ZONE.matcher(asked);
        if (zone.find()) {
            args.put("timezone", zone.group());
        }
        return FauxProvider.reply(StopReason.TOOL_USE, FauxProvider.toolCall(CurrentTimeTool.NAME, args));
    }

    private static String text(UserMessage message) {
        return join(message.content());
    }

    private static String text(ToolResultMessage message) {
        return join(message.content());
    }

    private static String join(List<UserContent> content) {
        var text = new StringBuilder();
        for (UserContent block : content) {
            if (block instanceof TextContent part) {
                text.append(part.text());
            }
        }
        return text.toString();
    }
}
