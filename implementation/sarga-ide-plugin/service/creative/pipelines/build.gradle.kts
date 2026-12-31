plugins {
    id("sarga-ide.jvm-module")
}

dependencies {
    api(project(":sarga-ide-plugin:shared.contracts"))
    "integrationTestImplementation"(project(":sarga-ide-plugin:integration.sarga-sdk"))
    "integrationTestImplementation"(testFixtures(project(":sarga-ide-plugin:integration.sarga-sdk")))
    "integrationTestImplementation"(libs.jackson.databind)
    "integrationTestImplementation"(libs.snakeyaml.engine)
}
