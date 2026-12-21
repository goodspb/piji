package com.goodspb.piji.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.goodspb.piji.ai.provider.FauxProvider;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class ModelRegistryTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static JsonNode json(String text) {
        return JSON.readTree(text);
    }

    @Nested
    class BuiltIn {

        private final ModelRegistry registry = ModelRegistry.builtIn();

        @Test
        void startsWithTheFauxModels() {
            assertThat(registry.all().subList(0, 2)).containsExactly(FauxProvider.SCRIPTED, FauxProvider.ECHO);
            assertThat(registry.find("faux/echo")).contains(FauxProvider.ECHO);
        }

        @Test
        void hasTheCatalogProviders() {
            for (String provider : List.of("anthropic", "openai", "google", "deepseek", "dashscope", "moonshot",
                    "openrouter")) {
                assertThat(registry.byProvider(provider)).as(provider).isNotEmpty();
            }
        }

        @Test
        void catalogEntriesAreComplete() {
            var sonnet = registry.find("anthropic", "claude-sonnet-5-5").orElseThrow();
            assertThat(sonnet.api()).isEqualTo(Api.ANTHROPIC_MESSAGES);
            assertThat(sonnet.baseUrl()).isEqualTo("https://api.anthropic.com");
            assertThat(sonnet.reasoning()).isTrue();
            assertThat(sonnet.acceptsImages()).isTrue();
            assertThat(sonnet.contextWindow()).isPositive();
            assertThat(sonnet.cost().input()).isPositive();
            assertThat(sonnet.compat()).isEqualTo(new ModelCompat(true, false, null));

            for (Model model : registry.all()) {
                assertThat(model.maxTokens()).as(model.id()).isPositive().isLessThanOrEqualTo(model.contextWindow());
                assertThat(model.input()).as(model.id()).contains(InputType.TEXT);
            }
        }

        @Test
        void geminiModelsCarryTheirThinkingLevels() {
            var argon = registry.find("google", "gemini-4-argon").orElseThrow();
            assertThat(argon.api()).isEqualTo(Api.GOOGLE_GENERATIVE_AI);
            assertThat(argon.thinkingLevels())
                    .containsExactly(ThinkingLevel.LOW, ThinkingLevel.MEDIUM, ThinkingLevel.HIGH);
            assertThat(registry.find("google", "gemini-2.5-flash").orElseThrow().supportedThinking()).isNull();
        }

        @Test
        void slashesInIdsBelongToTheId() {
            assertThat(registry.find("openai/gpt-6-luna").orElseThrow().compat().reasoningEffortOff())
                    .isEqualTo("none");
            assertThat(registry.find("openai/gpt-6.2-sol").orElseThrow().compat().reasoningEffortOff()).isNull();
            assertThat(registry.find("openrouter/openai/gpt-6.2-sol")).hasValueSatisfying(model -> {
                assertThat(model.provider()).isEqualTo("openrouter");
                assertThat(model.id()).isEqualTo("openai/gpt-6.2-sol");
            });
            assertThat(registry.find("no-slash")).isEmpty();
            assertThat(registry.find("anthropic", "no-such-model")).isEmpty();
        }

        @Test
        void isShared() {
            assertThat(ModelRegistry.builtIn()).isSameAs(registry);
        }
    }

    @Nested
    class WithModels {

        @Test
        void addsAndReplacesInPlace() {
            var a = model("p", "a", 100);
            var b = model("p", "b", 100);
            var registry = ModelRegistry.empty().withModels(List.of(a, b)).withModels(List.of(model("p", "a", 200)));

            assertThat(registry.all()).extracting(Model::id).containsExactly("a", "b");
            assertThat(registry.find("p", "a").orElseThrow().maxTokens()).isEqualTo(200);
            assertThat(ModelRegistry.empty().all()).isEmpty();
        }

        private static Model model(String provider, String id, int maxTokens) {
            return new Model(id, id, provider, Api.FAUX, "http://x", false, Set.of(InputType.TEXT), 1000, maxTokens,
                    ModelCost.FREE, Map.of());
        }
    }

    @Nested
    class Overrides {

        private final ModelRegistry base = ModelRegistry.builtIn();

        @Test
        void newProviderWithDefaults() {
            var registry = base.withOverrides(json("""
                    {"providers": {"ollama": {"api": "openai-completions", "baseUrl": "http://localhost:11434/v1",
                      "headers": {"x-team": "a"},
                      "models": [{"id": "qwen4:32b", "reasoning": true}]}}}"""));

            var model = registry.find("ollama", "qwen4:32b").orElseThrow();
            assertThat(model).isEqualTo(new Model("qwen4:32b", "qwen4:32b", "ollama", Api.OPENAI_COMPLETIONS,
                    "http://localhost:11434/v1", true, Set.of(InputType.TEXT), 128_000, 16_384, ModelCost.FREE,
                    Map.of("x-team", "a"), ModelCompat.DEFAULT));
            assertThat(registry.all()).hasSize(base.all().size() + 1);
        }

        @Test
        void providerSettingsReachKnownModels() {
            var registry = base.withOverrides(json("""
                    {"providers": {"anthropic": {"baseUrl": "https://proxy.example.com",
                      "headers": {"x-proxy": "1"}, "compat": {"supportsTemperature": true}}}}"""));

            for (Model model : registry.byProvider("anthropic")) {
                assertThat(model.baseUrl()).isEqualTo("https://proxy.example.com");
                assertThat(model.headers()).containsEntry("x-proxy", "1");
                assertThat(model.compat().supportsTemperature()).isTrue();
            }
            assertThat(registry.find("anthropic", "claude-opus-5-5").orElseThrow().compat().adaptiveThinking())
                    .isTrue();
            assertThat(registry.byProvider("openai")).isEqualTo(base.byProvider("openai"));
        }

        @Test
        void modelOverridesChangeSingleFields() {
            var before = base.find("anthropic", "claude-sonnet-5-5").orElseThrow();

            var registry = base.withOverrides(json("""
                    {"providers": {"anthropic": {"modelOverrides": {
                      "claude-sonnet-5-5": {"maxTokens": 64000, "cost": {"input": 1}},
                      "claude-unknown": {"maxTokens": 1}}}}}"""));

            var after = registry.find("anthropic", "claude-sonnet-5-5").orElseThrow();
            assertThat(after.maxTokens()).isEqualTo(64_000);
            assertThat(after.cost()).isEqualTo(new ModelCost(1, before.cost().output(), before.cost().cacheRead(),
                    before.cost().cacheWrite()));
            assertThat(after.contextWindow()).isEqualTo(before.contextWindow());
            assertThat(registry.find("anthropic", "claude-unknown")).isEmpty();
        }

        @Test
        void modelsEntryReplacesAKnownModelAndInheritsTheProvider() {
            var registry = base.withOverrides(json("""
                    {"providers": {"deepseek": {"models": [
                      {"id": "deepseek-v4-pro", "name": "Pro, my way", "contextWindow": 64000},
                      {"id": "deepseek-new"}]}}}"""));

            var replaced = registry.find("deepseek", "deepseek-v4-pro").orElseThrow();
            assertThat(replaced.name()).isEqualTo("Pro, my way");
            assertThat(replaced.contextWindow()).isEqualTo(64_000);
            assertThat(replaced.reasoning()).isFalse();
            assertThat(replaced.api()).isEqualTo(Api.OPENAI_COMPLETIONS);
            assertThat(registry.find("deepseek", "deepseek-new").orElseThrow().baseUrl())
                    .isEqualTo("https://api.deepseek.com");
        }

        @Test
        void thinkingLevelMapNarrowsTheLevels() {
            var registry = base.withOverrides(json("""
                    {"providers": {"x": {"api": "google-generative-ai", "baseUrl": "u", "models": [
                      {"id": "m", "reasoning": true,
                       "thinkingLevelMap": {"off": null, "minimal": null, "xhigh": "XHIGH", "max": null}}],
                      "modelOverrides": {"m": {"thinkingLevelMap": {"high": null}}}}}}"""));

            assertThat(registry.find("x", "m").orElseThrow().thinkingLevels())
                    .containsExactly(ThinkingLevel.LOW, ThinkingLevel.MEDIUM, ThinkingLevel.XHIGH);
        }

        @Test
        void unknownFieldsAreIgnored() {
            var registry = base.withOverrides(json("""
                    {"$schema": "x", "providers": {"local": {"apiKey": "$KEY", "api": "anthropic-messages",
                      "baseUrl": "http://localhost:1", "models": [{"id": "m", "thinkingLevelMap": {},
                      "input": ["text", "image", "pdf"]}]}}}"""));

            assertThat(registry.find("local", "m").orElseThrow().input())
                    .containsExactlyInAnyOrder(InputType.TEXT, InputType.IMAGE);
        }

        @Test
        void errorsNameTheField() {
            assertThatThrownBy(() -> base.withOverrides(json("{}")))
                    .hasMessage("models config: expected an object with a \"providers\" object");
            assertThatThrownBy(() -> base.withOverrides(json("""
                    {"providers": {"x": {"models": [{"id": "m"}]}}}""")))
                    .hasMessage("models config: providers.x.models[0]: no \"api\" for a model of a new provider");
            assertThatThrownBy(() -> base.withOverrides(json("""
                    {"providers": {"x": {"api": "soap", "baseUrl": "u", "models": []}}}""")))
                    .hasMessage("models config: providers.x.api: unknown API \"soap\"");
            assertThatThrownBy(() -> base.withOverrides(json("""
                    {"providers": {"x": {"api": "openai-completions", "baseUrl": "u",
                      "models": [{"id": "m", "contextWindow": -1}]}}}""")))
                    .hasMessage("models config: providers.x.models[0].contextWindow: expected a positive integer");
            assertThatThrownBy(() -> base.withOverrides(json("""
                    {"providers": {"x": {"api": "openai-completions", "baseUrl": "u",
                      "models": [{"id": "m", "thinkingLevelMap": {"huge": "x"}}]}}}""")))
                    .hasMessage("models config: providers.x.models[0].thinkingLevelMap.huge: unknown thinking level");
            assertThatThrownBy(() -> base.withOverrides(json("""
                    {"providers": {"anthropic": {"modelOverrides": {"claude-sonnet-5-5": {"cost": {"input": "cheap"}}}}}}""")))
                    .hasMessage("models config: providers.anthropic.modelOverrides.claude-sonnet-5-5.cost.input: "
                            + "expected a non-negative number");
        }

        @Test
        void readsAFile(@TempDir Path dir) throws IOException {
            Path file = dir.resolve("models.json");
            Files.writeString(file, """
                    {"providers": {"local": {"api": "openai-completions", "baseUrl": "http://localhost:8080/v1",
                      "models": [{"id": "llama"}]}}}""");

            assertThat(base.withOverrides(file).find("local/llama")).isPresent();
        }

        @Test
        void fileErrorsNameTheFile(@TempDir Path dir) throws IOException {
            Path broken = dir.resolve("broken.json");
            Files.writeString(broken, "{ not json");
            Path invalid = dir.resolve("invalid.json");
            Files.writeString(invalid, "{\"providers\": []}");

            assertThatThrownBy(() -> base.withOverrides(broken))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageStartingWith(broken + ": invalid JSON");
            assertThatThrownBy(() -> base.withOverrides(invalid))
                    .hasMessage(invalid + ": expected an object with a \"providers\" object");
            assertThatThrownBy(() -> base.withOverrides(dir.resolve("missing.json"))).isInstanceOf(IOException.class);
        }
    }
}
