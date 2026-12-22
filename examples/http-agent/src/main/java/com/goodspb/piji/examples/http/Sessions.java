package com.goodspb.piji.examples.http;

import com.goodspb.piji.agent.Agent;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/** The conversations, in memory, each with its own {@link Agent}. They are lost when the server stops. */
final class Sessions {

    /** A conversation. {@code busy} is set while a request streams one of its runs. */
    record Session(String id, Agent agent, AtomicBoolean busy) {}

    private final Supplier<Agent> agents;
    private final int limit;
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();

    /**
     * Creates the store.
     *
     * @param agents makes a new agent for each conversation
     * @param limit how many conversations may exist at once
     */
    Sessions(Supplier<Agent> agents, int limit) {
        this.agents = agents;
        this.limit = limit;
    }

    /**
     * Starts a conversation.
     *
     * @return the conversation, or empty if there are already {@code limit} of them
     */
    synchronized Optional<Session> create() {
        if (sessions.size() >= limit) {
            return Optional.empty();
        }
        var session = new Session(UUID.randomUUID().toString(), agents.get(), new AtomicBoolean());
        sessions.put(session.id(), session);
        return Optional.of(session);
    }

    /**
     * Finds a conversation.
     *
     * @param id its id
     * @return the conversation, if it exists
     */
    Optional<Session> find(String id) {
        return Optional.ofNullable(sessions.get(id));
    }

    /**
     * Ends a conversation, aborting its run if one is going.
     *
     * @param id its id
     * @return whether it existed
     */
    boolean delete(String id) {
        Session session = sessions.remove(id);
        if (session == null) {
            return false;
        }
        session.agent().abort();
        return true;
    }
}
