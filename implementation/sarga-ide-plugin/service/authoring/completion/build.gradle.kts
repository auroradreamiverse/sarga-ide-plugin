plugins {
    id("sarga-ide.jvm-module")
}

dependencies {
    api(project(":sarga-ide-plugin:shared.contracts"))
    implementation(libs.jackson.databind)
}

tasks.named<Test>("integrationTest") {
    // The bundled catalogue tests load and index both installed dialect resources.
    maxHeapSize = "4g"
}

providers.gradleProperty("sargaCatalogueDirectory").orNull?.let { catalogue ->
    sourceSets.main { resources.setSrcDirs(emptyList<String>()) }
    tasks.processResources { from(catalogue) { into("catalogue") } }
}
