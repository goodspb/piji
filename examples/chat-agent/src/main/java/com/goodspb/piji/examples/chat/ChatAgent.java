package com.goodspb.piji.examples.chat;

import com.goodspb.piji.agent.AgentEvent;
import com.goodspb.piji.agent.AgentOptions;
import com.goodspb.piji.agent.Subscription;
import com.goodspb.piji.ai.AssistantEvent;
import com.goodspb.piji.ai.Model;
import com.goodspb.piji.ai.ModelRegistry;
import com.goodspb.piji.ai.PijiAi;
import com.goodspb.piji.session.CompactionEvent;
import com.goodspb.piji.session.PromptSections;
import com.goodspb.piji.session.Session;
import com.goodspb.piji.session.SessionAgent;
import com.goodspb.piji.session.SessionAgentOptions;
import com.goodspb.piji.session.compaction.CompactionException;
import com.goodspb.piji.session.compaction.CompactionSettings;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.Charset;
import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.CompletionException;
import org.jspecify.annotations.Nullable;

/**
 * A support chat for a made-up shop, in the terminal. It needs only piji-session: each chat is kept in a file, goes on
 * where it stopped when started again, and is summarized when it gets too long for the model.
 */
public final class ChatAgent {

    private static final String ROLE = "You answer customers of a small online shop. Look up orders with the "
            + "order_status tool before you talk about them. Be friendly and brief.";

    /** Inside the build directory, so the example leaves nothing behind in the sources. */
    private static final Path DIRECTORY = Path.of("build", "chats");

    private ChatAgent() {}

    /** What the command line asks for. */
    private record Arguments(@Nullable String model, String chat, String customer) {}

    /**
     * Runs the chat until the input ends or {@code /quit}.
     *
     * @param args an optional model such as {@code anthropic/claude-sonnet-5-5}, whose API key comes from the
     *     environment, and optional {@code --chat <id>} and {@code --customer <name>}; without a model, a scripted
     *     offline model answers
     * @throws IOException if the input cannot be read
     */
    public static void main(String[] args) throws IOException {
        Arguments arguments = parse(args);
        PijiAi ai;
        Model model;
        CompactionSettings compaction;
        if (arguments.model() == null) {
            ai = PijiAi.builder().provider(OfflineModel.provider()).build();
            model = OfflineModel.MODEL;
            compaction = OfflineModel.COMPACTION;
        } else {
            ai = PijiAi.defaults();
            model = ModelRegistry.builtIn().find(arguments.model())
                    .orElseThrow(() -> usage("Unknown model: " + arguments.model()));
            compaction = CompactionSettings.DEFAULT;
        }
        Session session = Session.open(new FileSessionStore(DIRECTORY), arguments.chat());
        SessionAgent agent = open(ai, model, compaction, session, arguments.customer(), Clock.systemDefaultZone());
        System.out.println("Chat '" + arguments.chat() + "' with " + model.provider() + "/" + model.id()
                + ". /compact summarizes it now, /quit ends.");
        var in = new BufferedReader(new InputStreamReader(System.in, Charset.defaultCharset()));
        boolean ended = chat(agent, in, System.out);
        System.exit(ended ? 0 : 1);
    }

    /**
     * Makes the agent of a chat, new or continued.
     *
     * @param ai the client
     * @param model the model
     * @param compaction when the chat is summarized
     * @param session where the chat is kept
     * @param customer the customer's name, for the system prompt
     * @param clock tells the current date
     * @return the agent
     */
    static SessionAgent open(PijiAi ai, Model model, CompactionSettings compaction, Session session, String customer,
            Clock clock) {
        AgentOptions agent = AgentOptions.builder(model).ai(ai).tools(List.of(new OrderStatusTool())).build();
        // When a section changed, such as the date, the model gets only that section before the next message.
        PromptSections prompt = current -> {
            var sections = new LinkedHashMap<String, String>();
            sections.put("role", ROLE);
            sections.put("customer", "<customer>\n" + customer + "\n</customer>");
            sections.put("today", "<today>\n" + LocalDate.now(clock) + "\n</today>");
            return sections;
        };
        return SessionAgent.create(SessionAgentOptions.builder(agent, session)
                .prompt(prompt)
                .compaction(compaction)
                .compactionPrompts(ChatSummary.PROMPTS)
                .compactionDetails(ChatSummary.ORDERS)
                .build());
    }

