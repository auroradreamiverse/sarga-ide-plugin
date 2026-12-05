plugins {
    id("sarga-ide.jvm-module")
}

dependencies {
    api(project(":sarga-ide-plugin:shared.contracts"))
    "integrationTestImplementation"(project(":sarga-ide-plugin:integration.gradle"))
    "integrationTestImplementation"(project(":sarga-ide-plugin:integration.sarga-sdk"))
    "integrationTestImplementation"(project(":sarga-ide-plugin:execution.build"))
    "integrationTestImplementation"(project(":sarga-ide-plugin:execution.run"))
    "integrationTestImplementation"(project(":sarga-ide-plugin:execution.debugger"))
    "integrationTestImplementation"(project(":sarga-ide-plugin:execution.runtime-inspection"))
    "integrationTestImplementation"(project(":sarga-ide-plugin:creative.artefacts"))
}
