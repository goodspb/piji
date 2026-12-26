plugins {
    id("piji.java-conventions")
}

description = "Behavioral evals: compare harness configurations on real tasks with real models. Not published."

dependencies {
    implementation(project(":piji-coding-agent"))
}

tasks.test {
    // A stand-in for a real key: a test checks that the agent's commands cannot see it.
    environment("PIJI_EVAL_TEST_API_KEY", "secret")
}
