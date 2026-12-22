package com.goodspb.piji.coding.extension;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Starts a fake extension process for tests: a single-file Java program run by the JDK's source launcher, with
 * piji's class path so it can use Jackson. It speaks the extension protocol without piji's help.
 */
final class FakeExtensions {

    /**
     * The program. Its first argument picks a behavior: {@code normal}, {@code silent} (never answers
     * {@code initialize}), {@code bad} (answers with a malformed declaration) or {@code crash} (exits on the
     * first tool call after writing to standard error).
     *
     * <p>In {@code normal} it declares the tools {@code shout} (upper-cases {@code text}, after a progress update;
     * with a snippet and a guideline)
     * and {@code wait} (never answers), the commands {@code hello} (notifies), {@code ask} (sends its arguments
     * to the model) and {@code where} (notifies the model id from {@code context/get}), and the events
     * {@code agent_start}, {@code agent_end}, {@code tool_call} (blocks {@code text} "forbidden") and
     * {@code tool_result} (appends "!" to shout's text). On {@code agent_end} it notifies the events it got.
     */
    static final String SOURCE = """
            import java.io.BufferedReader;
            import java.io.InputStreamReader;
            import java.nio.charset.StandardCharsets;
            import java.util.ArrayDeque;
            import java.util.ArrayList;
            import java.util.Deque;
            import java.util.List;
            import tools.jackson.databind.JsonNode;
            import tools.jackson.databind.json.JsonMapper;
            import tools.jackson.databind.node.ObjectNode;

            public class FakeExtension {
                static final JsonMapper JSON = JsonMapper.builder().build();
                static final BufferedReader IN =
                        new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
                static final Deque<JsonNode> QUEUED = new ArrayDeque<>();
                static final List<String> EVENTS = new ArrayList<>();
                static String mode;
                static long nextId = 1;

                public static void main(String[] args) throws Exception {
                    mode = args[0];
                    JsonNode message;
                    while ((message = next()) != null) {
                        handle(message);
                    }
                }

                static JsonNode next() throws Exception {
                    if (!QUEUED.isEmpty()) {
                        return QUEUED.removeFirst();
                    }
                    String line = IN.readLine();
                    return line == null ? null : JSON.readTree(line);
                }

                static void handle(JsonNode message) throws Exception {
                    String method = message.path("method").asString("");
                    JsonNode params = message.path("params");
                    JsonNode id = message.get("id");
                    switch (method) {
                        case "initialize" -> initialize(id, params);
                        case "tool/execute" -> execute(id, params);
                        case "command/run" -> command(id, params);
                        case "tool_call" -> respond(id, params.path("input").path("text").asString("")
                                .equals("forbidden") ? JSON.createObjectNode().put("block", "no forbidden text")
                                : JSON.nullNode());
                        case "tool_result" -> toolResult(id, params);
                        case "event" -> event(params.path("event"));
                        case "shutdown" -> System.exit(0);
                        default -> { }
                    }
                }

                static void initialize(JsonNode id, JsonNode params) throws Exception {
                    if (mode.equals("silent")) {
                        return;
                    }
                    if (mode.equals("bad")) {
                        respond(id, JSON.readTree("{\\"tools\\": \\"none\\"}"));
                        return;
                    }
                    respond(id, JSON.readTree(\"""
                            {"tools": [
                              {"name": "shout", "description": "Upper-cases text",
                               "snippet": "Upper-case text", "guidelines": ["Shout only when asked."],
                               "parameters": {"type": "object", "properties": {"text": {"type": "string"}}}},
                              {"name": "wait", "label": "Wait", "description": "Never answers",
                               "parameters": {"type": "object"}}],
                             "commands": [{"name": "hello", "description": "Say hello"},
                                          {"name": "ask", "description": "Ask the model"},
                                          {"name": "where"}],
                             "events": ["agent_start", "agent_end", "tool_call", "tool_result"]}
                            \"""));
                }

                static void execute(JsonNode id, JsonNode params) throws Exception {
                    if (mode.equals("crash")) {
                        System.err.println("boom: " + params.path("name").asString());
                        System.exit(3);
                    }
                    if (params.path("name").asString().equals("wait")) {
                        return;
                    }
                    String text = params.path("args").path("text").asString("");
                    ObjectNode update = JSON.createObjectNode().put("toolCallId",
                            params.path("toolCallId").asString());
                    update.set("partial", JSON.readTree("{\\"content\\": [{\\"type\\": \\"text\\", \\"text\\": \\"...\\"}]}"));
                    send(JSON.createObjectNode().put("jsonrpc", "2.0").put("method", "tool/update")
                            .set("params", update));
                    ObjectNode result = JSON.createObjectNode();
                    result.putArray("content").addObject().put("type", "text").put("text", text.toUpperCase());
                    result.putObject("details").put("length", text.length());
                    respond(id, result);
                }

                static void command(JsonNode id, JsonNode params) throws Exception {
                    String args = params.path("args").asString("");
                    switch (params.path("name").asString()) {
                        case "hello" -> call("notify", JSON.createObjectNode().put("message", "hello " + args));
                        case "ask" -> call("sendUserMessage", JSON.createObjectNode().put("text", args));
                        case "where" -> {
                            JsonNode context = call("context/get", JSON.createObjectNode());
                            call("notify", JSON.createObjectNode().put("message",
                                    "model " + context.path("model").path("id").asString()
                                            + " idle " + context.path("isIdle").asBoolean()));
                        }
                        default -> { }
                    }
                    respond(id, JSON.nullNode());
                }

                static void toolResult(JsonNode id, JsonNode params) throws Exception {
                    if (!params.path("toolName").asString().equals("shout")) {
                        respond(id, JSON.nullNode());
                        return;
                    }
                    String text = params.path("result").path("content").path(0).path("text").asString();
                    ObjectNode replacement = JSON.createObjectNode();
                    replacement.putArray("content").addObject().put("type", "text").put("text", text + "!");
                    respond(id, replacement);
                }

                static void event(JsonNode event) throws Exception {
                    String type = event.path("type").asString();
                    EVENTS.add(type);
                    if (type.equals("agent_end")) {
                        call("notify", JSON.createObjectNode().put("message", "events " + String.join(",", EVENTS)));
                    }
                }

                /** Sends a request to piji and waits for its answer, keeping what else arrives for later. */
                static JsonNode call(String method, JsonNode params) throws Exception {
                    long id = nextId++;
                    send(JSON.createObjectNode().put("jsonrpc", "2.0").put("id", id).put("method", method)
                            .set("params", params));
                    while (true) {
                        String line = IN.readLine();
                        if (line == null) {
                            System.exit(0);
                        }
                        JsonNode message = JSON.readTree(line);
                        if (!message.has("method") && message.path("id").asLong() == id) {
                            if (message.has("error")) {
                                throw new IllegalStateException(message.path("error").toString());
                            }
                            return message.path("result");
                        }
                        QUEUED.addLast(message);
                    }
                }

                static void respond(JsonNode id, JsonNode result) {
                    ObjectNode message = JSON.createObjectNode().put("jsonrpc", "2.0");
                    message.set("id", id);
                    message.set("result", result);
                    send(message);
                }

                static synchronized void send(JsonNode message) {
                    System.out.println(message.toString());
                    System.out.flush();
                }
            }
            """;

    private FakeExtensions() {}

    /**
     * Writes the program into a directory and returns how to start it.
     *
     * @param dir a scratch directory; the process runs in it
     * @param mode the behavior
     * @return the configuration
     */
    static ProcessExtension.Config config(Path dir, String mode) throws IOException {
        Path source = dir.resolve("FakeExtension.java");
        if (!Files.exists(source)) {
            Files.writeString(source, SOURCE);
        }
        var classPath = new ArrayList<String>();
        for (String property : List.of("java.class.path", "jdk.module.path")) {
            String value = System.getProperty(property);
            if (value != null && !value.isEmpty()) {
                classPath.add(value);
            }
        }
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        return new ProcessExtension.Config(List.of(java.toString(), "-cp", String.join(File.pathSeparator, classPath),
                source.getFileName().toString(), mode), dir);
    }
}
