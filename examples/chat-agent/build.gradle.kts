plugins {
    id("piji.java-conventions")
    application
}

description = "A support chat that survives restarts and long conversations, on piji-session only."

dependencies {
    // Only the sessions: piji-agent, piji-ai and Jackson come with it.
    implementation(project(":piji-session"))
}

application {
    mainClass = "com.goodspb.piji.examples.chat.ChatAgent"
}

tasks.named<JavaExec>("run") {
    standardInput = System.`in`
}
