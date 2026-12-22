package com.goodspb.piji.coding.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.JsonNodeFactory;

@Timeout(value = 10, unit = TimeUnit.SECONDS)
class JsonRpcConnectionTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final List<String> notifications = new CopyOnWriteArrayList<>();
    private OutputStream peerWrites;
    private BufferedReader peerReads;
    private JsonRpcConnection connection;

    @BeforeEach
    void connect() throws IOException {
        var toUs = new PipedInputStream(1 << 16);
        peerWrites = new PipedOutputStream(toUs);
        var fromUs = new PipedOutputStream();
        peerReads = new BufferedReader(new InputStreamReader(new PipedInputStream(fromUs, 1 << 16),
                StandardCharsets.UTF_8));
        connection = new JsonRpcConnection("test", toUs, fromUs, new JsonRpcConnection.Handler() {
            @Override
            public JsonNode request(String method, JsonNode params) {
                return switch (method) {
                    case "echo" -> params;
                    case "fail" -> throw new IllegalStateException("it failed");
                    default -> throw new JsonRpcConnection.RemoteException(JsonRpcConnection.METHOD_NOT_FOUND,
                            "Method not found: " + method);
                };
            }

            @Override
            public void notification(String method, JsonNode params) {
                notifications.add(method + " " + params);
            }
        }, () -> "peer gone");
        connection.start();
    }

    @AfterEach
    void close() {
        connection.close();
    }

    private void peerSends(String line) throws IOException {
        peerWrites.write((line + "\r\n").getBytes(StandardCharsets.UTF_8));
        peerWrites.flush();
    }

    private JsonNode peerReceives() throws IOException {
        return JSON.readTree(peerReads.readLine());
    }

    @Test
    void aRequestIsMatchedToItsResponseById() throws Exception {
        JsonRpcConnection.Call first = connection.request("one", JsonNodeFactory.instance.objectNode().put("n", 1));
        JsonRpcConnection.Call second = connection.request("two", JsonNodeFactory.instance.objectNode());
        JsonNode sentFirst = peerReceives();
        JsonNode sentSecond = peerReceives();

        assertThat(sentFirst.path("jsonrpc").asString()).isEqualTo("2.0");
        assertThat(sentFirst.path("method").asString()).isEqualTo("one");
        assertThat(sentFirst.path("params").path("n").asInt()).isEqualTo(1);
        peerSends("{\"jsonrpc\":\"2.0\",\"id\":" + sentSecond.path("id").asLong()
                + ",\"error\":{\"code\":-1,\"message\":\"no\"}}");
        peerSends("{\"jsonrpc\":\"2.0\",\"id\":" + sentFirst.path("id").asLong() + ",\"result\":{\"ok\":true}}");

        assertThat(first.result().get().path("ok").asBoolean()).isTrue();
        assertThatThrownBy(() -> second.result().get()).isInstanceOf(ExecutionException.class)
                .cause().isInstanceOf(JsonRpcConnection.RemoteException.class).hasMessage("no");
    }

    @Test
    void thePeersRequestsAreAnsweredAndBadLinesGetErrors() throws Exception {
        peerSends("{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"echo\",\"params\":{\"a\":1}}");
        peerSends("{\"jsonrpc\":\"2.0\",\"id\":\"x\",\"method\":\"fail\"}");
        peerSends("{\"jsonrpc\":\"2.0\",\"id\":8,\"method\":\"nope\"}");
        peerSends("not json");
        peerSends("{\"jsonrpc\":\"2.0\",\"method\":\"note\",\"params\":{\"b\":2}}");

        // A parse error is answered by the reader, requests by the dispatcher: the order may differ.
        var answers = new HashMap<String, JsonNode>();
        for (int i = 0; i < 4; i++) {
            JsonNode answer = peerReceives();
            answers.put(answer.path("id").isNull() ? "null" : answer.path("id").asString(), answer);
        }
        assertThat(answers.get("7").path("result").path("a").asInt()).isEqualTo(1);
        assertThat(answers.get("null").path("error").path("code").asInt()).isEqualTo(JsonRpcConnection.PARSE_ERROR);
        JsonNode failed = answers.get("x");
        assertThat(failed.path("error").path("code").asInt()).isEqualTo(JsonRpcConnection.INTERNAL_ERROR);
        assertThat(failed.path("error").path("message").asString()).isEqualTo("it failed");
        assertThat(answers.get("8").path("error").path("code").asInt())
                .isEqualTo(JsonRpcConnection.METHOD_NOT_FOUND);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (notifications.isEmpty() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(notifications).containsExactly("note {\"b\":2}");
    }

    @Test
    void theEndOfTheInputFailsPendingAndLaterRequests() throws Exception {
        JsonRpcConnection.Call pending = connection.request("slow", JsonNodeFactory.instance.objectNode());
        peerReceives();

        peerWrites.close();

        assertThatThrownBy(() -> pending.result().get()).cause().isInstanceOf(IOException.class)
                .hasMessage("peer gone");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!connection.isClosed() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(connection.isClosed()).isTrue();
        assertThatThrownBy(() -> connection.request("late", JsonNodeFactory.instance.objectNode()).result().get())
                .cause().hasMessage("peer gone");
    }
}
