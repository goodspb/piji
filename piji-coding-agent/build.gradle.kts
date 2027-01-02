plugins {
    id("piji.java-library")
}

description = "Coding agent SDK: built-in file and shell tools, system prompt and sessions."

dependencies {
    api(project(":piji-session"))
    implementation(libs.snakeyaml.engine)
}
