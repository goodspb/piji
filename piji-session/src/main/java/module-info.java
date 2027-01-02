/**
 * Sessions for long-lived agents, on top of piji-agent.
 */
module com.goodspb.piji.session {
    requires transitive com.goodspb.piji.agent;
    requires static transitive org.jspecify;

    exports com.goodspb.piji.session;
}
