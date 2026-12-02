import org.jetbrains.intellij.platform.gradle.extensions.intellijPlatform

pluginManagement {
    includeBuild("build-logic")
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

plugins {
    id("org.jetbrains.intellij.platform.settings") version "2.20.1"
}

// The IDE supplies Kotlin for its plugin. Standalone tools still need their own standard library.
gradle.lifecycle.beforeProject {
    if (path != ":sarga-ide-plugin:adapter.intellij") {
        extensions.extraProperties.set("kotlin.stdlib.default.dependency", "true")
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        mavenCentral()
        intellijPlatform { defaultRepositories() }
        exclusiveContent {
            forRepository {
                maven("https://repo.gradle.org/gradle/libs-releases") {
                    name = "gradleToolingReleases"
                }
            }
            filter { includeModule("org.gradle", "gradle-tooling-api") }
        }
        exclusiveContent {
            forRepository {
                ivy {
                    name = "eclipseTm4eRelease"
                    url = uri("https://download.eclipse.org/releases/2026-09/202609091000/plugins/")
                    patternLayout {
                        artifact("[artifact]_[revision].[ext]")
                    }
                    metadataSources { artifact() }
                }
            }
            filter { includeModule("org.eclipse", "org.eclipse.tm4e.core") }
        }
    }
}

rootProject.name = "sarga-ide"
include(":sarga-ide-plugin", ":sarga-catalogue-generator:generation")

// Keep the module IDs from the design while grouping source directories by layer.
val ideModules = mapOf(
    "shared.contracts" to "contract/shared-contracts",
    "integration.gradle" to "integration/gradle",
    "integration.sarga-sdk" to "integration/sarga-sdk",
    "project.model" to "service/project/model",
    "project.scaffolding" to "service/project/scaffolding",
    "authoring.analysis" to "service/authoring/analysis",
    "authoring.completion" to "service/authoring/completion",
    "authoring.documentation" to "service/authoring/documentation",
    "execution.build" to "service/execution/build",
    "execution.run" to "service/execution/run",
    "execution.debugger" to "service/execution/debugger",
    "execution.runtime-inspection" to "service/execution/runtime-inspection",
    "creative.artefacts" to "service/creative/artefacts",
    "creative.pipelines" to "service/creative/pipelines",
    "creative.assets" to "service/creative/assets",
    "creative.storyboards" to "service/creative/storyboards",
    "creative.media" to "service/creative/media",
    "verification.testing" to "service/verification/testing",
    "delivery.distribution" to "service/delivery/distribution",
    "client.project" to "client/project",
    "client.authoring" to "client/authoring",
    "client.execution" to "client/execution",
    "client.creative" to "client/creative",
    "client.verification" to "client/verification",
    "client.delivery" to "client/delivery",
    "adapter.language-server" to "adapter/language-server",
    "adapter.debug-protocol" to "adapter/debug-protocol",
    "adapter.vscode" to "adapter/vscode",
    "adapter.intellij" to "adapter/intellij",
)

ideModules.forEach { (moduleId, directory) ->
    val projectPath = ":sarga-ide-plugin:$moduleId"
    include(projectPath)
    project(projectPath).projectDir = file("sarga-ide-plugin/$directory")
}
