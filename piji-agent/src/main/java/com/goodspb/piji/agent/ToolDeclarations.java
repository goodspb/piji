package com.goodspb.piji.agent;

import com.goodspb.piji.ai.Message;
import com.goodspb.piji.ai.SystemMessage;
import com.goodspb.piji.ai.Tool;
import com.goodspb.piji.ai.Transcripts;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Declares tool changes to the model, a port of Pi's {@code declareToolChanges}.
 *
 * <p>The agent's tools are what it can execute; the transcript's system messages declare what the model may
 * call. Before a request the difference becomes {@code toolsAdded} and {@code toolsRemoved} on a system
 * message, so replaying the transcript always yields exactly the agent's tools. If the pending messages
 * already hold a system message, its tool fields are replaced with the difference; otherwise a new system
 * message goes before the first pending message that is not a system message.
 */
final class ToolDeclarations {

    private ToolDeclarations() {}

    /**
     * Returns the pending messages with the tool changes declared.
     *
     * @param transcript the messages already in the transcript
     * @param tools the tools the agent can execute
     * @param pending the messages about to be added
     * @return {@code pending} itself when nothing changed, otherwise a new list
     */
    static List<AgentMessage> declare(List<AgentMessage> transcript, List<AgentTool> tools, List<AgentMessage> pending) {
        int systemIndex = lastSystemIndex(pending);
        List<AgentMessage> baseline = systemIndex < 0
                ? pending
                : replaceAt(pending, systemIndex, withTools(system(pending, systemIndex), List.of(), List.of()));

        var history = new ArrayList<Message>(AgentMessage.llmMessages(transcript));
        history.addAll(AgentMessage.llmMessages(baseline));
        List<Tool> declared = Transcripts.currentTools(history);
        List<Tool> wanted = tools.stream().map(AgentTool::definition).toList();
        List<Tool> added = added(declared, wanted);
        List<String> removed = removed(declared, wanted);
        boolean unchanged = added.isEmpty() && removed.isEmpty();

        if (systemIndex >= 0) {
            SystemMessage original = system(pending, systemIndex);
            if (unchanged && original.toolsAdded().isEmpty() && original.toolsRemoved().isEmpty()) {
                return pending;
            }
            return replaceAt(baseline, systemIndex, withTools(original, added, removed));
        }
        if (unchanged) {
            return pending;
        }
        var update = new SystemMessage("", new LinkedHashMap<>(), added, removed, Instant.now());
        int insertAt = firstNonSystemIndex(pending);
        var result = new ArrayList<AgentMessage>(pending.size() + 1);
        result.addAll(pending.subList(0, insertAt));
        result.add(AgentMessage.of(update));
        result.addAll(pending.subList(insertAt, pending.size()));
        return List.copyOf(result);
    }

    /** Tools that are new or whose definition changed, in the agent's order. */
    private static List<Tool> added(List<Tool> declared, List<Tool> wanted) {
        Map<String, Tool> before = byName(declared);
        return wanted.stream().filter(tool -> !tool.equals(before.get(tool.name()))).toList();
    }

    /** Names of tools that are gone or whose definition changed, in declaration order. */
    private static List<String> removed(List<Tool> declared, List<Tool> wanted) {
        Map<String, Tool> after = byName(wanted);
        return declared.stream()
                .filter(tool -> !tool.equals(after.get(tool.name())))
                .map(Tool::name)
                .toList();
    }

    private static Map<String, Tool> byName(List<Tool> tools) {
        var map = new LinkedHashMap<String, Tool>();
        tools.forEach(tool -> map.put(tool.name(), tool));
        return map;
    }

    private static int lastSystemIndex(List<AgentMessage> messages) {
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (isSystem(messages.get(i))) {
                return i;
            }
        }
        return -1;
    }

    private static int firstNonSystemIndex(List<AgentMessage> messages) {
        for (int i = 0; i < messages.size(); i++) {
            if (!isSystem(messages.get(i))) {
                return i;
            }
        }
        return messages.size();
    }

    private static boolean isSystem(AgentMessage message) {
        return message instanceof LlmMessage(SystemMessage system);
    }

    private static SystemMessage system(List<AgentMessage> messages, int index) {
        return (SystemMessage) ((LlmMessage) messages.get(index)).message();
    }

    private static SystemMessage withTools(SystemMessage message, List<Tool> added, List<String> removed) {
        return new SystemMessage(message.content(), message.sections(), added, removed, message.timestamp());
    }

    private static List<AgentMessage> replaceAt(List<AgentMessage> messages, int index, SystemMessage replacement) {
        var copy = new ArrayList<>(messages);
        copy.set(index, AgentMessage.of(replacement));
        return List.copyOf(copy);
    }
}
