plugins {
    id("piji.java-conventions")
    application
}

description = "An agent served over HTTP with server-sent events, on piji-agent only."

dependencies {
    // Only the agent core: piji-ai and Jackson come with it.
    implementation(project(":piji-agent"))
}

application {
    mainClass = "com.goodspb.piji.examples.http.HttpAgent"
}
