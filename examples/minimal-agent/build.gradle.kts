plugins {
    id("piji.java-conventions")
    application
}

description = "A hand-written agent loop on piji-ai that completes one tool call."

dependencies {
    implementation(project(":piji-ai"))
}

application {
    mainClass = "com.goodspb.piji.examples.minimal.MinimalAgent"
}