    /**
     * Reads messages and prints the replies.
     *
     * @param agent the chat's agent
     * @param in the customer's messages, one per line
     * @param out where the chat is printed
     * @return {@code false} if the chat had to stop because it could not be stored
     * @throws IOException if the input cannot be read
     */
    static boolean chat(SessionAgent agent, BufferedReader in, PrintStream out) throws IOException {
        Subscription events = agent.subscribe(event -> print(event, out));
        Subscription compactions = agent.subscribeCompaction(event -> print(event, out));
        try {
            return readAndReply(agent, in, out);
        } finally {
            events.close();
            compactions.close();
        }
    }

    private static boolean readAndReply(SessionAgent agent, BufferedReader in, PrintStream out) throws IOException {
        while (true) {
            out.print("> ");
            out.flush();
            String line = in.readLine();
            if (line == null || line.strip().equals("/quit")) {
                return true;
            }
            if (line.strip().equals("/compact")) {
                compact(agent);
            } else if (!line.isBlank() && !send(agent, line, out)) {
                return false;
            }
        }
    }

    private static boolean send(SessionAgent agent, String text, PrintStream out) {
        try {
            agent.prompt(text).join();
        } catch (CompletionException e) {
            // The store failed, or the same chat was continued by another process.
            out.println("The chat could not be stored: " + e.getCause().getMessage()
                    + ". Start it again to go on from what is stored.");
            return false;
        }
        String error = agent.state().errorMessage();
        if (error != null) {
            out.println("error: " + error);
        }
        return true;
    }

    private static void compact(SessionAgent agent) {
        try {
            agent.compact(null);
        } catch (CompactionException e) {
            // Printed with the compaction's end event.
        }
    }

    private static void print(AgentEvent event, PrintStream out) {
        switch (event) {
            case AgentEvent.MessageUpdate update
                    when update.assistantEvent() instanceof AssistantEvent.TextDelta text -> {
                out.print(text.delta());
                out.flush();
            }
            case AgentEvent.MessageUpdate update when update.assistantEvent() instanceof AssistantEvent.TextEnd ->
                    out.println();
            case AgentEvent.ToolExecutionStart start -> out.println("[" + start.toolName() + " " + start.args() + "]");
            default -> { }
        }
    }

    private static void print(CompactionEvent event, PrintStream out) {
        if (event instanceof CompactionEvent.End end) {
            out.println(end.result() != null ? "[summarized the chat so far:\n" + end.result().summary() + "]"
                    : "[" + end.errorMessage() + "]");
        }
    }

    private static Arguments parse(String[] args) {
        @Nullable String model = null;
        String chat = "demo";
        String customer = "Ann";
        for (int i = 0; i < args.length; i++) {
            if (args[i].equals("--chat") && i + 1 < args.length) {
                chat = args[++i];
            } else if (args[i].equals("--customer") && i + 1 < args.length) {
                customer = args[++i];
            } else if (model == null && !args[i].startsWith("-")) {
                model = args[i];
            } else {
                throw usage("Unexpected argument: " + args[i]);
            }
        }
        if (!FileSessionStore.isValidId(chat)) {
            throw usage("Invalid chat id: " + chat);
        }
        return new Arguments(model, chat, customer);
    }

    /** Ends the program; the returned exception only lets callers write {@code throw usage(...)}. */
    private static IllegalStateException usage(String problem) {
        System.err.println(problem);
        System.err.println("Usage: chat-agent [provider/model] [--chat <id>] [--customer <name>]");
        System.exit(2);
        return new IllegalStateException(problem);
    }
}
