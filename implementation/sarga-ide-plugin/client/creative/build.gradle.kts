plugins {
    id("sarga-ide.jvm-module")
}

dependencies {
    api(project(":sarga-ide-plugin:shared.contracts"))
    "integrationTestImplementation"(project(":sarga-ide-plugin:integration.sarga-sdk"))
    "integrationTestImplementation"(testFixtures(project(":sarga-ide-plugin:integration.sarga-sdk")))
    "integrationTestImplementation"(project(":sarga-ide-plugin:creative.artefacts"))
    "integrationTestImplementation"(project(":sarga-ide-plugin:creative.pipelines"))
    "integrationTestImplementation"(project(":sarga-ide-plugin:creative.assets"))
    "integrationTestImplementation"(project(":sarga-ide-plugin:creative.storyboards"))
    "integrationTestImplementation"(project(":sarga-ide-plugin:creative.media"))
}
