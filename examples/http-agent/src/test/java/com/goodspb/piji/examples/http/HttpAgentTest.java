package com.goodspb.piji.examples.http;

import static org.assertj.core.api.Assertions.assertThat;

import com.goodspb.piji.ai.PijiAi;
import com.goodspb.piji.ai.provider.FauxProvider;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Timeout(value = 30, unit = TimeUnit.SECONDS)
class HttpAgentTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-22T06:30:00Z"), ZoneOffset.UTC);

    private final HttpClient client = HttpClient.newHttpClient();
    private HttpAgent server;

    private record Event(String name, JsonNode data) {}

    @BeforeEach
    void start() throws Exception {
        startWith(Duration.ZERO);
    }

    private void startWith(Duration chunkDelay) throws Exception {
        if (server != null) {
            server.close();
        }
        var ai = PijiAi.builder().provider(OfflineModel.provider(chunkDelay)).build();
        server = HttpAgent.start(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0),
                HttpAgent.agents(ai, FauxProvider.SCRIPTED, CLOCK));
    }

    @AfterEach
    void stop() {
        server.close();
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + server.port() + path);
    }

    private HttpResponse<String> send(String method, String path, String body) throws Exception {
        var request = HttpRequest.newBuilder(uri(path))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body))
                .build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private String newSession() throws Exception {
        HttpResponse<String> created = send("POST", "/sessions", null);
        assertThat(created.statusCode()).isEqualTo(201);
        return JSON.readTree(created.body()).path("id").asString();
    }

    private HttpResponse<InputStream> post(String path, String body) throws Exception {
        var request = HttpRequest.newBuilder(uri(path)).POST(HttpRequest.BodyPublishers.ofString(body)).build();
        return client.send(request, HttpResponse.BodyHandlers.ofInputStream());
    }

    private static List<Event> events(InputStream body) throws Exception {
        var events = new ArrayList<Event>();
        try (var reader = new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8))) {
            String name = null;
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("event: ")) {
                    name = line.substring("event: ".length());
                } else if (line.startsWith("data: ")) {
                    events.add(new Event(name, JSON.readTree(line.substring("data: ".length()))));
                }
            }
        }
        return events;
    }

    private static String text(List<Event> events) {
        var text = new StringBuilder();
        events.stream().filter(event -> event.name().equals("text_delta"))
                .forEach(event -> text.append(event.data().path("delta").asString()));
        return text.toString();
    }

    @Test
    void aMessageStreamsTheToolCallAndTheReplyThenTheTranscriptHasThem() throws Exception {
        String id = newSession();

        HttpResponse<InputStream> response = post("/sessions/" + id + "/messages",
                "{\"text\": \"What time is it in Asia/Tokyo?\"}");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Type")).hasValue("text/event-stream; charset=utf-8");
        List<Event> events = events(response.body());
        assertThat(events).extracting(Event::name).startsWith("tool_start", "tool_end").endsWith("done");
        assertThat(events.getFirst().data().path("args").path("timezone").asString()).isEqualTo("Asia/Tokyo");
        String time = "2026-12-22 15:30:00 Tuesday (Asia/Tokyo, UTC+09:00)";
        assertThat(events.get(1).data().path("text").asString()).isEqualTo(time);
        assertThat(text(events)).isEqualTo("(offline demo) It is " + time + ".");
        assertThat(events.getLast().data().path("stopReason").asString()).isEqualTo("stop");

        JsonNode transcript = JSON.readTree(send("GET", "/sessions/" + id, null).body()).path("messages");
        assertThat(transcript).extracting(message -> message.path("role").asString())
                .containsExactly("user", "assistant", "toolResult", "assistant");
        assertThat(transcript.get(1).path("toolCalls").get(0).path("name").asString()).isEqualTo("current_time");
        assertThat(transcript.get(3).path("text").asString()).isEqualTo("(offline demo) It is " + time + ".");
    }

    @Test
    void aConversationKeepsItsHistory() throws Exception {
        String id = newSession();

        events(post("/sessions/" + id + "/messages", "{\"text\": \"hello\"}").body());
        List<Event> second = events(post("/sessions/" + id + "/messages", "{\"text\": \"again\"}").body());

        assertThat(text(second)).isEqualTo("(offline demo) You said: again");
        JsonNode transcript = JSON.readTree(send("GET", "/sessions/" + id, null).body()).path("messages");
        assertThat(transcript).hasSize(4);
    }

    @Test
    void badRequestsGetJsonErrors() throws Exception {
        String id = newSession();

        assertThat(send("POST", "/sessions/nope/messages", "{\"text\": \"hi\"}").statusCode()).isEqualTo(404);
        HttpResponse<String> notJson = send("POST", "/sessions/" + id + "/messages", "hi");
        assertThat(notJson.statusCode()).isEqualTo(400);
        assertThat(JSON.readTree(notJson.body()).path("error").asString()).isEqualTo("The request body is not JSON");
        assertThat(send("POST", "/sessions/" + id + "/messages", "{\"text\": \" \"}").statusCode()).isEqualTo(400);
        String large = "{\"text\": \"" + "x".repeat(Routes.MAX_BODY_BYTES) + "\"}";
        assertThat(send("POST", "/sessions/" + id + "/messages", large).statusCode()).isEqualTo(413);
        assertThat(send("PUT", "/sessions/" + id, "{}").statusCode()).isEqualTo(405);
        assertThat(send("GET", "/other", null).statusCode()).isEqualTo(404);
        assertThat(send("DELETE", "/sessions/" + id, null).statusCode()).isEqualTo(204);
        assertThat(send("GET", "/sessions/" + id, null).statusCode()).isEqualTo(404);
    }

    @Test
    void aBusySessionRefusesAnotherMessageAndAnAbortEndsTheRun() throws Exception {
        startWith(Duration.ofMillis(200));
        String id = newSession();
        HttpResponse<InputStream> running = post("/sessions/" + id + "/messages",
                "{\"text\": \"a long message to echo slowly, chunk by chunk\"}");

        HttpResponse<String> refused = send("POST", "/sessions/" + id + "/messages", "{\"text\": \"more\"}");
        assertThat(refused.statusCode()).isEqualTo(409);
        assertThat(send("POST", "/sessions/" + id + "/abort", null).statusCode()).isEqualTo(204);

        List<Event> events = events(running.body());
        assertThat(events.getLast().name()).isEqualTo("done");
        assertThat(events.getLast().data().path("stopReason").asString()).isEqualTo("aborted");
    }

    @Test
    void theChatPageIsServedAtTheRoot() throws Exception {
        HttpResponse<String> page = send("GET", "/", null);

        assertThat(page.statusCode()).isEqualTo(200);
        assertThat(page.headers().firstValue("Content-Type")).hasValue("text/html; charset=utf-8");
        assertThat(page.body()).contains("<title>piji http-agent</title>");
    }

    @Test
    void anUnknownTimeZoneIsAToolError() {
        var tool = new CurrentTimeTool(CLOCK);

        var result = tool.execute("c1", JSON.createObjectNode().put("timezone", "Mars/Olympus"), null);

        assertThat(result.isError()).isTrue();
        assertThat(result.text()).startsWith("Unknown time zone: Mars/Olympus");
        assertThat(tool.execute("c2", JSON.createObjectNode(), null).text())
                .isEqualTo("2026-12-22 06:30:00 Tuesday (UTC, UTC+00:00)");
    }
}
