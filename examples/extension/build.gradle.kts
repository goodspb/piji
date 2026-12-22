plugins {
    id("piji.java-conventions")
    application
}

description = "An in-process extension: a todo tool, a /todos command, a bash guard and a turn counter."

dependencies {
    implementation(project(":piji-coding-agent"))
}

application {
    mainClass = "com.goodspb.piji.examples.extension.ExtensionDemo"
}
