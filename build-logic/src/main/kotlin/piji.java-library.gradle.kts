// Conventions for published piji library modules: Javadoc is required for every public API, and each module
// publishes to Maven Central (see docs/releasing.md).
plugins {
    id("piji.java-conventions")
    `java-library`
    `maven-publish`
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

publishing {
    publications {
        create<MavenPublication>("maven") {
            from(components["java"])
            pom {
                name = project.name
                // A module sets its description after this plugin is applied, so read it late.
                description = provider { project.description }
                url = "https://github.com/goodspb/piji"
                inceptionYear = "2026"
                licenses {
                    license {
                        name = "MIT License"
                        url = "https://opensource.org/licenses/MIT"
                    }
                }
                developers {
                    developer {
                        id = "goodspb"
                        name = "goodspb"
                        url = "https://github.com/goodspb"
                    }
                }
                scm {
                    connection = "scm:git:https://github.com/goodspb/piji.git"
                    developerConnection = "scm:git:ssh://git@github.com/goodspb/piji.git"
                    url = "https://github.com/goodspb/piji"
                }
            }
        }
    }
    repositories {
        // JReleaser signs what lands here and uploads it to Maven Central.
        maven {
            name = "staging"
            url = rootProject.layout.buildDirectory.dir("staging-deploy").get().asFile.toURI()
        }
    }
}
