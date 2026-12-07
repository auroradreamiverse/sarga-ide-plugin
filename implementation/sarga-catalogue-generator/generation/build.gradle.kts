plugins {
    id("sarga-ide.jvm-module")
}

dependencies {
    implementation(libs.kotlin.compiler.embeddable)
    implementation(libs.jackson.databind)
    implementation(libs.tm4e.core)
    "integrationTestImplementation"(libs.jackson.databind)
    runtimeOnly(libs.gson)
    runtimeOnly(libs.joni)
    runtimeOnly(libs.snakeyaml.engine)
}

val checkoutDirectory = providers.gradleProperty("sargaCheckout")
val checkoutRevision = providers.gradleProperty("sargaRevision")
val templateInput = providers.gradleProperty("catalogueTemplates")
val publicAuthoringFingerprints = providers.gradleProperty("sargaAuthoringFingerprints")
val catalogueOutput =
    providers
        .gradleProperty("catalogueOutput")
        .map { file(it) }
        .orElse(layout.buildDirectory.dir("catalogue").map { it.asFile })
val catalogueRuntimeClasspath = sourceSets.main.get().runtimeClasspath

tasks.named<Test>("integrationTest") {
    // The pinned checkout test regenerates and compares both complete dialect bundles.
    maxHeapSize = "4g"
    systemProperty("sarga.catalogue.runtimeClasspath", catalogueRuntimeClasspath.asPath)
}

tasks.register<JavaExec>("generateCatalogue") {
    group = "sarga"
    description = "Generate both Sarga dialect catalogues from a pinned, read-only checkout."
    mainClass = "aurora.dreamiverse.sarga.ide.catalogue.CatalogueGenerator"
    classpath = catalogueRuntimeClasspath
    javaLauncher =
        javaToolchains.launcherFor {
            languageVersion =
                JavaLanguageVersion.of(
                    libs.versions.jvm
                        .get()
                        .toInt(),
                )
        }
    argumentProviders.add {
        listOf(
            checkoutDirectory.get(),
            checkoutRevision.get(),
            catalogueOutput.get().absolutePath,
        ) +
            listOfNotNull(
                templateInput.orNull,
                publicAuthoringFingerprints.orNull?.let { "--fingerprints=${file(it).absolutePath}" },
            )
    }
    outputs.dir(catalogueOutput)
    outputs.upToDateWhen { false }
}
