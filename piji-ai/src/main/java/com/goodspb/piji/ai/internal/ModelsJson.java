package com.goodspb.piji.ai.internal;

import com.goodspb.piji.ai.Api;
import com.goodspb.piji.ai.InputType;
import com.goodspb.piji.ai.Model;
import com.goodspb.piji.ai.ModelCompat;
import com.goodspb.piji.ai.ModelCost;
import com.goodspb.piji.ai.ThinkingLevel;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.SequencedMap;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;

/**
 * Reads model configuration in the {@code models.json} format, a subset of pi's:
 *
 * <pre>{@code
 * {"providers": {
 *   "<provider id>": {
 *     "api": "openai-completions", "baseUrl": "https://...", "headers": {...}, "compat": {...},
 *     "models": [{"id": "...", "name": "...", "reasoning": true, "input": ["text", "image"],
 *                 "contextWindow": 128000, "maxTokens": 16384,
 *                 "cost": {"input": 3, "output": 15, "cacheRead": 0.3, "cacheWrite": 3.75},
 *                 "thinkingLevelMap": {"off": null, "xhigh": "xhigh"},
 *                 "headers": {...}, "compat": {...}}],
 *     "modelOverrides": {"<model id>": {...the same fields, all optional...}}}}}
 * }</pre>
 *
 * <p>A provider's {@code baseUrl}, {@code headers} and {@code compat} also apply to its models already
 * known. A {@code models} entry replaces a known model with the same id; a new one gets the provider's
 * {@code api} and {@code baseUrl}, input {@code ["text"]}, a 128000-token window, 16384 output tokens and
 * no cost unless it says otherwise. {@code modelOverrides} change single fields of known models; ids that
 * are not known are skipped. Unknown fields, such as pi's {@code apiKey}, are ignored.
 *
 * <p>{@code thinkingLevelMap} narrows the thinking levels of a reasoning model, as in pi: a level set to
 * {@code null} is not offered, and {@code xhigh} and {@code max} are offered only when set to a value. Piji
 * keeps which levels are offered, not the values; providers choose the wire value of each level. In
 * {@code modelOverrides} the map applies on top of the model's current levels.
 */
public final class ModelsJson {

    static final int DEFAULT_CONTEXT_WINDOW = 128_000;
    static final int DEFAULT_MAX_TOKENS = 16_384;

    private ModelsJson() {}

    /**
     * Applies a configuration to a set of models.
     *
     * @param models the known models, keyed by {@code provider/id}
     * @param root the configuration
     * @param source names the configuration in error messages, such as a file path
     * @return the new set of models, keyed by {@code provider/id}; the input is not changed
     * @throws IllegalArgumentException if the configuration is invalid
     */
    public static SequencedMap<String, Model> apply(
            SequencedMap<String, Model> models, JsonNode root, String source) {
        var result = new LinkedHashMap<>(models);
        JsonNode providers = root.path("providers");
        if (!providers.isObject()) {
            throw new IllegalArgumentException(source + ": expected an object with a \"providers\" object");
        }
        for (var entry : providers.properties()) {
            new ProviderConfig(source, entry.getKey(), entry.getValue()).applyTo(result);
        }
        return result;
    }

    /**
     * Returns the registry key of a model.
     *
     * @param model the model
     * @return {@code provider/id}
     */
    public static String key(Model model) {
        return model.provider() + "/" + model.id();
    }

    /** One provider entry of the configuration. */
    private static final class ProviderConfig {

        private final String source;
        private final String provider;
        private final JsonNode node;
        private final String path;

        ProviderConfig(String source, String provider, JsonNode node) {
            this.source = source;
            this.provider = provider;
            this.node = node;
            this.path = "providers." + provider;
            if (!node.isObject()) {
                throw error(path, "expected an object");
            }
        }

        void applyTo(Map<String, Model> models) {
            @Nullable Api api = api(node, path);
            @Nullable String baseUrl = string(node, "baseUrl", path);
            Map<String, String> headers = headers(node, path);
            JsonNode compat = node.path("compat");

            // Provider settings reach the models already known.
            boolean changesKnown = baseUrl != null || !headers.isEmpty() || compat.isObject();
            if (changesKnown) {
                models.replaceAll((key, model) -> !model.provider().equals(provider) ? model : new Model(
                        model.id(), model.name(), model.provider(), model.api(),
                        baseUrl != null ? baseUrl : model.baseUrl(), model.reasoning(), model.input(),
                        model.contextWindow(), model.maxTokens(), model.cost(), merge(model.headers(), headers),
                        compat(compat, model.compat(), path + ".compat"), model.supportedThinking()));
            }

            JsonNode list = node.path("models");
            if (!list.isMissingNode() && !list.isArray()) {
                throw error(path + ".models", "expected an array");
            }
            for (int i = 0; i < list.size(); i++) {
                Model model = newModel(list.get(i), path + ".models[" + i + "]", api, baseUrl, headers, compat, models);
                models.put(key(model), model);
            }

            JsonNode overrides = node.path("modelOverrides");
            if (!overrides.isMissingNode() && !overrides.isObject()) {
                throw error(path + ".modelOverrides", "expected an object");
            }
            for (var override : overrides.properties()) {
                String key = provider + "/" + override.getKey();
                Model known = models.get(key);
                if (known != null) {
                    models.put(key, override(known, override.getValue(), path + ".modelOverrides." + override.getKey()));
                }
            }
        }

