package com.goodspb.piji.examples.extension;

import com.goodspb.piji.agent.AgentEvent;
import com.goodspb.piji.coding.extension.ExtensionApi;
import com.goodspb.piji.coding.extension.PijiExtension;
import com.goodspb.piji.coding.extension.ToolCallDecision;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * An extension that uses each part of {@link ExtensionApi} once:
 *
 * <ul>
 *   <li>a {@code todo} tool the model keeps its task list with;
 *   <li>a {@code /todos} command that shows the list;
 *   <li>a guard that blocks {@code rm -rf} in bash commands;
 *   <li>a counter that reports the turns and tool calls of each run.
 * </ul>
 *
 * Each session gets its own list, since {@link #register} runs once per session.
 */
public final class TodoExtension implements PijiExtension {

    @Override
    public void register(ExtensionApi api) {
        var todos = new TodoList();
        api.registerTool(new TodoTool(todos));

        api.registerCommand("todos", "Show the todo list", (args, ctx) -> ctx.notify(todos.render()));

        api.onToolCall((call, ctx) -> call.toolName().equals("bash")
                && isRmRf(call.input().path("command").asString(""))
                ? ToolCallDecision.block("rm -rf is blocked by the todo extension; delete files one by one")
                : ToolCallDecision.allow());

        var turns = new AtomicInteger();
        var toolCalls = new AtomicInteger();
        api.on(AgentEvent.AgentStart.class, (event, ctx) -> {
            turns.set(0);
            toolCalls.set(0);
        });
        api.on(AgentEvent.TurnEnd.class, (event, ctx) -> {
            turns.incrementAndGet();
            toolCalls.addAndGet(event.toolResults().size());
        });
        api.on(AgentEvent.AgentEnd.class, (event, ctx) ->
                ctx.notify("[todo] " + turns.get() + " turns, " + toolCalls.get() + " tool calls, "
                        + todos.open() + " open todos"));
    }

    @Override
    public String name() {
        return "todo";
    }

    /**
     * Returns whether a command runs {@code rm} with both the recursive and the force flag, such as
     * {@code rm -rf build} or {@code rm -r -f build}. A simple check for an example, not a sandbox.
     */
    static boolean isRmRf(String command) {
        List<String> words = List.of(command.trim().split("[\\s;&|]+"));
        for (int i = 0; i < words.size(); i++) {
            if (!words.get(i).equals("rm")) {
                continue;
            }
            boolean recursive = false;
            boolean force = false;
            for (int j = i + 1; j < words.size() && words.get(j).startsWith("-"); j++) {
                String flag = words.get(j);
                boolean longFlag = flag.startsWith("--");
                recursive |= longFlag ? flag.equals("--recursive") : flag.contains("r") || flag.contains("R");
                force |= longFlag ? flag.equals("--force") : flag.contains("f");
            }
            if (recursive && force) {
                return true;
            }
        }
        return false;
    }
}
