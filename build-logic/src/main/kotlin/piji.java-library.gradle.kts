// Conventions for published piji library modules: Javadoc is required for every public API.
plugins {
    id("piji.java-conventions")
    `java-library`
}

java {
    withSourcesJar()
    withJavadocJar()
}

tasks.named<JavaCompile>("compileJava") {
    // Missing Javadoc on public or protected members fails the build together with -Werror.
    options.compilerArgs.add("-Xdoclint:all/protected")
}

tasks.named<Javadoc>("javadoc") {
    (options as StandardJavadocDocletOptions).apply {
        encoding = "UTF-8"
        addBooleanOption("Xwerror", true)
        // javadoc rejects access qualifiers here; its default -protected visibility applies instead.
        addBooleanOption("Xdoclint:all", true)
    }
}

tasks.named("check") {
    dependsOn("javadoc")
}
