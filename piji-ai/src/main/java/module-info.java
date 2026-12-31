/**
 * Unified streaming LLM API: message types, provider abstraction, model registry.
 */
@SuppressWarnings("requires-automatic")
module com.goodspb.piji.ai {
    requires transitive tools.jackson.databind;
    // HttpClient appears in provider constructors.
    requires transitive java.net.http;
    // The official SDKs; only internal packages use their types. OpenAI's two jars have no module descriptor.
    requires com.anthropic.core;
    requires openai.java.core;
    requires openai.java.runtime;
    requires com.google.genai;
    // The Google SDK takes its transport as an OkHttp interceptor.
    requires okhttp3;
    requires okio;
    // Nullness annotations appear in the public API: visible to dependents at compile time, absent at run time.
    requires static transitive org.jspecify;

    exports com.goodspb.piji.ai;
    exports com.goodspb.piji.ai.provider;
    exports com.goodspb.piji.ai.schema;
}
