package com.goodspb.piji.ai;

import com.goodspb.piji.ai.internal.Json;
import com.goodspb.piji.ai.internal.ModelsJson;
import com.goodspb.piji.ai.provider.FauxProvider;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import java.util.SequencedMap;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

/**
 * The known models, looked up by provider and id. Immutable: the {@code with...} methods return a new
 * registry.
 *
 * <p>{@link #builtIn()} has the faux models and a catalog of common models (Anthropic, OpenAI, DeepSeek,
 * DashScope, Moonshot, OpenRouter) with their limits and prices. piji-ai reads no user files: applications
 * pass their own configuration, such as {@code ~/.piji/models.json}, to {@link #withOverrides(Path)}. See
 * the format in that method.
 */
public final class ModelRegistry {

    private static final String BUILT_IN_RESOURCE = "models.json";

    private static final ModelRegistry EMPTY = new ModelRegistry(new LinkedHashMap<>());

    private final SequencedMap<String, Model> models;

    private ModelRegistry(SequencedMap<String, Model> models) {
        this.models = Collections.unmodifiableSequencedMap(models);
    }

    /**
     * Returns a registry with no models.
     *
     * @return the empty registry
     */
    public static ModelRegistry empty() {
        return EMPTY;
    }

    /**
     * Returns the built-in models: the faux models, then the bundled catalog.
     *
     * @return the built-in registry
     */
    public static ModelRegistry builtIn() {
        return BuiltIn.INSTANCE;
    }

    /**
     * Finds a model.
     *
     * @param provider the provider id, such as {@code anthropic}
     * @param id the model id, such as {@code claude-sonnet-5-5}
     * @return the model, or empty if it is not known
     */
    public Optional<Model> find(String provider, String id) {
        return Optional.ofNullable(models.get(provider + "/" + id));
    }

    /**
     * Finds a model by a {@code provider/id} reference. Everything after the first {@code /} is the id, so
     * {@code openrouter/openai/gpt-6.2-sol} is the OpenRouter model {@code openai/gpt-6.2-sol}.
     *
     * @param reference the reference
     * @return the model, or empty if it is not known or the reference has no {@code /}
     */
    public Optional<Model> find(String reference) {
        int slash = reference.indexOf('/');
        return slash < 0 ? Optional.empty() : find(reference.substring(0, slash), reference.substring(slash + 1));
    }

    /**
     * Returns all models, in the order they were added.
     *
     * @return the models
     */
    public List<Model> all() {
        return List.copyOf(models.values());
    }

    /**
     * Returns the models of one provider.
     *
     * @param provider the provider id
     * @return its models, possibly none
     */
    public List<Model> byProvider(String provider) {
        return models.values().stream().filter(model -> model.provider().equals(provider)).toList();
    }

    /**
     * Returns a registry with models added; a model with the same provider and id as a known one replaces
     * it in place.
     *
     * @param added the models to add
     * @return the new registry
     */
    public ModelRegistry withModels(List<Model> added) {
        var result = new LinkedHashMap<>(models);
        for (Model model : added) {
            result.put(ModelsJson.key(model), model);
        }
        return new ModelRegistry(result);
    }

    /**
     * Returns a registry with a configuration applied, in the {@code models.json} format (a subset of pi's):
     *
     * <pre>{@code
     * {"providers": {
     *   "ollama": {"api": "openai-completions", "baseUrl": "http://localhost:11434/v1",
     *              "models": [{"id": "qwen4:32b", "reasoning": true, "contextWindow": 131072}]},
     *   "anthropic": {"baseUrl": "https://proxy.example.com",
     *                 "modelOverrides": {"claude-sonnet-5-5": {"maxTokens": 64000}}}}}
     * }</pre>
     *
     * <p>A provider's {@code baseUrl}, {@code headers} and {@code compat} also apply to its known models. A
     * {@code models} entry adds a model or replaces the one with the same id; fields it leaves out get the
     * provider's {@code api} and {@code baseUrl}, input {@code ["text"]}, a 128000-token window, 16384
     * output tokens and no cost. {@code modelOverrides} change single fields of known models. Model fields
     * are {@code id}, {@code name}, {@code api}, {@code baseUrl}, {@code reasoning}, {@code input},
     * {@code contextWindow}, {@code maxTokens}, {@code cost} ({@code input}, {@code output},
     * {@code cacheRead}, {@code cacheWrite}, in USD per million tokens), {@code headers} and {@code compat}
     * ({@code adaptiveThinking}, {@code supportsTemperature}). Other fields are ignored.
     *
     * @param config the configuration
     * @return the new registry
     * @throws IllegalArgumentException if the configuration is invalid; the message names the field
     */
    public ModelRegistry withOverrides(JsonNode config) {
        return new ModelRegistry(ModelsJson.apply(models, config, "models config"));
    }

    /**
     * Returns a registry with a configuration file applied; see {@link #withOverrides(JsonNode)} for the
     * format.
     *
     * @param file the file to read
     * @return the new registry
     * @throws IOException if the file cannot be read
     * @throws IllegalArgumentException if the file is not valid JSON or not a valid configuration; the
     *     message names the file and the field
     */
    public ModelRegistry withOverrides(Path file) throws IOException {
        JsonNode config;
        try (InputStream in = Files.newInputStream(file)) {
            config = Json.MAPPER.readTree(in);
        } catch (JacksonException e) {
            throw new IllegalArgumentException(file + ": invalid JSON: " + e.getOriginalMessage(), e);
        }
        return new ModelRegistry(ModelsJson.apply(models, config, file.toString()));
    }

    /** Loads the built-in registry on first use. */
    private static final class BuiltIn {

        static final ModelRegistry INSTANCE = load();

        private static ModelRegistry load() {
            var faux = new ArrayList<Model>(List.of(FauxProvider.SCRIPTED, FauxProvider.ECHO));
            try (InputStream in = ModelRegistry.class.getResourceAsStream(BUILT_IN_RESOURCE)) {
                if (in == null) {
                    throw new IllegalStateException("Missing built-in resource " + BUILT_IN_RESOURCE);
                }
                return EMPTY.withModels(faux).withOverrides(Json.MAPPER.readTree(in));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }
}
