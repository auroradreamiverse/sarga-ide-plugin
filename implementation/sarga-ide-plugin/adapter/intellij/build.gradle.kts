import org.gradle.testing.jacoco.plugins.JacocoTaskExtension
import org.jetbrains.intellij.platform.gradle.IntelliJPlatformType
import org.jetbrains.intellij.platform.gradle.TestFrameworkType
import org.jetbrains.intellij.platform.gradle.tasks.PrepareSandboxTask
import org.jetbrains.intellij.platform.gradle.tasks.VerifyPluginTask

plugins {
    id("sarga-ide.jvm-module")
    id("org.jetbrains.intellij.platform")
}

dependencies {
    implementation(project(":sarga-ide-plugin:shared.contracts"))
    implementation(libs.tm4e.core)
    implementation(libs.joni)
    implementation(platform(libs.jackson.bom))
    implementation(libs.jackson.databind)
    implementation(libs.bouncycastle.openpgp)
    testImplementation(platform(libs.jackson.bom))
    testImplementation("junit:junit:4.13.2")
    testImplementation(project(":sarga-ide-plugin:integration.sarga-sdk"))
    testImplementation(testFixtures(project(":sarga-ide-plugin:integration.sarga-sdk")))
    testRuntimeOnly("org.junit.vintage:junit-vintage-engine:${libs.versions.junit.get()}")
    "integrationTestImplementation"(libs.gson)

    intellijPlatform {
        intellijIdea(libs.versions.intellij)
        testFramework(TestFrameworkType.Platform)
        pluginVerifier("1.411")
    }
}

intellijPlatform {
    pluginVerification {
        ides { create(IntelliJPlatformType.IntellijIdea, libs.versions.intellij.get()) }
    }
    pluginConfiguration {
        version.set(providers.gradleProperty("sargaIdeVersion"))
        ideaVersion {
            sinceBuild.set("261.26222.65")
            untilBuild.set(provider { null })
        }
    }
}

kotlin.target.compilations.named("integrationTest") {
    associateWith(kotlin.target.compilations.getByName("main"))
}

val catalogueResources =
    providers
        .gradleProperty("sargaCatalogueDirectory")
        .map { file(it) }
        .orElse(
            project(":sarga-ide-plugin:authoring.completion")
                .layout.projectDirectory
                .dir("src/main/resources/catalogue")
                .asFile,
        )
val grammarLicenses =
    project(":sarga-catalogue-generator:generation")
        .layout.projectDirectory
        .dir("src/main/resources/grammars")
val grammarExtractor = rootProject.layout.projectDirectory.file("build-logic/scripts/extract-grammars.mjs")
val syntaxDirectory = layout.buildDirectory.dir("syntaxes")
val extractGrammars =
    tasks.register<Exec>("extractGrammars") {
        inputs.dir(catalogueResources)
        inputs.file(grammarExtractor)
        outputs.dir(syntaxDirectory)
        commandLine("node", grammarExtractor.asFile)
        argumentProviders.add {
            listOf(catalogueResources.get().absolutePath, syntaxDirectory.get().asFile.absolutePath)
        }
    }
tasks.processResources {
    dependsOn(extractGrammars)
    from(syntaxDirectory) { into("syntaxes") }
    from(grammarLicenses) {
        include("LICENSE-*.txt")
        into("licenses")
    }
}

val suppliedArchive = providers.gradleProperty("sargaIntellijZip").map { file(it) }
val presentationBundle = providers.gradleProperty("sargaPresentationBundleDirectory")
val presentationPublisher = providers.gradleProperty("sargaPresentationPublisherKey")
val presentationFingerprint = providers.gradleProperty("sargaPresentationPublisherFingerprint")
val presentationInputs = listOf(presentationBundle, presentationPublisher, presentationFingerprint)
val bundlePresentation = presentationInputs.any { it.isPresent }
val stagedPresentation = layout.buildDirectory.dir("presentation")
val presentationBuildRuntime =
    configurations.create("presentationBuildRuntime") {
        isCanBeConsumed = false
    }
