plugins {
    `kotlin-dsl`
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
