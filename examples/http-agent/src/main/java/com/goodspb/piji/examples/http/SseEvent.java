package com.goodspb.piji.examples.http;

import tools.jackson.databind.JsonNode;

/**
 * One server-sent event: {@code event: <name>} and a JSON {@code data} line.
 *
 * @param name the event name
 * @param data the payload
 */
record SseEvent(String name, JsonNode data) {

    /**
     * Formats the event as it goes on the wire, ending with the blank line that closes it.
     *
     * @return the frame
     */
    String frame() {
        return "event: " + name + "\ndata: " + data + "\n\n";
    }
}
