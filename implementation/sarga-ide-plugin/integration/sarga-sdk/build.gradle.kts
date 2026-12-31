plugins {
    id("sarga-ide.jvm-module")
    id("java-test-fixtures")
}

kotlin.target.compilations.named("integrationTest") {
    associateWith(kotlin.target.compilations.getByName("main"))
}

dependencies {
    // The adapter invokes the Sarga SDK CLI at runtime.
    api(project(":sarga-ide-plugin:shared.contracts"))
    implementation(libs.jackson.databind)
    implementation(libs.snakeyaml.engine)
    testFixturesImplementation(libs.jackson.databind)
    "integrationTestImplementation"(testFixtures(project))
    "integrationTestImplementation"(libs.jackson.databind)
    "integrationTestImplementation"(libs.snakeyaml.engine)
}
