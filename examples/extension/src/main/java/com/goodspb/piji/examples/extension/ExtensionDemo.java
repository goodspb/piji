package com.goodspb.piji.examples.extension;

import com.goodspb.piji.agent.AgentEvent;
import com.goodspb.piji.agent.LlmMessage;
import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.Model;
import com.goodspb.piji.ai.ModelRegistry;
import com.goodspb.piji.ai.PijiAi;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.provider.FauxProvider;
import com.goodspb.piji.coding.AgentSession;
import com.goodspb.piji.coding.SessionOptions;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.List;
import tools.jackson.databind.node.JsonNodeFactory;

/**
 * Runs a coding session with {@link TodoExtension}: one prompt, then the extension's {@code /todos} command.
 *
 * <p>Run it with {@code ./gradlew :examples:extension:run} to use a scripted faux model, or pass a model
 * reference and a prompt, such as
 * {@code --args="anthropic/claude-sonnet-5-5 'Plan how to add a README, as todos'"}, to use a real one; its
 * API key comes from the environment, such as {@code ANTHROPIC_API_KEY}. The session works in the current
 * directory and is not saved.
 */
public final class ExtensionDemo {

    static final String DEFAULT_PROMPT = "Clean the build directory, then plan the release as todos.";

    private ExtensionDemo() {}

    /**
     * Runs the demo.
     *
     * @param args an optional model reference such as {@code anthropic/claude-sonnet-5-5}, then an optional
     *     prompt
     */
    public static void main(String[] args) {
        String prompt = args.length > 1 ? args[1] : DEFAULT_PROMPT;
        PijiAi ai;
        Model model;
        if (args.length == 0) {
            ai = PijiAi.builder().provider(scriptedFaux()).build();
            model = FauxProvider.SCRIPTED;
        } else {
            ai = PijiAi.defaults();
            model = ModelRegistry.builtIn().find(args[0])
                    .orElseThrow(() -> new IllegalArgumentException("Unknown model: " + args[0]));
        }
        run(ai, model, Path.of("").toAbsolutePath(), prompt, System.out);
    }

    /**
     * Sends the prompt, printing tool calls and the answer, then runs {@code /todos}.
     *
     * @param ai the client
     * @param model the model
     * @param cwd the working directory
     * @param prompt the user's request
     * @param out where to print
     * @return the session, for inspection
     */
    static AgentSession run(PijiAi ai, Model model, Path cwd, String prompt, PrintStream out) {
        var session = AgentSession.create(SessionOptions.builder(model)
                .ai(ai)
                .cwd(cwd)
                .extensions(List.of(new TodoExtension()))
                .notifications(out::println)
                .extensionErrors(error -> out.println("error: " + error.message()))
                .build());
        session.subscribe(event -> {
            switch (event) {
                case AgentEvent.ToolExecutionEnd end -> out.println("tool " + end.toolName()
                        + (end.isError() ? " (error): " : ": ") + firstLine(end.result().text()));
                case AgentEvent.MessageEnd(LlmMessage(AssistantMessage reply)) when !reply.text().isEmpty() ->
                        out.println("assistant: " + reply.text());
                default -> { }
            }
        });
        out.println("user: " + prompt);
        session.prompt(prompt).join();
        out.println("/todos");
        session.runExtensionCommand("todos", "");
        return session;
    }

    private static String firstLine(String text) {
        int end = text.indexOf('\n');
        return end < 0 ? text : text.substring(0, end) + " ...";
    }

    /** A faux model that adds two todos and tries rm -rf, then answers. */
    static FauxProvider scriptedFaux() {
        var nodes = JsonNodeFactory.instance;
        return new FauxProvider().enqueue(
                FauxProvider.reply(StopReason.TOOL_USE,
                        FauxProvider.toolCall("bash", nodes.objectNode().put("command", "rm -rf build")),
                        FauxProvider.toolCall("todo", nodes.objectNode().put("action", "add").put("text", "Bump the version")),
                        FauxProvider.toolCall("todo", nodes.objectNode().put("action", "add").put("text", "Tag the release"))),
                FauxProvider.reply(StopReason.TOOL_USE,
                        FauxProvider.toolCall("todo", nodes.objectNode().put("action", "done").put("id", 1))),
                FauxProvider.text("I could not clean the build directory, but the release plan is in the todo list."));
    }
}
