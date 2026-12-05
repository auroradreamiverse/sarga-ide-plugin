plugins {
    id("sarga-ide.jvm-module")
}

dependencies {
    api(project(":sarga-ide-plugin:shared.contracts"))
    implementation(libs.jackson.databind)
    implementation(libs.snakeyaml.engine)
    "integrationTestImplementation"(project(":sarga-ide-plugin:integration.sarga-sdk"))
}
