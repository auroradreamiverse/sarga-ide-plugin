plugins {
    id("sarga-ide.jvm-module")
}

dependencies {
    "integrationTestImplementation"(project(":sarga-ide-plugin:adapter.language-server"))
    "integrationTestImplementation"(project(":sarga-ide-plugin:integration.sarga-sdk"))
}
