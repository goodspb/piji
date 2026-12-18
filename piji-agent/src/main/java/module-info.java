/**
 * Agent runtime on top of piji-ai: the agent loop, the tool interface, hooks and events.
 */
module com.goodspb.piji.agent {
    requires transitive com.goodspb.piji.ai;
    requires static transitive org.jspecify;

    exports com.goodspb.piji.agent;
}
