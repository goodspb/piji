plugins {
    id("piji.java-library")
}

description = "Sessions for long-lived agents: conversations kept in a store of your choice, and compaction."

dependencies {
    api(project(":piji-agent"))
}
