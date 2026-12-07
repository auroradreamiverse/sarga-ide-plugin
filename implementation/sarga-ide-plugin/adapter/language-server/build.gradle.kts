plugins {
    id("sarga-ide.jvm-module")
    application
}

application {
    mainClass.set("aurora.dreamiverse.sarga.ide.adapter.languageserver.LanguageServerMain")
}

kotlin.target.compilations.named("integrationTest") {
    associateWith(kotlin.target.compilations.getByName("main"))
}

// The tests load the bundled Kotlin and Java authoring catalogues in the same server.
tasks.withType<Test>().configureEach {
    maxHeapSize = "2g"
}

dependencies {
    implementation(libs.lsp4j)
    implementation(libs.gson)
    listOf(
        "shared.contracts",
        "integration.gradle",
        "integration.sarga-sdk",
        "client.project",
        "client.authoring",
        "client.execution",
        "client.creative",
        "client.verification",
        "client.delivery",
        "project.model",
        "project.scaffolding",
        "authoring.analysis",
        "authoring.completion",
        "execution.build",
        "execution.run",
        "execution.debugger",
        "execution.runtime-inspection",
        "creative.artefacts",
        "creative.pipelines",
        "creative.assets",
        "creative.storyboards",
        "creative.media",
        "verification.testing",
        "delivery.distribution",
    ).forEach { implementation(project(":sarga-ide-plugin:$it")) }
}
