import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.dsl.LockMode
import org.gradle.api.artifacts.result.UnresolvedDependencyResult

plugins {
    `kotlin-dsl`
}

dependencyLocking {
    lockAllConfigurations()
    lockMode.set(LockMode.STRICT)
}

dependencies {
    implementation(libs.kotlin.gradle.plugin)
}

kotlin {
    jvmToolchain(
        libs.versions.jvm
            .get()
            .toInt(),
    )
}

val qualityArchitecture = sourceSets.create("qualityArchitecture")
val qualityAnalyzers = configurations.dependencyScope("qualityAnalyzers")
val qualityJars =
    configurations.resolvable("qualityJars") {
        extendsFrom(qualityAnalyzers.get())
        isTransitive = false
    }

dependencies {
    add(qualityAnalyzers.name, "com.pinterest.ktlint:ktlint-cli:${libs.versions.ktlint.get()}:all")
    add(qualityAnalyzers.name, "dev.detekt:detekt-cli:${libs.versions.detekt.get()}:all")
    add(qualityArchitecture.implementationConfigurationName, libs.konsist)
    add(qualityArchitecture.implementationConfigurationName, libs.archunit)
}

tasks.register<Sync>("stageQualityTools") {
    dependsOn(qualityArchitecture.classesTaskName)
    into(layout.buildDirectory.dir("quality-tools"))
    from(qualityJars) {
        into("analyzers")
    }
    from(qualityArchitecture.runtimeClasspath) {
        into("architecture")
    }
}

val securityAnalyzer = configurations.dependencyScope("securityAnalyzer")
val securityPlugin = configurations.dependencyScope("securityPlugin")
val spotbugsRuntime =
    configurations.resolvable("spotbugsRuntime") {
        extendsFrom(securityAnalyzer.get())
    }
val findsecbugsPlugin =
    configurations.resolvable("findsecbugsPlugin") {
        extendsFrom(securityPlugin.get())
        isTransitive = false
    }

dependencies {
    add(securityAnalyzer.name, libs.spotbugs)
    add(securityPlugin.name, libs.findsecbugs)
}

val stageSecurityTools =
    tasks.register<Sync>("stageSecurityTools") {
        into(layout.buildDirectory.dir("security-tools"))
        from(spotbugsRuntime) {
            into("spotbugs")
        }
        from(findsecbugsPlugin) {
            into("plugins")
        }
    }

tasks.register("securityToolInputs") {
    dependsOn(stageSecurityTools)
    val names =
        setOf(
            "compileClasspath",
            "runtimeClasspath",
            "kotlinCompilerClasspath",
            "qualityJars",
            "qualityArchitectureCompileClasspath",
            "qualityArchitectureRuntimeClasspath",
            "spotbugsRuntime",
            "findsecbugsPlugin",
        )
    val scopes = configurations.matching { it.isCanBeResolved && it.name in names }
    val output = layout.buildDirectory.dir("security-inputs")
    outputs.dir(output)
    outputs.upToDateWhen { false }
    notCompatibleWithConfigurationCache("Security inventory must resolve the build tool classpaths")
    doLast {
        val report = output.get().asFile
        report.mkdirs()
        val coordinates = sortedSetOf<String>()
        for (scope in scopes) {
            val result = scope.incoming.resolutionResult
            check(result.allDependencies.none { it is UnresolvedDependencyResult }) {
                "Build tool dependencies did not resolve for ${scope.name}."
            }
            for (component in result.allComponents) {
                val id = component.id as? ModuleComponentIdentifier ?: continue
                coordinates.add("${scope.name}\t${id.group}\t${id.module}\t${id.version}")
            }
        }
        report.resolve("modules.tsv").writeText(coordinates.joinToString("\n", postfix = "\n"))
        report.resolve("scopes.txt").writeText(scopes.map { it.name }.sorted().joinToString("\n", postfix = "\n"))
    }
}
