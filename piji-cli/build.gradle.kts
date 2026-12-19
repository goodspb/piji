plugins {
    id("piji.java-conventions")
    application
}

description = "The piji command line: interactive, print and JSON modes on top of the coding agent SDK."

dependencies {
    implementation(project(":piji-coding-agent"))
    // Used through its programmatic API only, so no annotation processor or reflection is involved.
    implementation(libs.picocli)
    // Line editing and output above the prompt in interactive mode (JLine 4, which needs Java 11+ and ships real
    // JPMS modules). The terminal uses JLine's built-in exec provider (stty), so JNA is not needed.
    implementation(libs.jline.reader)
    implementation(libs.jline.terminal)
}

application {
    mainModule = "com.goodspb.piji.cli"
    mainClass = "com.goodspb.piji.cli.Main"
    applicationName = "piji"
}

tasks.compileJava {
    // `piji --version` reads the module version.
    options.javaModuleVersion = provider { project.version.toString() }
}
