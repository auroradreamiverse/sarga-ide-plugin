plugins {
    id("sarga-ide.jvm-module")
}

dependencies {
    api(project(":sarga-ide-plugin:shared.contracts"))
    testImplementation(project(":sarga-ide-plugin:project.model"))
    testImplementation(project(":sarga-ide-plugin:project.scaffolding"))
    testImplementation(project(":sarga-ide-plugin:integration.gradle"))
    testImplementation(project(":sarga-ide-plugin:integration.sarga-sdk"))
    "integrationTestImplementation"(project(":sarga-ide-plugin:project.model"))
    "integrationTestImplementation"(project(":sarga-ide-plugin:project.scaffolding"))
    "integrationTestImplementation"(project(":sarga-ide-plugin:integration.gradle"))
    "integrationTestImplementation"(project(":sarga-ide-plugin:integration.sarga-sdk"))
    "integrationTestImplementation"(testFixtures(project(":sarga-ide-plugin:integration.sarga-sdk")))
}
