plugins {
    id("piji.java-conventions")
    application
    alias(libs.plugins.graalvm.native)
}

description = "The piji command line: interactive, print and JSON modes on top of the coding agent SDK."

dependencies {
    implementation(project(":piji-coding-agent"))
    // Used through its programmatic API only, so no annotation processor or reflection is involved.
    implementation(libs.picocli)
    // Line editing and output above the prompt in interactive mode (JLine 4, which needs Java 11+ and ships real
    // JPMS modules). The terminal uses JLine's built-in exec provider (stty), so JNA is not needed.
    implementation(libs.jline.reader)
    implementation(libs.jline.terminal)
}

application {
    mainModule = "com.goodspb.piji.cli"
    mainClass = "com.goodspb.piji.cli.Main"
    applicationName = "piji"
}

tasks.processResources {
    // `piji --version` reads version.txt; the native image runs on the class path, without a module version.
    val version = project.version.toString()
    inputs.property("version", version)
    filesMatching("**/version.txt") {
        expand("version" to version)
    }
}

// `nativeCompile` builds the `piji` binary with GraalVM native-image (M4).
graalvmNative {
    toolchainDetection = true
    metadataRepository {
        enabled = true
    }
    binaries.named("main") {
        imageName = "piji"
        mainClass = "com.goodspb.piji.cli.Main"
        buildArgs.add("--enable-url-protocols=https")
        buildArgs.addAll(excludeSdkReflectConfigs)
        javaLauncher = javaToolchains.launcherFor {
            languageVersion = JavaLanguageVersion.of(libs.versions.java.get().toInt())
            nativeImageCapable = true
        }
    }
}

// The JVM distribution, piji-<version>-jvm.zip: the jars in lib/ and the start scripts in bin/, run on the module
// path. Needs Java 21 or newer. A fat jar would merge the modules and lose JPMS, so it is not used.
tasks.distZip {
    archiveClassifier = "jvm"
}

tasks.distTar {
    enabled = false
}

distributions.main {
    contents {
        from(rootProject.file("LICENSE"))
    }
}
