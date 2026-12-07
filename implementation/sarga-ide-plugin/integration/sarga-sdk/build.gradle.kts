plugins {
    id("sarga-ide.jvm-module")
}

kotlin.target.compilations.named("integrationTest") {
    associateWith(kotlin.target.compilations.getByName("main"))
}

dependencies {
    // The adapter invokes the Sarga SDK CLI at runtime.
    api(project(":sarga-ide-plugin:shared.contracts"))
    implementation(libs.jackson.databind)
    implementation(libs.snakeyaml.engine)
    "integrationTestImplementation"(libs.jackson.databind)
    "integrationTestImplementation"(libs.snakeyaml.engine)
}
