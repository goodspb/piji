plugins {
    id("piji.java-conventions")
    application
}

description = "Behavioral evals: compare harness configurations on real tasks with real models. Not published."

dependencies {
    implementation(project(":piji-coding-agent"))
}

application {
    mainModule = "com.goodspb.piji.evals"
    mainClass = "com.goodspb.piji.evals.Main"
}

tasks.run {
    // The cases are found and the results written relative to the repository.
    workingDir = rootProject.projectDir
    systemProperty("piji.version", project.version.toString())
}

tasks.test {
    // A stand-in for a real key: a test checks that the agent's commands cannot see it.
    environment("PIJI_EVAL_TEST_API_KEY", "secret")
    // Tests grade these projects.
    inputs.dir("cases")
}
