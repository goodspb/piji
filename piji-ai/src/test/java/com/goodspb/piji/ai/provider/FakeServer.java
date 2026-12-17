package com.goodspb.piji.ai.provider;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** A local HTTP server that answers each request with the next queued reply and records the requests. */
final class FakeServer implements AutoCloseable {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final HttpServer server;
    private final LinkedBlockingQueue<Reply> replies = new LinkedBlockingQueue<>();
    private final List<Recorded> requests = new CopyOnWriteArrayList<>();

    FakeServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", this::handle);
        server.start();
    }

    String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /** Queues a {@code 200} SSE reply with the contents of a fixture file. */
    FakeServer fixture(String name) {
        return reply(new Reply(200, Map.of("content-type", "text/event-stream"), read(name), null));
    }

    /** Queues a reply with the given status and body. */
    FakeServer status(int status, String body, Map<String, String> headers) {
        return reply(new Reply(status, headers, body.getBytes(StandardCharsets.UTF_8), null));
    }

    /** Queues a {@code 200} SSE reply that sends {@code head} and then waits until {@code release}. */
    FakeServer stalled(String head, CountDownLatch release) {
        return reply(new Reply(
                200, Map.of("content-type", "text/event-stream"), head.getBytes(StandardCharsets.UTF_8), release));
    }

    List<Recorded> requests() {
        return List.copyOf(requests);
    }

    Recorded lastRequest() {
        return requests.getLast();
    }

    private FakeServer reply(Reply reply) {
        replies.add(reply);
        return this;
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            byte[] body = exchange.getRequestBody().readAllBytes();
            requests.add(new Recorded(
                    exchange.getRequestMethod(),
                    exchange.getRequestURI().getPath(),
                    exchange.getRequestHeaders(),
                    body.length == 0 ? null : JSON.readTree(body)));
            Reply reply = replies.poll();
            if (reply == null) {
                exchange.sendResponseHeaders(500, -1);
                return;
            }
            reply.headers().forEach((key, value) -> exchange.getResponseHeaders().add(key, value));
            exchange.sendResponseHeaders(reply.status(), reply.release() == null ? reply.body().length : 0);
            OutputStream out = exchange.getResponseBody();
            out.write(reply.body());
            out.flush();
            if (reply.release() != null) {
                try {
                    reply.release().await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        } catch (IOException e) {
            // The client went away, as a cancelled request does.
        }
    }

    private static byte[] read(String name) {
        String path = "/fixtures/anthropic-messages/" + name;
        try (InputStream in = FakeServer.class.getResourceAsStream(path)) {
            if (in == null) {
                throw new IllegalArgumentException("No fixture " + path);
            }
            return in.readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public void close() {
        server.stop(0);
    }

    record Reply(int status, Map<String, String> headers, byte[] body, CountDownLatch release) {}

    record Recorded(String method, String path, Map<String, List<String>> headers, JsonNode body) {

        String header(String name) {
            for (var entry : headers.entrySet()) {
                if (entry.getKey().equalsIgnoreCase(name)) {
                    return entry.getValue().getFirst();
                }
            }
            return null;
        }
    }
}
