package com.goodspb.piji.ai.internal;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.UnaryOperator;
import org.jspecify.annotations.Nullable;

/**
 * Chooses the HTTP proxy from environment variables, with the rules of undici's {@code EnvHttpProxyAgent},
 * which pi uses: {@code HTTP_PROXY} for {@code http} URLs, {@code HTTPS_PROXY} for {@code https} URLs
 * ({@code HTTP_PROXY} when it is not set), and {@code NO_PROXY} for hosts to reach directly. Lower-case
 * names win over upper-case ones.
 *
 * <p>Two differences: loopback hosts are always reached directly, as the JDK's default selector does, so
 * local models keep working with a proxy set; and only plain {@code http://} proxies are supported, since
 * that is what {@link HttpClient} can tunnel through. Other schemes are ignored with a warning, and proxy
 * credentials are not sent.
 */
public final class EnvProxySelector extends ProxySelector {

    private static final System.Logger LOG = System.getLogger(EnvProxySelector.class.getName());

    private final @Nullable InetSocketAddress httpProxy;
    private final @Nullable InetSocketAddress httpsProxy;
    private final NoProxy noProxy;

    private EnvProxySelector(
            @Nullable InetSocketAddress httpProxy, @Nullable InetSocketAddress httpsProxy, NoProxy noProxy) {
        this.httpProxy = httpProxy;
        this.httpsProxy = httpsProxy;
        this.noProxy = noProxy;
    }

    /**
     * Returns a selector for the proxy variables in the environment, or {@code fallback} when none is set.
     *
     * @param env reads an environment variable
     * @param fallback the selector to use without proxy variables, such as the JVM default
     * @return the selector
     */
    public static ProxySelector fromEnv(UnaryOperator<@Nullable String> env, ProxySelector fallback) {
        @Nullable String httpValue = first(env, "http_proxy", "HTTP_PROXY");
        @Nullable String httpsValue = first(env, "https_proxy", "HTTPS_PROXY");
        if (httpValue == null && httpsValue == null) {
            return fallback;
        }
        @Nullable InetSocketAddress http = httpValue == null ? null : parseProxy(httpValue);
        @Nullable InetSocketAddress https = httpsValue == null ? http : parseProxy(httpsValue);
        return new EnvProxySelector(http, https, NoProxy.parse(first(env, "no_proxy", "NO_PROXY")));
    }

    /**
     * Returns the selector for the process environment, falling back to the JVM default selector.
     *
     * @return the selector
     */
    public static ProxySelector system() {
        @Nullable ProxySelector jvmDefault = ProxySelector.getDefault();
        return fromEnv(System::getenv, jvmDefault == null ? HttpClient.Builder.NO_PROXY : jvmDefault);
    }

    @Override
    public List<Proxy> select(URI uri) {
        Objects.requireNonNull(uri, "uri");
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        @Nullable InetSocketAddress proxy = switch (scheme) {
            case "http", "ws" -> httpProxy;
            case "https", "wss" -> httpsProxy;
            default -> null;
        };
        @Nullable String host = host(uri);
        if (proxy == null || host == null || isLoopback(host) || noProxy.matches(host, port(uri, scheme))) {
            return List.of(Proxy.NO_PROXY);
        }
        return List.of(new Proxy(Proxy.Type.HTTP, proxy));
    }

    @Override
    public void connectFailed(URI uri, SocketAddress address, IOException e) {
        // The request fails with its own error; there is no other proxy to try.
    }

    private static @Nullable String first(UnaryOperator<@Nullable String> env, String lower, String upper) {
        for (String name : List.of(lower, upper)) {
            @Nullable String value = env.apply(name);
            if (value != null && !value.isBlank()) {
                return value.strip();
            }
        }
        return null;
    }

    /** Parses {@code http://host:port}; a value without a scheme is taken as {@code http}. */
    static @Nullable InetSocketAddress parseProxy(String value) {
        URI uri;
        try {
            uri = URI.create(value.contains("://") ? value : "http://" + value);
        } catch (IllegalArgumentException e) {
            LOG.log(System.Logger.Level.WARNING, "Ignoring invalid proxy URL: " + value);
            return null;
        }
        if (!"http".equalsIgnoreCase(uri.getScheme())) {
            LOG.log(System.Logger.Level.WARNING,
                    "Ignoring proxy " + value + ": only http:// proxies are supported");
            return null;
        }
        @Nullable String host = host(uri);
        if (host == null) {
            LOG.log(System.Logger.Level.WARNING, "Ignoring proxy URL without a host: " + value);
            return null;
        }
        if (uri.getUserInfo() != null) {
            LOG.log(System.Logger.Level.WARNING,
                    "Proxy credentials are not supported; connecting to " + host + " without them");
        }
        return InetSocketAddress.createUnresolved(host, uri.getPort() == -1 ? 80 : uri.getPort());
    }

    /** The lower-case host without IPv6 brackets. */
    private static @Nullable String host(URI uri) {
        @Nullable String host = uri.getHost();
        if (host == null || host.isEmpty()) {
            return null;
        }
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1);
        }
        return host.toLowerCase(Locale.ROOT);
    }

    private static int port(URI uri, String scheme) {
        if (uri.getPort() != -1) {
            return uri.getPort();
        }
        return scheme.equals("https") || scheme.equals("wss") ? 443 : 80;
    }

    private static boolean isLoopback(String host) {
        return host.equals("localhost") || host.endsWith(".localhost") || host.startsWith("127.")
                || host.equals("::1");
    }

    /** The parsed {@code NO_PROXY} list: comma- or space-separated hosts, each with an optional port. */
    private record NoProxy(boolean all, List<Entry> entries) {

        private record Entry(String host, int port) {}

        static NoProxy parse(@Nullable String value) {
            if (value == null) {
                return new NoProxy(false, List.of());
            }
            var entries = new ArrayList<Entry>();
            for (String raw : value.toLowerCase(Locale.ROOT).split("[,\\s]+")) {
                if (raw.isEmpty()) {
                    continue;
                }
                if (raw.equals("*")) {
                    return new NoProxy(true, List.of());
                }
                entries.add(entry(raw));
            }
            return new NoProxy(false, List.copyOf(entries));
        }

        private static Entry entry(String raw) {
            String host = raw;
            int port = -1;
            int colon = host.lastIndexOf(':');
            boolean bracketed = host.startsWith("[");
            // A colon is a port separator unless it is part of an unbracketed IPv6 address.
            if (colon > 0 && (bracketed ? host.indexOf(']') < colon : host.indexOf(':') == colon)) {
                try {
                    port = Integer.parseInt(host.substring(colon + 1));
                    host = host.substring(0, colon);
                } catch (NumberFormatException e) {
                    // Not a port: keep the whole value as the host.
                }
            }
            if (host.startsWith("[") && host.endsWith("]")) {
                host = host.substring(1, host.length() - 1);
            }
            if (host.startsWith("*")) {
                host = host.substring(1);
            }
            if (host.startsWith(".")) {
                host = host.substring(1);
            }
            return new Entry(host, port);
        }

        boolean matches(String host, int port) {
            if (all) {
                return true;
            }
            for (Entry entry : entries) {
                boolean portMatches = entry.port() == -1 || entry.port() == port;
                boolean hostMatches = host.equals(entry.host()) || host.endsWith("." + entry.host());
                if (portMatches && hostMatches && !entry.host().isEmpty()) {
                    return true;
                }
            }
            return false;
        }
    }
}