        private Model newModel(JsonNode entry, String at, @Nullable Api providerApi, @Nullable String providerBaseUrl,
                Map<String, String> providerHeaders, JsonNode providerCompat, Map<String, Model> models) {
            if (!entry.isObject()) {
                throw error(at, "expected an object");
            }
            String id = string(entry, "id", at);
            if (id == null || id.isBlank()) {
                throw error(at + ".id", "expected a non-empty string");
            }
            Model replaced = models.get(provider + "/" + id);
            Model sibling = replaced != null ? replaced : models.values().stream()
                    .filter(m -> m.provider().equals(provider)).findFirst().orElse(null);

            @Nullable Api api = api(entry, at);
            if (api == null) {
                api = providerApi != null ? providerApi : sibling != null ? sibling.api() : null;
            }
            if (api == null) {
                throw error(at, "no \"api\" for a model of a new provider");
            }
            @Nullable String baseUrl = string(entry, "baseUrl", at);
            if (baseUrl == null) {
                baseUrl = providerBaseUrl != null ? providerBaseUrl : sibling != null ? sibling.baseUrl() : null;
            }
            if (baseUrl == null) {
                throw error(at, "no \"baseUrl\" for a model of a new provider");
            }
            String name = string(entry, "name", at);
            ModelCompat compat = compat(entry.path("compat"),
                    compat(providerCompat, ModelCompat.DEFAULT, path + ".compat"), at + ".compat");
            return new Model(
                    id,
                    name == null ? id : name,
                    provider,
                    api,
                    baseUrl,
                    bool(entry, "reasoning", false, at),
                    input(entry, Set.of(InputType.TEXT), at),
                    positiveInt(entry, "contextWindow", DEFAULT_CONTEXT_WINDOW, at),
                    positiveInt(entry, "maxTokens", DEFAULT_MAX_TOKENS, at),
                    cost(entry.path("cost"), ModelCost.FREE, at + ".cost"),
                    merge(providerHeaders, headers(entry, at)),
                    compat,
                    thinkingLevels(entry, null, at));
        }

        private Model override(Model model, JsonNode entry, String at) {
            if (!entry.isObject()) {
                throw error(at, "expected an object");
            }
            @Nullable Api api = api(entry, at);
            @Nullable String baseUrl = string(entry, "baseUrl", at);
            @Nullable String name = string(entry, "name", at);
            return new Model(
                    model.id(),
                    name == null ? model.name() : name,
                    model.provider(),
                    api == null ? model.api() : api,
                    baseUrl == null ? model.baseUrl() : baseUrl,
                    bool(entry, "reasoning", model.reasoning(), at),
                    input(entry, model.input(), at),
                    positiveInt(entry, "contextWindow", model.contextWindow(), at),
                    positiveInt(entry, "maxTokens", model.maxTokens(), at),
                    cost(entry.path("cost"), model.cost(), at + ".cost"),
                    merge(model.headers(), headers(entry, at)),
                    compat(entry.path("compat"), model.compat(), at + ".compat"),
                    thinkingLevels(entry, model.supportedThinking(), at));
        }

        // ---- fields ----------------------------------------------------------------------------------

        private @Nullable Api api(JsonNode node, String at) {
            String id = string(node, "api", at);
            if (id == null) {
                return null;
            }
            return Api.fromId(id).orElseThrow(() -> error(at + ".api", "unknown API \"" + id + "\""));
        }

        private @Nullable String string(JsonNode node, String field, String at) {
            JsonNode value = node.path(field);
            if (value.isMissingNode() || value.isNull()) {
                return null;
            }
            if (!value.isString()) {
                throw error(at + "." + field, "expected a string");
            }
            return value.asString();
        }

        private boolean bool(JsonNode node, String field, boolean fallback, String at) {
            JsonNode value = node.path(field);
            if (value.isMissingNode() || value.isNull()) {
                return fallback;
            }
            if (!value.isBoolean()) {
                throw error(at + "." + field, "expected true or false");
            }
            return value.asBoolean();
        }

        private int positiveInt(JsonNode node, String field, int fallback, String at) {
            JsonNode value = node.path(field);
            if (value.isMissingNode() || value.isNull()) {
                return fallback;
            }
            if (!value.canConvertToInt() || !value.isIntegralNumber() || value.asInt() <= 0) {
                throw error(at + "." + field, "expected a positive integer");
            }
            return value.asInt();
        }

