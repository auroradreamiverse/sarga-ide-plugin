plugins {
    base
}

val npm = if (System.getProperty("os.name").startsWith("Windows")) "npm.cmd" else "npm"
val adapterRoot = layout.projectDirectory
val extensionDirectory = layout.buildDirectory.dir("extension")
val syntaxDirectory = layout.buildDirectory.dir("syntaxes")
val catalogueDirectory =
    providers
        .gradleProperty("sargaCatalogueDirectory")
        .map { file(it) }
        .orElse(
            project(":sarga-ide-plugin:authoring.completion")
                .layout.projectDirectory
                .dir("src/main/resources/catalogue")
                .asFile,
        )
val grammarInputs = project(":sarga-catalogue-generator:generation")
    .layout.projectDirectory.dir("src/main/resources/grammars")
val languageServer = project(":sarga-ide-plugin:adapter.language-server")
val debugServer = project(":sarga-ide-plugin:adapter.debug-protocol")
val presentationBundle = providers.gradleProperty("sargaPresentationBundleDirectory")
val presentationPublisher = providers.gradleProperty("sargaPresentationPublisherKey")
val presentationFingerprint = providers.gradleProperty("sargaPresentationPublisherFingerprint")
val presentationJava = providers.gradleProperty("sargaPresentationJavaHome")
val presentationProperties = listOf(presentationBundle, presentationPublisher, presentationFingerprint, presentationJava)
val bundlePresentation = presentationProperties.any { it.isPresent }
val stagedPresentation = layout.buildDirectory.dir("presentation")

val npmCi = tasks.register<Exec>("npmCi") {
    inputs.files("package.json", "package-lock.json")
    outputs.dir("node_modules")
    workingDir(adapterRoot)
    commandLine(npm, "ci", "--ignore-scripts", "--no-audit", "--no-fund")
}

val compileTypeScript = tasks.register<Exec>("compileTypeScript") {
    dependsOn(npmCi)
    inputs.files("package.json", "package-lock.json", "tsconfig.json")
    inputs.dir("src")
    inputs.files(fileTree("test"))
    outputs.dir("out")
    workingDir(adapterRoot)
    commandLine(npm, "run", "compile")
}

val grammarExtractor = rootProject.layout.projectDirectory.file("build-logic/scripts/extract-grammars.mjs")
val extractGrammars =
    tasks.register<Exec>("extractGrammars") {
        inputs.dir(catalogueDirectory)
        inputs.file(grammarExtractor)
        outputs.dir(syntaxDirectory)
        commandLine("node", grammarExtractor.asFile)
        argumentProviders.add {
            listOf(catalogueDirectory.get().absolutePath, syntaxDirectory.get().asFile.absolutePath)
        }
    }

val manifestScript = rootProject.layout.projectDirectory.file("build-logic/scripts/stage-vscode-manifests.mjs")
val stagedManifestDirectory = layout.buildDirectory.dir("manifests")
val extensionVersion =
    providers.gradleProperty("sargaVsCodeVersion").orElse(providers.gradleProperty("sargaIdeVersion"))
val stageManifests =
    tasks.register<Exec>("stageManifests") {
        inputs.files("package.json", "package-lock.json", manifestScript)
        inputs.property("extensionVersion", extensionVersion)
        outputs.dir(stagedManifestDirectory)
        workingDir(adapterRoot)
        commandLine("node", manifestScript.asFile, stagedManifestDirectory.get().asFile)
        argumentProviders.add { listOf(extensionVersion.get()) }
    }

val stagePresentation = tasks.register<Exec>("stagePresentation") {
    dependsOn(compileTypeScript)
    onlyIf { bundlePresentation }
    val script = rootProject.layout.projectDirectory.file("build-logic/scripts/stage-vscode-presentation.mjs")
    val verifier = file("out/src/PresentationBundle.js")
    inputs.files(script, verifier)
    inputs.dir(presentationBundle.map { file(it) }).optional()
    inputs.file(presentationPublisher.map { file(it) }).optional()
    inputs.property("publisherFingerprint", presentationFingerprint.orElse(""))
    inputs.dir(presentationJava.map { file(it) }).optional()
    outputs.dir(stagedPresentation)
    doFirst {
        require(presentationProperties.all { it.isPresent }) {
            "A Presentation VSIX requires the signed bundle, approved publisher key and fingerprint, and macOS ARM64 Java runtime."
        }
        require(file(presentationJava.get()).resolve("bin/java").canExecute()) {
            "The supplied Presentation Java launcher is not executable."
        }
    }
    commandLine("node", script.asFile, verifier)
    argumentProviders.add {
        listOf(
            file(presentationBundle.get()).absolutePath,
            file(presentationPublisher.get()).absolutePath,
            presentationFingerprint.get(),
            file(presentationJava.get()).absolutePath,
            stagedPresentation.get().asFile.absolutePath,
        )
    }
}

