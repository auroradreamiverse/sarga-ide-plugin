plugins {
    id("sarga-ide.jvm-module")
    application
}

application {
    mainClass.set("aurora.dreamiverse.sarga.ide.adapter.debugprotocol.DebugAdapterMain")
}

kotlin.target.compilations.named("integrationTest") {
    associateWith(kotlin.target.compilations.getByName("main"))
}

dependencies {
    implementation(libs.lsp4j.debug)
    implementation(libs.gson)
    listOf(
        "shared.contracts",
        "integration.gradle",
        "integration.sarga-sdk",
        "client.execution",
        "execution.build",
        "execution.run",
        "execution.debugger",
        "execution.runtime-inspection",
        "creative.artefacts",
    ).forEach { implementation(project(":sarga-ide-plugin:$it")) }
}
