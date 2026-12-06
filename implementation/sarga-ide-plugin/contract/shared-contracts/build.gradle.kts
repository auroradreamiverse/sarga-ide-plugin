plugins {
    id("sarga-ide.jvm-module")
}

dependencies {
    testImplementation(libs.gson)
    "integrationTestImplementation"(project(":sarga-ide-plugin:adapter.language-server"))
    "integrationTestImplementation"(project(":sarga-ide-plugin:integration.sarga-sdk"))
}
