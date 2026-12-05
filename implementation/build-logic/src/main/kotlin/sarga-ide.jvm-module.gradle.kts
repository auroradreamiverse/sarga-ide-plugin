import org.gradle.api.artifacts.dsl.LockMode
plugins {
    id("org.jetbrains.kotlin.jvm")
    jacoco
}

dependencyLocking {
    lockAllConfigurations()
    lockMode.set(LockMode.STRICT)
}

val versions = extensions.getByType<VersionCatalogsExtension>().named("libs")
val jvmVersion =
    versions
        .findVersion("jvm")
        .get()
        .requiredVersion
        .toInt()
val junitVersion = versions.findVersion("junit").get().requiredVersion

kotlin {
    jvmToolchain(jvmVersion)
}

sourceSets.configureEach {
    java.setSrcDirs(emptyList<String>())
}

jacoco {
    toolVersion = versions.findVersion("jacoco").get().requiredVersion
}

testing {
    suites {
        named<JvmTestSuite>("test") {
            useJUnitJupiter(junitVersion)
        }

        register<JvmTestSuite>("integrationTest") {
            useJUnitJupiter(junitVersion)
            dependencies {
                implementation(project())
            }
        }
    }
}

tasks.withType<AbstractArchiveTask>().configureEach {
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}

tasks.check {
    dependsOn(testing.suites.named("integrationTest"))
}

tasks.test {
    finalizedBy(tasks.jacocoTestReport)
}

tasks.jacocoTestReport {
    reports.xml.required.set(true)
}

val integrationTest = tasks.named<Test>("integrationTest")
val integrationCoverage =
    tasks.register<JacocoReport>("jacocoIntegrationTestReport") {
        executionData(integrationTest.get())
        sourceSets(sourceSets.main.get())
        reports.xml.required.set(true)
    }

integrationTest.configure {
    finalizedBy(integrationCoverage)
}

val coverageInputs =
    tasks.register<CoverageInputs>("coverageInputs") {
        val main = sourceSets.main.get()
        dependsOn(tasks.classes)
        moduleDirectory.set(project.projectDir.relativeTo(rootProject.projectDir).invariantSeparatorsPath)
        unitExpected.set(
            providers.provider {
                !sourceSets.test
                    .get()
                    .allSource
                    .matching { include("**/*.kt", "**/*.java") }
                    .isEmpty
            },
        )
        integrationExpected.set(
            providers.provider {
                !sourceSets["integrationTest"].allSource.matching { include("**/*.kt", "**/*.java") }.isEmpty
            },
        )
        classes.from(main.output.classesDirs)
        manifest.set(layout.buildDirectory.file("coverage-inputs/module.tsv"))
    }

val combinedExecution =
    layout.buildDirectory.dir("jacoco").map { directory ->
        directory.asFileTree.matching { include("test.exec", "integrationTest.exec") }
    }
tasks.register<JacocoReport>("jacocoCombinedReport") {
    dependsOn(coverageInputs)
    mustRunAfter(tasks.test, integrationTest)
    executionData.from(combinedExecution)
    sourceSets(sourceSets.main.get())
    reports.xml.required.set(true)
    reports.html.required.set(true)
}

tasks.register("securityInputs") {
    dependsOn(coverageInputs)
    val compileClasspath = configurations.compileClasspath.get()
    val scopes =
        configurations.matching {
            it.isCanBeResolved &&
                it.name in
                setOf(
                    "compileClasspath",
                    "runtimeClasspath",
                    "testCompileClasspath",
                    "testRuntimeClasspath",
                    "integrationTestCompileClasspath",
                    "integrationTestRuntimeClasspath",
                    "kotlinCompilerClasspath",
                    "jacocoAgent",
                    "jacocoAnt",
                )
        }
    val output = layout.buildDirectory.dir("security-inputs")
    outputs.dir(output)
    outputs.upToDateWhen { false }
    notCompatibleWithConfigurationCache("Security inventory must resolve the checked dependency graph")
    doLast {
        SecurityDependencyInventory().write(output.get().asFile, scopes.toList(), compileClasspath.files)
    }
}
