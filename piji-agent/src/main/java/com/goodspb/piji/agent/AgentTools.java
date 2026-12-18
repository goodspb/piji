package com.goodspb.piji.agent;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Checks on tool lists. */
final class AgentTools {

    private AgentTools() {}

    /** Throws if two tools share a name, since the model calls tools by name. */
    static void requireUniqueNames(List<? extends AgentTool> tools) {
        Set<String> names = new HashSet<>();
        for (AgentTool tool : tools) {
            if (!names.add(tool.name())) {
                throw new IllegalArgumentException("Duplicate tool name: " + tool.name());
            }
        }
    }
}
