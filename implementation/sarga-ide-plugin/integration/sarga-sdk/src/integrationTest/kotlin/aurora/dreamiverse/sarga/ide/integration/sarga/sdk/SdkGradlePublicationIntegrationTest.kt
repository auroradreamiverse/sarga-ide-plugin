package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Reuses LotusRing's real Gradle output declaration and public producer enrollment. */
@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_PUBLISHED_ARTEFACT_PROJECT", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_IDE_RECEIPT_CONFIGURATION", matches = "producer\\.json")
@EnabledIfEnvironmentVariable(named = "SARGA_IDE_RECEIPT_REGISTRY", matches = "registry\\.json")
class SdkGradlePublicationIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun reusesTheRegisteredSdkHostAndClosesItWithTheAdapter() {
        val project = project()
        val host =
            SargaSdkAdapter().use { sdk ->
                courseValue(sdk.prepareGradlePublication(project.target.copy(target = "component-band")))
                assertTrue(producerHosts(project.session).isEmpty())

                courseValue(sdk.prepareGradlePublication(project.target))
                val registered = producerHosts(project.session).single()
                assertTrue(registered.isAlive)
                courseValue(sdk.prepareGradlePublication(project.target))
                assertEquals(registered.pid(), producerHosts(project.session).single().pid())
                registered
            }
        assertFalse(host.onExit().get(SDK_SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS).isAlive)
    }

    @ParameterizedTest
    @ValueSource(strings = ["locator", "format", "formatVersion", "targetId"])
    fun rejectsAnOutputThatIsAbsentFromTheRegisteredProducer(field: String) {
        val project =
            project { registry ->
                val output =
                    registry
                        .required("producers")
                        .required(0)
                        .required("outputs")
                        .required(0) as ObjectNode
                when (field) {
                    "locator" -> output.put(field, "build/sarga/targets/main/library/library.jar")
                    "format" -> output.put(field, "sarga-plan-archive")
                    "formatVersion" -> output.put(field, 2)
                    "targetId" -> output.put(field, ":component-band")
                }
            }
        SargaSdkAdapter().use { sdk ->
            val result = sdk.prepareGradlePublication(project.target)
            assertTrue(result is Result.Failure, result.toString())
            val diagnostic = (result as Result.Failure).diagnostics.single()
            assertEquals("artefact.producer", diagnostic.code)
            assertEquals("The configured Gradle output is absent from the SDK registry.", diagnostic.message)
            assertTrue(producerHosts(project.session).isEmpty())
        }
    }

    private fun project(adjustRegistry: (ObjectNode) -> Unit = {}): PublicationProject {
        val saved = Path.of(checkNotNull(System.getenv("SARGA_PUBLISHED_ARTEFACT_PROJECT"))).toRealPath()
        val project = root.toRealPath()
        val declarations = Files.copy(saved.resolve("sarga.project.json"), project.resolve("sarga.project.json"))
        val workspace = WorkspaceRef("lotus-publication", project.toUri(), 1)
        val session = "vinyasa-publish-${UUID.randomUUID().toString().take(12)}"
        val json = ObjectMapper()
        val producer = json.readTree(saved.resolve("producer.json").toFile()) as ObjectNode
        val registry = json.readTree(saved.resolve("registry.json").toFile()) as ObjectNode
        producer.put("workspaceUri", workspace.root.toASCIIString()).put("session", session)
        registry.put("workspaceUri", workspace.root.toASCIIString())
        adjustRegistry(registry)
        json.writeValue(project.resolve("producer.json").toFile(), producer)
        json.writeValue(project.resolve("registry.json").toFile(), registry)
        val target =
            TargetRef(
                workspace,
                ":",
                "main",
                checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE")),
                sdkFixtureDigest(declarations),
                SourceDialect.KOTLIN,
            )
        return PublicationProject(target, session)
    }

    private fun producerHosts(session: String): List<ProcessHandle> =
        ProcessHandle.current().descendants().use { processes ->
            processes
                .filter { process ->
                    process.info().arguments().orElse(emptyArray()).toList().zipWithNext().any { (option, value) ->
                        option == "--session" && value == session
                    }
                }.toList()
        }

    private data class PublicationProject(
        val target: TargetRef,
        val session: String,
    )

    private companion object {
        const val SDK_SHUTDOWN_TIMEOUT_SECONDS = 10L
    }
}
