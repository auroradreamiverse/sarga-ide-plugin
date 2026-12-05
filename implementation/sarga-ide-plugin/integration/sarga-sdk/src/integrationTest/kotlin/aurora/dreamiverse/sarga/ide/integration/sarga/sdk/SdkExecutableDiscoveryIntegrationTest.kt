package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.core.JsonFactory
import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.File
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledOnOs(OS.LINUX, OS.MAC)
class SdkExecutableDiscoveryIntegrationTest {
    @TempDir
    lateinit var root: Path

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun usesTheHomeInstallationWhenPathHasNoExecutableSarga(regularFile: Boolean) {
        val installed = installedSdk()
        val home = Files.createDirectories(root.resolve("home/.local/bin"))
        Files.createSymbolicLink(home.resolve("sarga"), installed)
        val directory = Files.createDirectories(root.resolve("path/bin"))
        val candidate = directory.resolve("sarga")
        if (regularFile) {
            Files.copy(installed, candidate)
            assertTrue(candidate.toFile().setExecutable(false, false))
        } else {
            Files.createDirectory(candidate)
        }

        assertEquals("bound $installed", discover())
    }

    @Test
    fun usesTheHomeInstallationWhenPathIsUnset() {
        val installed = installedSdk()
        val home = Files.createDirectories(root.resolve("home/.local/bin"))
        Files.createSymbolicLink(home.resolve("sarga"), installed)

        assertEquals("bound $installed", discover(withPath = false))
    }

    @Test
    fun usesAnExecutableOnPathBeforeTheHomeInstallation() {
        val installed = installedSdk()
        val home = Files.createDirectories(root.resolve("home/.local/bin"))
        Files.createSymbolicLink(home.resolve("sarga"), Path.of(System.getProperty("java.home"), "bin", "java"))
        val path = Files.createDirectories(root.resolve("path/bin"))
        Files.createSymbolicLink(path.resolve("sarga"), installed)

        assertEquals("bound $installed", discover())
    }

    @Test
    fun usesTheSdkHomeBeforeAnExecutableOnPath() {
        val installed = installedSdk()
        val installation = Files.createDirectory(root.resolve("installation"))
        Files.createDirectories(installation.resolve("bin/sarga"))
        val macos = Files.createDirectory(installation.resolve("MacOS"))
        Files.createSymbolicLink(macos.resolve("Sarga"), installed)
        val path = Files.createDirectories(root.resolve("path/bin"))
        Files.createSymbolicLink(path.resolve("sarga"), Path.of(System.getProperty("java.home"), "bin", "java"))

        assertEquals("bound $installed", discover(sdkHome = installation))
    }

    @Test
    fun usesAnExecutableFileInTheExplicitlySelectedSdkDirectory() {
        val installed = installedSdk()
        val installation = Files.createDirectory(root.resolve("Sarga.app"))
        Files.createDirectories(installation.resolve("bin/sarga"))
        val macos = Files.createDirectories(installation.resolve("Contents/MacOS"))
        Files.createSymbolicLink(macos.resolve("Sarga"), installed)

        assertEquals("bound $installed", discover(selection = installation.toString()))
    }

    @Test
    fun reportsHowToInstallTheSdkWhenNoCandidateExists() {
        assertEquals("sdk.connection Install the Sarga SDK or select its executable.", discover())
    }

    private fun installedSdk(): Path = Path.of(checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE"))).toRealPath()

    private fun discover(
        selection: String = "sarga",
        sdkHome: Path? = null,
        withPath: Boolean = true,
    ): String {
        val home = Files.createDirectories(root.resolve("home"))
        val workspace = Files.createDirectory(root.resolve("workspace"))
        val output = root.resolve("discovery.log")
        val errors = root.resolve("discovery.err")
        val java = Path.of(System.getProperty("java.home"), "bin", "java")
        val classpath =
            listOf(
                SdkDiscoveryChild::class.java,
                SdkBindings::class.java,
                TargetRef::class.java,
                Unit::class.java,
                ObjectMapper::class.java,
                JsonFactory::class.java,
                JsonProperty::class.java,
            ).map {
                Path.of(
                    it.protectionDomain.codeSource.location
                        .toURI(),
                )
            }.distinct()
                .joinToString(File.pathSeparator)
        // Record execution in the child when Gradle starts the integration tests with JaCoCo.
        val coverage =
            ManagementFactory.getRuntimeMXBean().inputArguments.filter {
                it.startsWith("-javaagent:") && "jacocoagent.jar" in it
            }
        val command =
            listOf(java.toString(), "-Duser.home=$home") + coverage +
                listOf("-cp", classpath, SdkDiscoveryChild::class.java.name, workspace.toString(), selection)
        val builder = ProcessBuilder(command).redirectOutput(output.toFile()).redirectError(errors.toFile())
        builder.environment().apply {
            remove("SARGA_HOME")
            sdkHome?.let { put("SARGA_HOME", it.toString()) }
            put("HOME", home.toString())
            val systemPaths =
                listOf(
                    Path.of("/usr/bin"),
                    Path.of("/bin"),
                ).filter { Files.notExists(it.resolve("sarga")) }
            if (withPath) {
                put("PATH", (listOf(root.resolve("path/bin")) + systemPaths).joinToString(File.pathSeparator))
            } else {
                remove("PATH")
            }
        }
        val child = builder.start()
        try {
            assertTrue(child.waitFor(DISCOVERY_TIMEOUT_SECONDS, TimeUnit.SECONDS), "SDK discovery did not finish")
            val transcript = Files.readString(output).trim()
            assertEquals(0, child.exitValue()) { listOf(transcript, Files.readString(errors)).joinToString("\n") }
            return transcript
        } finally {
            if (child.isAlive) child.destroyForcibly()
        }
    }

    private companion object {
        const val DISCOVERY_TIMEOUT_SECONDS = 30L
    }
}

object SdkDiscoveryChild {
    @JvmStatic
    fun main(arguments: Array<String>) {
        val (directory, selection) = arguments
        val workspace = WorkspaceRef("discovery", Path.of(directory).toUri(), 1)
        val target = TargetRef(workspace, ":", "main", selection, "discovery-graph", SourceDialect.KOTLIN)
        SdkBindings().use { bindings ->
            when (val result = bindings.open(target)) {
                is Result.Success -> {
                    check(bindings.pinnedSdk == mapOf((workspace to target.sdk) to result.value.revision))
                    println("bound ${result.value.handle}")
                }

                is Result.Failure -> {
                    check(bindings.pinnedSdk.isEmpty())
                    val diagnostic = result.diagnostics.single()
                    println("${diagnostic.code} ${diagnostic.message}")
                }
            }
        }
    }
}
