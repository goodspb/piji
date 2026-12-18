plugins {
    id("piji.java-conventions")
    application
}

description = "The piji command line: print and JSON modes on top of the coding agent SDK."

dependencies {
    implementation(project(":piji-coding-agent"))
    // Used through its programmatic API only, so no annotation processor or reflection is involved.
    implementation(libs.picocli)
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
