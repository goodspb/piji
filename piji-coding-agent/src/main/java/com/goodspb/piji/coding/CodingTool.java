package com.goodspb.piji.coding;

import com.goodspb.piji.agent.AgentTool;
import java.util.List;

/** A tool that also contributes to the system prompt: a one-line summary and usage rules. */
public interface CodingTool extends AgentTool {

    /**
     * Returns a one-line summary for the system prompt's tool list.
     *
     * @return the summary, such as {@code Read file contents}
     */
    String snippet();

    /**
     * Returns rules for using this tool, for the system prompt's rules section; identical rules of different
     * tools are listed once.
     *
     * @return the rules, possibly empty
     */
    List<String> guidelines();
}
