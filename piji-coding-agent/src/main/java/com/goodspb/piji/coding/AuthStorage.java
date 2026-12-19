package com.goodspb.piji.coding;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Stored credentials, the reading side of Pi's {@code auth.json}:
 * {@code {"anthropic": {"type": "api_key", "key": "sk-..."}}}. A stored key is used before the provider's
 * environment variable, and a key given on the command line before both. OAuth credentials are accepted but
 * not used.
 */
public final class AuthStorage {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final AuthStorage EMPTY = new AuthStorage(Map.of());

    private final Map<String, String> keys;

    private AuthStorage(Map<String, String> keys) {
        this.keys = Map.copyOf(keys);
    }

    /** Thrown when {@code auth.json} cannot be read or is invalid. */
    public static final class AuthException extends Exception {
        private static final long serialVersionUID = 1L;

        /**
         * Creates the exception.
         *
         * @param message what is wrong
         */
        public AuthException(String message) {
            super(message);
        }
    }

    /**
     * Returns storage with no credentials.
     *
     * @return the empty storage
     */
    public static AuthStorage empty() {
        return EMPTY;
    }

    /**
     * Returns storage holding the given API keys.
     *
     * @param keys API keys by provider
     * @return the storage
     */
    public static AuthStorage of(Map<String, String> keys) {
        return new AuthStorage(keys);
    }

    /**
     * Reads a credentials file. A missing file holds no credentials.
     *
     * @param file the file, normally {@code ~/.piji/auth.json}
     * @return the credentials
     * @throws AuthException if the file cannot be read, is not JSON, or holds an invalid credential
     */
    public static AuthStorage load(Path file) throws AuthException {
        if (!Files.exists(file)) {
            return EMPTY;
        }
        JsonNode root;
        try {
            String text = Files.readString(file, StandardCharsets.UTF_8);
            root = MAPPER.readTree(text.startsWith("\uFEFF") ? text.substring(1) : text);
        } catch (IOException | JacksonException e) {
            throw new AuthException("Failed to read " + file + ": " + e.getMessage());
        }
        if (root == null || !root.isObject()) {
            throw new AuthException("Invalid " + file + ": expected an object");
        }
        var keys = new HashMap<String, String>();
        for (Map.Entry<String, JsonNode> entry : root.properties()) {
            String provider = entry.getKey();
            JsonNode credential = entry.getValue();
            String type = credential.path("type").asString("");
            if (type.equals("api_key") && validKey(credential.get("key"))) {
                String key = credential.path("key").asString("").trim();
                if (!key.isEmpty()) {
                    keys.put(provider, key);
                }
            } else if (!type.equals("oauth")) {
                throw new AuthException("Invalid " + file + ": bad credential for provider \"" + provider + "\"");
            }
        }
        return new AuthStorage(keys);
    }

    private static boolean validKey(@Nullable JsonNode key) {
        return key == null || key.isNull() || key.isString();
    }

    /**
     * Returns the stored API key of a provider.
     *
     * @param provider the provider, such as {@code anthropic}
     * @return the key, or {@code null} if none is stored
     */
    public @Nullable String apiKey(String provider) {
        return keys.get(provider);
    }
}
