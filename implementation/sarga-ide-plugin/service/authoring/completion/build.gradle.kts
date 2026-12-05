plugins {
    id("sarga-ide.jvm-module")
}

dependencies {
    api(project(":sarga-ide-plugin:shared.contracts"))
    implementation(libs.jackson.databind)
}

providers.gradleProperty("sargaCatalogueDirectory").orNull?.let { catalogue ->
    sourceSets.main { resources.setSrcDirs(emptyList<String>()) }
    tasks.processResources { from(catalogue) { into("catalogue") } }
}
