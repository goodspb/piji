plugins {
    id("piji.java-library")
}

description = "Agent runtime: the agent loop, tools, hooks and events."

dependencies {
    api(project(":piji-ai"))
}
