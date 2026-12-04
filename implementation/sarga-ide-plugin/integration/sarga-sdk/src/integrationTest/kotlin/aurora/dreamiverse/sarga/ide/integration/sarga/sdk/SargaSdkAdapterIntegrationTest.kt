package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
class SargaSdkAdapterIntegrationTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `binds the installed SDK and exposes discovered commands`() {
        val gallery = Files.createDirectory(directory.resolve("gallery"))
        val target = target().let { it.copy(workspace = it.workspace.copy(root = gallery.toUri())) }
        val sessions = SdkBindings()
        SargaSdkAdapter(sessions).use { adapter ->
            val providers = value(adapter.bind(target))
            val capabilities = value(providers.project.capabilities(target))

            assertTrue(capabilities.revision.isNotBlank())
            assertTrue("modules list" in capabilities.available)
            assertTrue("compile" in capabilities.available)
            assertTrue("run pipeline list" in capabilities.available)
            assertTrue(capabilities.available.any { it.startsWith("sarga.") })

            val newer = target.copy(workspace = target.workspace.copy(revision = target.workspace.revision + 1))
            val refreshed = value(adapter.capabilities(newer))
            assertEquals(capabilities.revision, refreshed.revision)
            val moduleRoot = Files.createDirectory(gallery.resolve("render"))
            val module = target.copy(workspace = target.workspace.copy(root = moduleRoot.toUri()))
            assertEquals(capabilities.revision, value(adapter.capabilities(module)).revision)

            val sibling = Files.createDirectory(directory.resolve("other-gallery"))
            val other = target.copy(workspace = target.workspace.copy(root = sibling.toUri()))
            assertEquals(capabilities.revision, value(adapter.capabilities(other)).revision)
            val foreign = providers.project.capabilities(other) as Result.Failure
            assertEquals("sdk.workspace", foreign.diagnostics.single().code)
            val active =
                setOf(
                    target.workspace to target.sdk,
                    newer.workspace to newer.sdk,
                    module.workspace to module.sdk,
                    other.workspace to other.sdk,
                )
            assertEquals(active, sessions.pinnedSdk.keys)
            adapter.close(target.workspace)
            assertEquals(setOf(other.workspace to other.sdk), sessions.pinnedSdk.keys)
            adapter.close()
            assertTrue(sessions.pinnedSdk.isEmpty())
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_LEGACY_SDK_EXECUTABLE", matches = ".+")
    fun reportsTheMissingEditorProtocolOnTheLegacyInstalledSdk() {
        val target = target().copy(sdk = checkNotNull(System.getenv("SARGA_LEGACY_SDK_EXECUTABLE")))
        SargaSdkAdapter().use { adapter ->
            val providers = value(adapter.bind(target))
            val source = SourceSnapshot(target, directory.resolve("Review.sarga").toUri(), 1L, "val review = true")
            val missing = providers.language.analyse(source) as Result.Failure

            assertEquals("sdk.unsupported", missing.diagnostics.single().code)
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_HOME", matches = ".+")
    fun discoversTheSameInstalledSdkFromItsDirectoryAndDefaultName() {
        SargaSdkAdapter().use { adapter ->
            val installed = target().copy(sdk = System.getenv("SARGA_HOME"))
            val explicit = value(adapter.capabilities(installed))
            val selected = value(adapter.capabilities(installed.copy(sdk = "sarga")))
            assertEquals(explicit, selected)
            assertTrue("modules list" in selected.available)

            val java = value(adapter.capabilities(installed.copy(dialect = SourceDialect.JAVA)))
            val editorFeatures =
                setOf(
                    "source analysis",
                    "source navigation",
                    "source descriptions",
                    "editor edit previews",
                    "contextual completion",
                )
            val common = explicit.available.filterNot { it.startsWith("editor.") || it in editorFeatures }.toSet()
            assertEquals(common + setOf("editor.analyze", "source analysis"), java.available)
            assertTrue("source analysis" !in java.unavailable)
            assertTrue(java.unavailable.keys.containsAll(editorFeatures - "source analysis"))
        }
    }

    @Test
    fun rejectsInvalidSdkSelectionsWithoutPinningAnExecutable() {
        val sessions = SdkBindings()
        val target = target()
        val emptyInstall = Files.createDirectory(directory.resolve("empty-sdk"))
        val javaBin = Path.of(System.getProperty("java.home"), "bin")
        val java = listOf("java", "java.exe").map(javaBin::resolve).first(Files::isExecutable)
        val cases =
            mapOf(
                "sdk/preview" to "Select the installed Sarga executable or SDK directory.",
                emptyInstall.toString() to "No Sarga executable exists",
                directory.resolve("missing-sdk").toString() to "Sarga SDK is not executable",
                java.toString() to "did not identify itself as the Sarga SDK",
            )
        SargaSdkAdapter(sessions).use { adapter ->
            for ((selection, message) in cases) {
                val diagnostic =
                    (
                        adapter.capabilities(
                            target.copy(sdk = selection),
                        ) as Result.Failure
                    ).diagnostics.single()
                assertEquals("sdk.connection", diagnostic.code)
                assertTrue(diagnostic.message.contains(message), diagnostic.message)
            }
            assertTrue(sessions.pinnedSdk.isEmpty())
        }
    }

    @Test
    @EnabledOnOs(OS.MAC)
    fun explainsWhenTheSelectedExecutableExitsWithoutDiagnosticOutput() {
        val executable = Path.of("/usr/bin/false").toRealPath()
        val selected = target().copy(sdk = executable.toString())
        val sessions = SdkBindings()
        SargaSdkAdapter(sessions).use { adapter ->
            val failure = adapter.bind(selected) as Result.Failure
            val diagnostic = failure.diagnostics.single()
            assertEquals("sdk.connection", diagnostic.code)
            assertTrue(diagnostic.message.contains("exited with code 1"))
            assertTrue(diagnostic.message.contains(executable.toString()))
            assertTrue(sessions.pinnedSdk.isEmpty())
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_LEGACY_SDK_EXECUTABLE", matches = ".+")
    fun distinguishesMissingLanguageCommandsFromAnUnavailableSelectedSdk() {
        val project = target().copy(sdk = checkNotNull(System.getenv("SARGA_LEGACY_SDK_EXECUTABLE")))
        val source = SourceSnapshot(project, directory.resolve("Review.sarga").toUri(), 1L, "val review = true")
        val missing = project.copy(sdk = directory.resolve("missing-sdk").toString())
        SargaSdkAdapter().use { adapter ->
            for ((feature, result) in languageCalls(adapter, source)) {
                val diagnostic = (result as Result.Failure).diagnostics.single()
                assertEquals("sdk.unsupported", diagnostic.code)
                assertTrue(diagnostic.message.contains(feature), diagnostic.message)
            }
            for ((_, result) in languageCalls(adapter, source.copy(target = missing))) {
                assertEquals("sdk.connection", (result as Result.Failure).diagnostics.single().code)
            }
        }
    }

    private fun languageCalls(
        adapter: SargaSdkAdapter,
        source: SourceSnapshot,
    ): Map<String, Result<*>> {
        val definition = SourceQuery(source, "definition", 0, null, null, null)
        return mapOf(
            "live source analysis" to adapter.analyse(source),
            "contextual symbol lookup" to adapter.symbols(source, 0),
            "source navigation" to adapter.navigate(definition),
            "source refactoring" to adapter.edit(definition.copy(action = "rename", text = "preview")),
        )
    }

    private fun target(): TargetRef {
        val workspace = WorkspaceRef("review", directory.toUri(), 1L)
        return TargetRef(
            workspace,
            ":",
            "main",
            System.getenv("SARGA_SDK_EXECUTABLE"),
            "review-1",
            SourceDialect.KOTLIN,
        )
    }

    private fun <T> value(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }
}
