plugins {
    id("sarga-ide.jvm-module")
}

dependencies {
    api(project(":sarga-ide-plugin:shared.contracts"))
    implementation(libs.jackson.databind)
    implementation(libs.snakeyaml.engine)
    testImplementation(project(":sarga-ide-plugin:integration.gradle"))
    "integrationTestImplementation"(project(":sarga-ide-plugin:integration.gradle"))
    "integrationTestImplementation"(project(":sarga-ide-plugin:integration.sarga-sdk"))
}

tasks.processResources {
    from(rootProject.layout.projectDirectory) {
        include("gradlew", "gradlew.bat", "gradle/wrapper/gradle-wrapper.*")
        into("scaffolding/wrapper")
    }
}
