plugins {
    id("sarga-ide.jvm-module")
}

dependencies {
    api(project(":sarga-ide-plugin:shared.contracts"))
    implementation(libs.gradle.tooling.api)
    implementation(libs.jackson.databind)
    runtimeOnly(libs.slf4j.simple)
}
