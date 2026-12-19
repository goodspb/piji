package com.goodspb.piji.coding;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AuthStorageTest {

    @TempDir
    Path dir;

    private AuthStorage load(String content) throws Exception {
        Path file = dir.resolve("auth.json");
        Files.writeString(file, content);
        return AuthStorage.load(file);
    }

    @Test
    void readsApiKeysAndSkipsOAuthCredentials() throws Exception {
        AuthStorage auth = load("""
                {"anthropic": {"type": "api_key", "key": " sk-ant "},
                 "openai": {"type": "oauth", "access": "a", "refresh": "r", "expires": 1},
                 "deepseek": {"type": "api_key"}}""");

        assertThat(auth.apiKey("anthropic")).isEqualTo("sk-ant");
        assertThat(auth.apiKey("openai")).isNull();
        assertThat(auth.apiKey("deepseek")).isNull();
        assertThat(auth.apiKey("moonshot")).isNull();
    }

    @Test
    void missingFileHoldsNoCredentials() throws Exception {
        assertThat(AuthStorage.load(dir.resolve("auth.json")).apiKey("anthropic")).isNull();
    }

    @Test
    void invalidFilesAreRejected() {
        assertThatThrownBy(() -> load("{oops")).isInstanceOf(AuthStorage.AuthException.class)
                .hasMessageStartingWith("Failed to read " + dir.resolve("auth.json"));
        assertThatThrownBy(() -> load("[]")).isInstanceOf(AuthStorage.AuthException.class)
                .hasMessageEndingWith("expected an object");
        assertThatThrownBy(() -> load("""
                {"anthropic": "sk-ant"}""")).hasMessageEndingWith("bad credential for provider \"anthropic\"");
        assertThatThrownBy(() -> load("""
                {"anthropic": {"type": "api_key", "key": 42}}""")).isInstanceOf(AuthStorage.AuthException.class);
    }
}
