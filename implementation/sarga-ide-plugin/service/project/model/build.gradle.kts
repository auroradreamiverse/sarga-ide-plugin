plugins {
    id("sarga-ide.jvm-module")
}

dependencies {
    api(project(":sarga-ide-plugin:shared.contracts"))
    implementation(libs.gson)
    "integrationTestImplementation"(project(":sarga-ide-plugin:integration.gradle"))
    "integrationTestImplementation"(project(":sarga-ide-plugin:integration.sarga-sdk"))
    "integrationTestImplementation"(testFixtures(project(":sarga-ide-plugin:integration.sarga-sdk")))
}
