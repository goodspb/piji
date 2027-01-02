plugins {
    id("piji.java-library")
}

description = "Sessions for long-lived agents: compaction and the messages a session adds to a conversation."

dependencies {
    api(project(":piji-agent"))
}
