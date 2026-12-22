package com.goodspb.piji.examples.http;

import com.goodspb.piji.agent.Agent;
import com.goodspb.piji.agent.AgentOptions;
import com.goodspb.piji.ai.Model;
import com.goodspb.piji.ai.ModelRegistry;
import com.goodspb.piji.ai.PijiAi;
import com.goodspb.piji.ai.provider.FauxProvider;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Clock;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

/**
 * An agent served over HTTP with the JDK's own server: conversations live in memory and each reply streams as
 * server-sent events. It needs only piji-agent. Open {@code http://127.0.0.1:8080/} for a chat page, or see
 * {@link Routes} for the API.
 *
 * <p>The server listens on the loopback address only and has no authentication: put one in front of it before
 * serving anyone else.
 */
public final class HttpAgent implements AutoCloseable {

    /** The system prompt of every conversation. */
    static final String SYSTEM_PROMPT = "You are a demo assistant served over HTTP by piji. You can look up the "
            + "current time with the current_time tool. Keep answers short.";

    /** How many conversations may exist at once. */
    static final int SESSION_LIMIT = 100;

    private static final int DEFAULT_PORT = 8080;

    private final HttpServer server;
    private final ExecutorService executor;

    private HttpAgent(HttpServer server, ExecutorService executor) {
        this.server = server;
        this.executor = executor;
    }

    /**
     * Starts a server.
     *
     * @param address where to listen; port 0 picks a free one
     * @param agents makes the agent of each new conversation
     * @return the running server
     * @throws IOException if the address cannot be bound
     */
    static HttpAgent start(InetSocketAddress address, Supplier<Agent> agents) throws IOException {
        HttpServer server = HttpServer.create(address, 0);
        // A request may stream for minutes; a virtual thread each keeps that cheap.
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        server.setExecutor(executor);
        server.createContext("/", new Routes(new Sessions(agents, SESSION_LIMIT)));
        server.start();
        return new HttpAgent(server, executor);
    }

    /**
     * Makes agents that talk to a model and can tell the time.
     *
     * @param ai the client
     * @param model the model
     * @param clock the clock the time tool reads
     * @return the agent factory
     */
    static Supplier<Agent> agents(PijiAi ai, Model model, Clock clock) {
        AgentOptions options = AgentOptions.builder(model)
                .ai(ai)
                .systemPrompt(SYSTEM_PROMPT)
                .tools(List.of(new CurrentTimeTool(clock)))
                .build();
        return () -> new Agent(options);
    }

    /**
     * Returns the port the server listens on.
     *
     * @return the port
     */
    int port() {
        return server.getAddress().getPort();
    }

    /** Stops the server; streaming requests end. */
    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
    }

    /**
     * Runs the server until the process is stopped.
     *
     * @param args an optional model such as {@code anthropic/claude-sonnet-5-5}, whose API key comes from the
     *     environment, and an optional {@code --port <n>}; without a model, a scripted offline model answers
     * @throws IOException if the port cannot be bound
     */
    public static void main(String[] args) throws IOException {
        @Nullable String modelRef = null;
        int port = DEFAULT_PORT;
        for (int i = 0; i < args.length; i++) {
            if (args[i].equals("--port") && i + 1 < args.length) {
                port = port(args[++i]);
            } else if (modelRef == null && !args[i].startsWith("-")) {
                modelRef = args[i];
            } else {
                usage("Unexpected argument: " + args[i]);
            }
        }
        PijiAi ai;
        Model model;
        if (modelRef == null) {
            ai = PijiAi.builder().provider(OfflineModel.provider()).build();
            model = FauxProvider.SCRIPTED;
        } else {
            String ref = modelRef;
            ai = PijiAi.defaults();
            model = ModelRegistry.builtIn().find(ref).orElseGet(() -> {
                usage("Unknown model: " + ref);
                throw new IllegalStateException();
            });
        }
        var address = new InetSocketAddress(InetAddress.getLoopbackAddress(), port);
        HttpAgent server = start(address, agents(ai, model, Clock.systemDefaultZone()));
        Runtime.getRuntime().addShutdownHook(new Thread(server::close));
        System.out.println("piji http-agent with " + model.provider() + "/" + model.id() + " on http://"
                + address.getHostString() + ":" + server.port() + "/");
    }

    private static int port(String text) {
        try {
            int port = Integer.parseInt(text);
            if (port >= 0 && port <= 65_535) {
                return port;
            }
        } catch (NumberFormatException e) {
            // Reported below.
        }
        usage("Invalid port: " + text);
        throw new IllegalStateException();
    }

    private static void usage(String problem) {
        System.err.println(problem);
        System.err.println("Usage: http-agent [provider/model] [--port <n>]");
        System.exit(2);
    }
}