dependencies.add(presentationBuildRuntime.name, "org.jetbrains.kotlin:kotlin-stdlib:${libs.versions.kotlin.get()}")
val stagePresentation =
    tasks.register<JavaExec>("stagePresentation") {
        dependsOn(tasks.classes)
        onlyIf { bundlePresentation }
        mainClass.set("aurora.dreamiverse.sarga.ide.adapter.intellij.IntellijPresentationBundleStager")
        classpath = sourceSets.main.get().runtimeClasspath + presentationBuildRuntime
        inputs.dir(presentationBundle.map { file(it) }).optional()
        inputs.file(presentationPublisher.map { file(it) }).optional()
        inputs.property("publisherFingerprint", presentationFingerprint.orElse(""))
        outputs.dir(stagedPresentation)
        doFirst {
            require(presentationInputs.all { it.isPresent }) {
                "The IntelliJ Presentation package requires a signed bundle, approved publisher key and fingerprint."
            }
        }
        argumentProviders.add {
            listOf(
                file(presentationBundle.get()).absolutePath,
                file(presentationPublisher.get()).absolutePath,
                presentationFingerprint.get(),
                stagedPresentation.get().asFile.absolutePath,
            )
        }
    }

tasks.withType<PrepareSandboxTask>().configureEach {
    for (name in listOf("language-server", "debug-protocol")) {
        val server = project(":sarga-ide-plugin:adapter.$name")
        dependsOn("${server.path}:installDist")
        from(server.layout.buildDirectory.dir("install/${server.name}/lib")) {
            into(pluginName.map { "$it/servers/$name/lib" })
        }
    }
    if (bundlePresentation) {
        dependsOn(stagePresentation)
        from(stagedPresentation) { into(pluginName.map { "$it/presentation" }) }
    }
    if (name == "prepareTestSandbox" && suppliedArchive.isPresent) {
        inputs.file(suppliedArchive)
        doLast {
            val installed = pluginDirectory.get().asFile
            val archiveRoot = pluginName.get()
            project.sync {
                from(zipTree(suppliedArchive.get())) {
                    include("$archiveRoot/**")
                    eachFile { relativePath = RelativePath(true, *relativePath.segments.drop(1).toTypedArray()) }
                    includeEmptyDirs = false
                }
                into(installed)
            }
        }
    }
}

configurations.runtimeClasspath {
    exclude(group = "org.jetbrains.kotlin", module = "kotlin-stdlib")
}

val buildArchive = tasks.named<Zip>("buildPlugin")
if (bundlePresentation) buildArchive.configure { archiveClassifier.set("macos-arm64") }
val verifiedArchive = layout.file(suppliedArchive).orElse(buildArchive.flatMap { it.archiveFile })
val verificationReports = providers.gradleProperty("sargaIntellijVerificationReports").map { file(it) }

tasks.named<VerifyPluginTask>("verifyPlugin") {
    if (!suppliedArchive.isPresent) dependsOn(buildArchive)
    archiveFile.set(verifiedArchive)
    if (verificationReports.isPresent) verificationReportsDirectory.set(layout.dir(verificationReports))
}
tasks.withType<Test>().configureEach {
    systemProperty("java.awt.headless", "true")
    // Match canonical SDK paths to the IntelliJ fixture's allowed temporary root.
    systemProperty("java.io.tmpdir", temporaryDir.canonicalPath)
    extensions.configure<JacocoTaskExtension> {
        // The IntelliJ plugin loader may define classes without a code source in the platform fixture.
        isIncludeNoLocationClasses = true
        includes = listOf("aurora.dreamiverse.sarga.ide.adapter.intellij.*")
    }
}

tasks.named<Test>("test") {
    filter {
        if (!providers.environmentVariable("SARGA_INTELLIJ_PRESENTATION_CANDIDATE_STORE").isPresent) {
            excludeTestsMatching("*.IntellijPresentationStartupTest.testCandidateZipProvisionsPresentation")
        }
        if (!providers.environmentVariable("SARGA_INTELLIJ_TENALI").isPresent) {
            excludeTestsMatching("*.IntellijPresentationStartupTest.testInstalledZipOpensTenaliGalleryAndExactPlayers")
        }
        if (!providers.environmentVariable("SARGA_INTELLIJ_PRESENTATION_PROJECT").isPresent) {
            excludeTestsMatching(
                "*.IntellijPresentationStartupTest.testInstalledZipProvisionsAndReadsLotusRingWithoutAnSdk",
            )
        }
    }
    if (suppliedArchive.isPresent) {
        inputs.file(suppliedArchive)
        systemProperty("sarga.intellij.zip", suppliedArchive.get().absolutePath)
    }
}
tasks.named<Test>("integrationTest") {
    if (!suppliedArchive.isPresent) dependsOn(buildArchive)
    inputs.file(verifiedArchive)
    doFirst {
        systemProperty("sarga.intellij.zip", verifiedArchive.get().asFile.absolutePath)
    }
}
