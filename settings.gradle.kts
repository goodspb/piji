pluginManagement {
    includeBuild("build-logic")
}

dependencyResolutionManagement {
    repositoriesMode = RepositoriesMode.FAIL_ON_PROJECT_REPOS
    repositories {
        mavenCentral()
    }
}

rootProject.name = "piji"

include("piji-ai")
include("piji-agent")
include("piji-session")
include("piji-coding-agent")
include("piji-cli")
include("piji-evals")
include("examples:minimal-agent")
include("examples:extension")
include("examples:http-agent")
include("examples:chat-agent")
