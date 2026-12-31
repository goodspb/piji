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

// `nativeTest` runs this module's tests as a native image (M1 acceptance).
graalvmNative {
    toolchainDetection = true
    metadataRepository {
        enabled = true
    }
    binaries.all {
        javaLauncher = javaToolchains.launcherFor {
            languageVersion = JavaLanguageVersion.of(libs.versions.java.get().toInt())
            nativeImageCapable = true
        }
    }
}
