/**
 * Unified streaming LLM API: message types, provider abstraction, model registry.
 */
module com.goodspb.piji.ai {
    requires transitive tools.jackson.databind;
    // HttpClient appears in provider constructors.
    requires transitive java.net.http;
    // The official Anthropic SDK; only internal packages use its types.
    requires com.anthropic.core;
    // Nullness annotations appear in the public API: visible to dependents at compile time, absent at run time.
    requires static transitive org.jspecify;

    exports com.goodspb.piji.ai;
    exports com.goodspb.piji.ai.provider;
    exports com.goodspb.piji.ai.schema;
}
