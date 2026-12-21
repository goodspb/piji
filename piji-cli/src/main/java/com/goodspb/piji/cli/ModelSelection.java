package com.goodspb.piji.cli;

import com.goodspb.piji.ai.Model;
import com.goodspb.piji.ai.ModelRegistry;
import com.goodspb.piji.ai.PijiAi;
import com.goodspb.piji.coding.Settings;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import org.jspecify.annotations.Nullable;

/** Loads the model registry and picks the model a run uses. */
final class ModelSelection {

    /**
     * The default model of each provider, tried in this order when no model is given; a port of Pi's
     * {@code defaultModelPerProvider}, limited to the built-in providers.
     */
    static final Map<String, String> DEFAULT_MODELS = defaults();

    /** Shown when no provider has credentials. */
    static final String NO_MODELS = "No model available. Set an API key such as ANTHROPIC_API_KEY or"
            + " OPENAI_API_KEY, add one to ~/.piji/auth.json, or choose a model with --model provider/id.";

    private ModelSelection() {}

    private static Map<String, String> defaults() {
        var map = new LinkedHashMap<String, String>();
        map.put("anthropic", "claude-opus-5-5");
        map.put("openai", "gpt-6.2-sol");
        map.put("google", "gemini-4-argon");
        map.put("deepseek", "deepseek-v4-pro");
        map.put("dashscope", "qwen3.8-max");
        map.put("moonshot", "kimi-k3.1-pro");
        map.put("openrouter", "moonshotai/kimi-k3.1-pro");
        return map;
    }

    /** Thrown when no model can be picked. */
    static final class SelectionException extends Exception {
        private static final long serialVersionUID = 1L;

        SelectionException(String message) {
            super(message);
        }
    }

    /**
     * Returns the built-in models with the user's {@code models.json} applied, if it exists.
     *
     * @param builtIn the built-in registry
     * @param userModels the user's {@code ~/.piji/models.json}
     * @return the registry
     * @throws SelectionException if the file cannot be read or is invalid
     */
    static ModelRegistry registry(ModelRegistry builtIn, Path userModels) throws SelectionException {
        if (!Files.isRegularFile(userModels)) {
            return builtIn;
        }
        try {
            return builtIn.withOverrides(userModels);
        } catch (IOException | RuntimeException e) {
            throw new SelectionException("Could not load " + userModels + ": " + e.getMessage());
        }
    }

    /**
     * Picks the model, as Pi's {@code findInitialModel} does: the one named on the command line; else the
     * settings' default model if its provider has credentials; else the default model of the first provider with
     * credentials.
     *
     * @param registry the known models
     * @param provider the provider from {@code --provider}, or {@code null}
     * @param model the model from {@code --model}, as {@code id} or {@code provider/id}, or {@code null}
     * @param settings the user's settings
     * @param hasAuth tells whether a provider has an API key
     * @return the model
     * @throws SelectionException if the model is unknown or none is available
     */
    static Model select(ModelRegistry registry, @Nullable String provider, @Nullable String model,
            Settings settings, Predicate<String> hasAuth) throws SelectionException {
        if (model != null) {
            return named(registry, provider, model);
        }
        if (provider != null) {
            String id = DEFAULT_MODELS.get(provider);
            var models = registry.byProvider(provider);
            if (models.isEmpty()) {
                throw new SelectionException("Unknown provider: " + provider);
            }
            return id == null ? models.getFirst() : registry.find(provider, id).orElse(models.getFirst());
        }
        String defaultProvider = settings.defaultProvider();
        String defaultModel = settings.defaultModel();
        if (defaultProvider != null && defaultModel != null && hasAuth.test(defaultProvider)) {
            var found = registry.find(defaultProvider, defaultModel);
            if (found.isPresent()) {
                return found.get();
            }
        }
        for (var entry : DEFAULT_MODELS.entrySet()) {
            if (hasAuth.test(entry.getKey())) {
                var found = registry.find(entry.getKey(), entry.getValue());
                if (found.isPresent()) {
                    return found.get();
                }
            }
        }
        throw new SelectionException(NO_MODELS);
    }

    private static Model named(ModelRegistry registry, @Nullable String provider, String model)
            throws SelectionException {
        if (provider != null) {
            return registry.find(provider, model)
                    .orElseThrow(() -> new SelectionException("Unknown model: " + provider + "/" + model));
        }
        var byReference = registry.find(model);
        if (byReference.isPresent()) {
            return byReference.get();
        }
        var matches = registry.all().stream().filter(m -> m.id().equals(model)).toList();
        if (matches.size() == 1) {
            return matches.getFirst();
        }
        if (matches.isEmpty()) {
            throw new SelectionException("Unknown model: " + model);
        }
        throw new SelectionException("Model " + model + " is offered by several providers; use --model"
                + " provider/" + model);
    }

    /**
     * Finds the model a session last used, as Pi's {@code createAgentSession} restores it: only if it is still
     * known and its provider has credentials.
     *
     * @param registry the known models
     * @param provider the recorded provider
     * @param id the recorded model id
     * @param hasAuth tells whether a provider has an API key
     * @return the model, if it can be used
     */
    static Optional<Model> restore(ModelRegistry registry, String provider, String id, Predicate<String> hasAuth) {
        return hasAuth.test(provider) ? registry.find(provider, id) : Optional.empty();
    }

    /**
     * Returns the models whose provider has credentials, as Pi's {@code getAvailable}.
     *
     * @param registry the known models
     * @param hasAuth tells whether a provider has an API key
     * @return the available models
     */
    static List<Model> available(ModelRegistry registry, Predicate<String> hasAuth) {
        return registry.all().stream().filter(model -> hasAuth.test(model.provider())).toList();
    }

    /**
     * Tells whether the environment holds a provider's key, under the variable name piji-ai reads:
     * {@code anthropic} reads {@code ANTHROPIC_API_KEY}, {@code google} reads {@code GEMINI_API_KEY}.
     */
    static boolean hasEnvKey(String provider, UnaryOperator<@Nullable String> env) {
        String value = env.apply(PijiAi.apiKeyEnvVar(provider));
        return value != null && !value.isBlank();
    }
}