val stageExtension = tasks.register<Sync>("stageExtension") {
    dependsOn(
        compileTypeScript,
        extractGrammars,
        stageManifests,
        "${languageServer.path}:installDist",
        "${debugServer.path}:installDist",
    )
    into(extensionDirectory)
    from(stagedManifestDirectory)
    from("language-configuration.json", "README.md", "sarga-activity.svg")
    from("out/src") { into("out/src") }
    from(syntaxDirectory) { into("syntaxes") }
    from(grammarInputs) {
        include("LICENSE-*.txt")
        into("licenses")
    }
    for ((name, server) in listOf("language-server" to languageServer, "debug-protocol" to debugServer)) {
        from(server.layout.buildDirectory.dir("install/${server.name}/lib")) { into("servers/$name/lib") }
    }
    if (bundlePresentation) {
        dependsOn(stagePresentation)
        from(stagedPresentation) { into("presentation") }
        from(presentationJava.map { file(it) }) {
            into("presentation-java")
            eachFile {
                permissions { unix(if (file.canExecute()) "0755" else "0644") }
            }
        }
    }
    preserve { include("node_modules/**") }
}

val installExtensionDependencies = tasks.register<Exec>("installExtensionDependencies") {
    dependsOn(stageExtension)
    inputs.files(
        stagedManifestDirectory.map { it.file("package.json") },
        stagedManifestDirectory.map { it.file("package-lock.json") },
    )
    outputs.dir(extensionDirectory.map { it.dir("node_modules") })
    workingDir(extensionDirectory)
    commandLine(npm, "ci", "--omit=dev", "--ignore-scripts", "--no-audit", "--no-fund")
}

val verifyPackagedActivation = tasks.register<Exec>("verifyPackagedActivation") {
    group = "verification"
    description = "Load the staged extension entry point with its production dependencies."
    dependsOn(installExtensionDependencies)
    workingDir(adapterRoot)
    commandLine("node", "out/test/verifyPackagedActivation.js", extensionDirectory.get().asFile)
}

tasks.register<Exec>("packageVsix") {
    dependsOn(verifyPackagedActivation)
    val output = layout.buildDirectory.file("distributions/sarga-ide-plugin.vsix")
    inputs.dir(extensionDirectory)
    outputs.file(output)
    workingDir(extensionDirectory)
    doFirst { output.get().asFile.parentFile.mkdirs() }
    commandLine("node", file("node_modules/@vscode/vsce/vsce"), "package", "--out", output.get().asFile)
    if (bundlePresentation) args("--target", "darwin-arm64")
}

tasks.assemble { dependsOn(stageExtension) }
val test =
    tasks.register<Exec>("test") {
        group = "verification"
        dependsOn(compileTypeScript)
        workingDir(adapterRoot)
        commandLine(npm, "run", "test:unit")
    }
tasks.check { dependsOn(test) }
tasks.register<Exec>("integrationTest") {
    group = "verification"
    description = "Run local Node integration tests against the language server."
    dependsOn(compileTypeScript, "${languageServer.path}:installDist", "${debugServer.path}:installDist")
    environment(
        "SARGA_TEST_LSP_LIB",
        languageServer.layout.buildDirectory.dir("install/${languageServer.name}/lib").get().asFile,
    )
    environment(
        "SARGA_TEST_DAP_LIB",
        debugServer.layout.buildDirectory.dir("install/${debugServer.name}/lib").get().asFile,
    )
    workingDir(adapterRoot)
    commandLine(npm, "run", "test:integration")
}

tasks.register<Exec>("verifyVsix") {
    group = "verification"
    description = "Install and verify a supplied VSIX in an isolated editor profile."
    dependsOn(compileTypeScript)
    workingDir(adapterRoot)
    if (providers.environmentVariable("SARGA_VSCODE_CANDIDATE_HEADLESS").isPresent) {
        commandLine("node", "out/test/runHost.js")
    } else {
        commandLine(npm, "run", "verify:vsix")
    }
}
tasks.clean { delete("out") }
