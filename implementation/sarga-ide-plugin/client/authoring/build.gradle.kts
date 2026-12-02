plugins {
    id("sarga-ide.jvm-module")
}

dependencies {
    api(project(":sarga-ide-plugin:shared.contracts"))
    testImplementation(project(":sarga-ide-plugin:authoring.analysis"))
    testImplementation(project(":sarga-ide-plugin:authoring.completion"))
    testImplementation(project(":sarga-ide-plugin:integration.sarga-sdk"))
    "integrationTestImplementation"(project(":sarga-ide-plugin:authoring.analysis"))
    "integrationTestImplementation"(project(":sarga-ide-plugin:authoring.completion"))
    "integrationTestImplementation"(project(":sarga-ide-plugin:authoring.documentation"))
    "integrationTestImplementation"(project(":sarga-ide-plugin:integration.sarga-sdk"))
}
