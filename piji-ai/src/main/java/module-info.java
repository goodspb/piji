/**
 * Unified streaming LLM API: message types, provider abstraction, model registry.
 */
module io.github.goodspb.piji.ai {
    requires transitive tools.jackson.databind;
    requires static org.jspecify;

    exports io.github.goodspb.piji.ai;
}