        private double price(JsonNode node, String field, double fallback, String at) {
            JsonNode value = node.path(field);
            if (value.isMissingNode() || value.isNull()) {
                return fallback;
            }
            if (!value.isNumber() || value.asDouble() < 0) {
                throw error(at + "." + field, "expected a non-negative number");
            }
            return value.asDouble();
        }

        private Set<InputType> input(JsonNode node, Set<InputType> fallback, String at) {
            JsonNode value = node.path("input");
            if (value.isMissingNode() || value.isNull()) {
                return fallback;
            }
            if (!value.isArray()) {
                throw error(at + ".input", "expected an array");
            }
            var types = EnumSet.noneOf(InputType.class);
            for (JsonNode item : value) {
                String type = item.asString("");
                switch (type) {
                    case "text" -> types.add(InputType.TEXT);
                    case "image" -> types.add(InputType.IMAGE);
                    default -> {
                        // Other modalities (pdf, audio, video) are not used by piji.
                    }
                }
            }
            if (types.isEmpty()) {
                throw error(at + ".input", "expected \"text\" and/or \"image\"");
            }
            return types;
        }

        private ModelCost cost(JsonNode node, ModelCost fallback, String at) {
            if (node.isMissingNode() || node.isNull()) {
                return fallback;
            }
            if (!node.isObject()) {
                throw error(at, "expected an object");
            }
            return new ModelCost(
                    price(node, "input", fallback.input(), at),
                    price(node, "output", fallback.output(), at),
                    price(node, "cacheRead", fallback.cacheRead(), at),
                    price(node, "cacheWrite", fallback.cacheWrite(), at));
        }

        private ModelCompat compat(JsonNode node, ModelCompat fallback, String at) {
            if (node.isMissingNode() || node.isNull()) {
                return fallback;
            }
            if (!node.isObject()) {
                throw error(at, "expected an object");
            }
            return new ModelCompat(
                    bool(node, "adaptiveThinking", fallback.adaptiveThinking(), at),
                    bool(node, "supportsTemperature", fallback.supportsTemperature(), at),
                    node.has("reasoningEffortOff") ? string(node, "reasoningEffortOff", at) : fallback.reasoningEffortOff());
        }

        /**
         * Applies a {@code thinkingLevelMap} to a model's levels; {@code null} levels mean the default set.
         * Returns the levels unchanged when there is no map.
         */
        private @Nullable List<ThinkingLevel> thinkingLevels(
                JsonNode node, @Nullable List<ThinkingLevel> current, String at) {
            JsonNode map = node.path("thinkingLevelMap");
            if (map.isMissingNode() || map.isNull() || (map.isObject() && map.isEmpty())) {
                return current;
            }
            if (!map.isObject()) {
                throw error(at + ".thinkingLevelMap", "expected an object");
            }
            var levels = EnumSet.copyOf(current != null ? current : Model.DEFAULT_THINKING_LEVELS);
            for (var entry : map.properties()) {
                String field = at + ".thinkingLevelMap." + entry.getKey();
                ThinkingLevel level = thinkingLevel(entry.getKey(), field);
                JsonNode value = entry.getValue();
                if (value.isNull()) {
                    levels.remove(level);
                } else if (value.isString()) {
                    levels.add(level);
                } else {
                    throw error(field, "expected a string or null");
                }
            }
            if (levels.isEmpty()) {
                throw error(at + ".thinkingLevelMap", "leaves no thinking level");
            }
            return List.copyOf(levels);
        }

        private ThinkingLevel thinkingLevel(String name, String at) {
            return switch (name) {
                case "off", "minimal", "low", "medium", "high", "xhigh", "max" ->
                        ThinkingLevel.valueOf(name.toUpperCase(Locale.ROOT));
                default -> throw error(at, "unknown thinking level");
            };
        }

        private Map<String, String> headers(JsonNode node, String at) {
            JsonNode value = node.path("headers");
            if (value.isMissingNode() || value.isNull()) {
                return Map.of();
            }
            if (!value.isObject()) {
                throw error(at + ".headers", "expected an object");
            }
            var headers = new LinkedHashMap<String, String>();
            for (var header : value.properties()) {
                if (!header.getValue().isString()) {
                    throw error(at + ".headers." + header.getKey(), "expected a string");
                }
                headers.put(header.getKey(), header.getValue().asString());
            }
            return headers;
        }

        private IllegalArgumentException error(String at, String message) {
            return new IllegalArgumentException(source + ": " + at + ": " + message);
        }
    }

    /** Later headers win; names compare without case, as in HTTP. */
    private static Map<String, String> merge(Map<String, String> base, Map<String, String> extra) {
        if (extra.isEmpty()) {
            return base;
        }
        var merged = new LinkedHashMap<>(base);
        for (var header : extra.entrySet()) {
            merged.keySet().removeIf(name -> name.equalsIgnoreCase(header.getKey()));
            merged.put(header.getKey(), header.getValue());
        }
        return merged;
    }
}
