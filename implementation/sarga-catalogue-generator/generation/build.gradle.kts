plugins {
    id("sarga-ide.jvm-module")
}

dependencies {
    implementation(libs.kotlin.compiler.embeddable)
    implementation(libs.jackson.databind)
    implementation(libs.tm4e.core)
    runtimeOnly(libs.gson)
    runtimeOnly(libs.joni)
    runtimeOnly(libs.snakeyaml.engine)
}
