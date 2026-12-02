plugins {
    id("sarga-ide.jvm-module")
}

dependencies {
    api(project(":sarga-ide-plugin:shared.contracts"))
    implementation(libs.jackson.databind)
    "integrationTestImplementation"(project(":sarga-ide-plugin:integration.sarga-sdk"))
}
