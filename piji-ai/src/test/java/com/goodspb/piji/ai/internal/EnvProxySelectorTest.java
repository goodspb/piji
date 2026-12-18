package com.goodspb.piji.ai.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class EnvProxySelectorTest {

    private static final ProxySelector FALLBACK = HttpClient.Builder.NO_PROXY;

    private static ProxySelector selector(String... pairs) {
        Map<String, String> env = new HashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            env.put(pairs[i], pairs[i + 1]);
        }
        return EnvProxySelector.fromEnv(env::get, FALLBACK);
    }

    private static String proxyFor(ProxySelector selector, String url) {
        List<Proxy> proxies = selector.select(URI.create(url));
        assertThat(proxies).hasSize(1);
        Proxy proxy = proxies.getFirst();
        if (proxy.type() == Proxy.Type.DIRECT) {
            return "DIRECT";
        }
        var address = (InetSocketAddress) proxy.address();
        return address.getHostString() + ":" + address.getPort();
    }

    @Test
    void fallsBackWithoutProxyVariables() {
        assertThat(selector()).isSameAs(FALLBACK);
        assertThat(selector("NO_PROXY", "example.com", "HTTPS_PROXY", " ")).isSameAs(FALLBACK);
    }

    @Test
    void httpsFallsBackToHttpProxy() {
        var selector = selector("HTTP_PROXY", "http://127.0.0.1:7890");
        assertThat(proxyFor(selector, "https://api.openai.com/v1")).isEqualTo("127.0.0.1:7890");
        assertThat(proxyFor(selector, "http://example.com")).isEqualTo("127.0.0.1:7890");
    }

    @Test
    void httpsProxyOnlyAppliesToHttps() {
        var selector = selector("HTTPS_PROXY", "proxy.local:3128");
        assertThat(proxyFor(selector, "https://api.anthropic.com")).isEqualTo("proxy.local:3128");
        assertThat(proxyFor(selector, "http://example.com")).isEqualTo("DIRECT");
    }

    @Test
    void lowerCaseWins() {
        var selector = selector("https_proxy", "http://lower:1", "HTTPS_PROXY", "http://upper:2");
        assertThat(proxyFor(selector, "https://x.com")).isEqualTo("lower:1");
    }

    @Test
    void defaultsPortTo80() {
        assertThat(proxyFor(selector("HTTPS_PROXY", "http://proxy"), "https://x.com")).isEqualTo("proxy:80");
    }

    @Test
    void noProxyMatchesHostsAndSubdomains() {
        var selector = selector("HTTPS_PROXY", "http://p:1",
                "NO_PROXY", "example.com, .internal.net *.corp.io,api.local:8443");
        assertThat(proxyFor(selector, "https://example.com")).isEqualTo("DIRECT");
        assertThat(proxyFor(selector, "https://api.example.com")).isEqualTo("DIRECT");
        assertThat(proxyFor(selector, "https://notexample.com")).isEqualTo("p:1");
        assertThat(proxyFor(selector, "https://a.internal.net")).isEqualTo("DIRECT");
        assertThat(proxyFor(selector, "https://x.corp.io")).isEqualTo("DIRECT");
        assertThat(proxyFor(selector, "https://api.local:8443")).isEqualTo("DIRECT");
        assertThat(proxyFor(selector, "https://api.local")).as("port differs").isEqualTo("p:1");
    }

    @Test
    void noProxyStarDisablesTheProxy() {
        assertThat(proxyFor(selector("HTTPS_PROXY", "http://p:1", "no_proxy", "*"), "https://x.com"))
                .isEqualTo("DIRECT");
    }

    @Test
    void loopbackIsAlwaysDirect() {
        var selector = selector("HTTP_PROXY", "http://p:1");
        assertThat(proxyFor(selector, "http://localhost:11434/v1")).isEqualTo("DIRECT");
        assertThat(proxyFor(selector, "http://127.0.0.1:8000")).isEqualTo("DIRECT");
        assertThat(proxyFor(selector, "http://[::1]:8000")).isEqualTo("DIRECT");
    }

    @Test
    void ignoresUnsupportedProxies() {
        assertThat(proxyFor(selector("HTTPS_PROXY", "socks5://p:1080"), "https://x.com")).isEqualTo("DIRECT");
        assertThat(proxyFor(selector("HTTPS_PROXY", "https://p:443"), "https://x.com")).isEqualTo("DIRECT");
        assertThat(proxyFor(selector("HTTPS_PROXY", "http://user:pw@p:1"), "https://x.com")).isEqualTo("p:1");
    }
}
