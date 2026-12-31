plugins {
    id("piji.java-library")
    alias(libs.plugins.graalvm.native)
}

description = "Unified streaming LLM API: messages, providers, model registry."

dependencies {
    api(libs.jackson.databind)
    // The official SDKs without their OkHttp clients: AnthropicTransport and OpenAiTransport send their requests
    // through the JDK client.
    implementation(libs.anthropic.java.core)
    implementation(libs.openai.java.core)
}

// The SDKs register all their types for reflection, which made the native build slow and the binary large. The jar
// carries the part that piji uses; the native builds leave the SDKs' own configs out.
val sdkReflectConfig = tasks.register<SdkReflectConfig>("sdkReflectConfig") {
    classpath.from(configurations.runtimeClasspath)
    sdkPackages = listOf("com.anthropic.", "com.openai.")
    // Add the types here when piji starts to use another API. scripts/native-smoke.sh sends a request to each one.
    roots = listOf(
        "com.anthropic.models.messages.MessageCreateParams\$Body",
        "com.anthropic.models.messages.RawMessageStreamEvent",
        "com.openai.models.chat.completions.ChatCompletionCreateParams\$Body",
        "com.openai.models.chat.completions.ChatCompletionChunk",
        "com.openai.models.responses.ResponseCreateParams\$Body",
        "com.openai.models.responses.ResponseStreamEvent",
    )
    // What the SDKs share between APIs, and the Kotlin, Jackson and JDK types they list.
    keep = listOf(
        "com.anthropic.core.", "com.anthropic.errors.", "com.openai.core.", "com.openai.errors.",
        "com.fasterxml.jackson.", "java.", "kotlin.",
    )
    configPath = "META-INF/native-image/com.goodspb/piji-ai/reflect-config.json"
    outputDirectory = layout.buildDirectory.dir("generated/sdk-reflect-config")
}

sourceSets.main {
    resources.srcDir(sdkReflectConfig)
}

// `nativeTest` runs this module's tests as a native image (M1 acceptance).
graalvmNative {
    toolchainDetection = true
    metadataRepository {
        enabled = true
    }
    binaries.all {
        buildArgs.addAll(excludeSdkReflectConfigs)
        javaLauncher = javaToolchains.launcherFor {
            languageVersion = JavaLanguageVersion.of(libs.versions.java.get().toInt())
            nativeImageCapable = true
        }
    }
}
