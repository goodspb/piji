import org.gradle.plugins.ide.eclipse.model.AbstractClasspathEntry
import org.gradle.plugins.ide.eclipse.model.Classpath
import org.gradle.plugins.ide.eclipse.model.Library
import org.gradle.plugins.ide.eclipse.model.ProjectDependency

// Shared Java settings for every piji project: toolchain, strict compiler flags and the test stack.
plugins {
    java
    eclipse
    id("org.gradlex.extra-java-module-info")
}

group = "com.goodspb"

val libs = the<VersionCatalogsExtension>().named("libs")
val javaVersion = libs.findVersion("java").get().requiredVersion.toInt()

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(javaVersion)
    }
}

// The OpenAI SDK's jars name no module, and Gradle leaves such jars off the module path. This names them, for
// piji's build only: the published modules depend on the original jars.
extraJavaModuleInfo {
    failOnMissingModuleInfo = false
    automaticModule("com.openai:openai-java-core", "openai.java.core")
    automaticModule("com.openai:openai-java-runtime", "openai.java.runtime")
}

tasks.withType<JavaCompile>().configureEach {
    options.release = javaVersion
    options.encoding = "UTF-8"
    options.compilerArgs.addAll(listOf("-Xlint:all", "-Werror"))
}

dependencies {
    val jspecify = libs.findLibrary("jspecify").get()
    "compileOnly"(jspecify)
    "testCompileOnly"(jspecify)

    "testImplementation"(platform(libs.findLibrary("junit-bom").get()))
    "testImplementation"(libs.findLibrary("junit-jupiter").get())
    "testImplementation"(libs.findLibrary("assertj-core").get())
    "testRuntimeOnly"(libs.findLibrary("junit-platform-launcher").get())
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    // Print the whole failure, assertion message included, so a CI log is enough to see what went wrong.
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

// Only for editors built on Eclipse's compiler, such as VS Code. In a project without a module-info.java (the
// examples), it cannot find the Jackson types in the API of piji's modules unless the dependencies are marked as
// modules. Gradle marks them itself in the projects that have one.
if (!file("src/main/java/module-info.java").exists()) {
    eclipse.classpath.file.whenMerged {
        (this as Classpath).entries
            .filter { it is Library || it is ProjectDependency }
            .forEach { (it as AbstractClasspathEntry).entryAttributes["module"] = "true" }
    }
}
