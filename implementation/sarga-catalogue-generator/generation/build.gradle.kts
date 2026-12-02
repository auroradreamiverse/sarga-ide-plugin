plugins {
    id("sarga-ide.jvm-module")
}

dependencies {
    implementation(libs.kotlin.compiler.embeddable)
    implementation(libs.jackson.databind)
}
