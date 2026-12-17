package com.goodspb.piji.ai.provider;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * A local HTTP/1.1 server that answers each request with the next queued reply and records the requests.
 *
 * <p>Built on a plain {@link ServerSocket} rather than {@code com.sun.net.httpserver}, which lives in the
 * {@code jdk.httpserver} module that the module under test does not read. It understands just enough HTTP
 * for the providers: a request line, headers and a {@code Content-Length} body. Every reply closes the
 * connection, and streamed replies end when it closes.
 */
final class FakeServer implements AutoCloseable {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final String fixtureDir;
    private final ServerSocket socket;
    private final LinkedBlockingQueue<Reply> replies = new LinkedBlockingQueue<>();
    private final List<Recorded> requests = new CopyOnWriteArrayList<>();

    /** Creates a server that reads fixtures from {@code /fixtures/<fixtureDir>/}. */
    FakeServer(String fixtureDir) throws IOException {
        this.fixtureDir = fixtureDir;
        this.socket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        Thread.ofVirtual().name("fake-server").start(this::acceptLoop);
    }

    String baseUrl() {
        return "http://127.0.0.1:" + socket.getLocalPort();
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

    private void acceptLoop() {
        while (!socket.isClosed()) {
            try {
                Socket connection = socket.accept();
                Thread.ofVirtual().start(() -> handle(connection));
            } catch (IOException e) {
                // Closed by close().
            }
        }
    }

    private void handle(Socket connection) {
        try (connection) {
            var in = new BufferedInputStream(connection.getInputStream());
            String requestLine = readLine(in);
            if (requestLine == null || requestLine.isEmpty()) {
                return;
            }
            Map<String, List<String>> headers = readHeaders(in);
            String length = first(headers, "content-length");
            byte[] body = length == null ? new byte[0] : in.readNBytes(Integer.parseInt(length.strip()));
            String[] parts = requestLine.split(" ");
            requests.add(new Recorded(parts[0], parts[1], headers, body.length == 0 ? null : JSON.readTree(body)));

            Reply reply = replies.poll();
            OutputStream out = connection.getOutputStream();
            if (reply == null) {
                out.write("HTTP/1.1 500 No reply queued\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                        .getBytes(StandardCharsets.US_ASCII));
                return;
            }
            var head = new StringBuilder("HTTP/1.1 ").append(reply.status()).append(" Fake\r\n");
            reply.headers().forEach((key, value) -> head.append(key).append(": ").append(value).append("\r\n"));
            if (reply.release() == null) {
                head.append("Content-Length: ").append(reply.body().length).append("\r\n");
            }
            head.append("Connection: close\r\n\r\n");
            out.write(head.toString().getBytes(StandardCharsets.US_ASCII));
            out.write(reply.body());
            out.flush();
            if (reply.release() != null) {
                reply.release().await(10, TimeUnit.SECONDS);
            }
        } catch (IOException e) {
            // The client went away, as a cancelled request does.
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Reads a CRLF-terminated line; {@code null} at the end of the stream. */
    private static String readLine(InputStream in) throws IOException {
        var line = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') {
                byte[] bytes = line.toByteArray();
                int end = bytes.length > 0 && bytes[bytes.length - 1] == '\r' ? bytes.length - 1 : bytes.length;
                return new String(bytes, 0, end, StandardCharsets.UTF_8);
            }
            line.write(b);
        }
        return line.size() == 0 ? null : line.toString(StandardCharsets.UTF_8);
    }

    private static Map<String, List<String>> readHeaders(InputStream in) throws IOException {
        var headers = new LinkedHashMap<String, List<String>>();
        String line;
        while ((line = readLine(in)) != null && !line.isEmpty()) {
            int colon = line.indexOf(':');
            if (colon > 0) {
                headers.computeIfAbsent(line.substring(0, colon).strip().toLowerCase(Locale.ROOT),
                        key -> new ArrayList<>()).add(line.substring(colon + 1).strip());
            }
        }
        return headers;
    }

    private static String first(Map<String, List<String>> headers, String name) {
        List<String> values = headers.get(name.toLowerCase(Locale.ROOT));
        return values == null || values.isEmpty() ? null : values.getFirst();
    }

    private byte[] read(String name) {
        String path = "/fixtures/" + fixtureDir + "/" + name;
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
        try {
            socket.close();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    record Reply(int status, Map<String, String> headers, byte[] body, CountDownLatch release) {}

    /** A request as received; header names are lower case. */
    record Recorded(String method, String path, Map<String, List<String>> headers, JsonNode body) {

        String header(String name) {
            return first(headers, name);
        }
    }
}
