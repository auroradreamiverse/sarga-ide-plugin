plugins {
    id("org.jetbrains.kotlin.jvm")
    jacoco
}

val versions = extensions.getByType<VersionCatalogsExtension>().named("libs")
val jvmVersion = versions.findVersion("jvm").get().requiredVersion.toInt()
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
val integrationCoverage = tasks.register<JacocoReport>("jacocoIntegrationTestReport") {
    executionData(integrationTest.get())
    sourceSets(sourceSets.main.get())
    reports.xml.required.set(true)
}

integrationTest.configure {
    finalizedBy(integrationCoverage)
}
