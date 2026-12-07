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
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Starts the installed SDK against a workspace enrolled for a Gradle output. */
@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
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

    @ParameterizedTest
    @CsvSource(
        "foreign workspace,The configured receipt producer registry belongs to another workspace.",
        "unknown producer,The configured Gradle producer is absent from the SDK registry.",
        "retired producer,The configured Gradle producer is absent from the SDK registry.",
        "invalid schema,Unsupported SDK receipt producer configuration schema.",
    )
    fun rejectsRegistryChangesBeforeStartingTheSdk(
        scenario: String,
        message: String,
    ) {
        val project =
            project { registry ->
                val producer = registry.required("producers").required(0) as ObjectNode
                when (scenario) {
                    "foreign workspace" -> registry.put("workspaceUri", root.parent.toUri().toASCIIString())
                    "unknown producer" -> producer.put("producerId", "unregistered-collection")
                    "retired producer" -> producer.put("producerRevision", "previous-lotusring-revision")
                    else -> registry.put("schemaVersion", "1")
                }
            }
        assertRejectedPublication(project, message)
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "invalid/name", "trailing.", "012345678901234567890123456789012345678901234567890"])
    fun requiresAnExactValidSdkSessionName(session: String) {
        val project = project()
        val file = root.resolve("producer.json")
        val json = ObjectMapper()
        val producer = json.readTree(file.toFile()) as ObjectNode
        producer.put("session", session)
        json.writeValue(file.toFile(), producer)
        val message =
            if (session.isEmpty()) {
                "Sarga did not return session."
            } else {
                "The configured receipt producer session name is invalid."
            }
        assertRejectedPublication(project, message)
    }

    @ParameterizedTest
    @CsvSource(
        "missing,Select a regular SDK receipt producer configuration.",
        "directory,Select a regular SDK receipt producer configuration.",
        "alias,Select a regular SDK receipt producer configuration.",
        "oversized,The SDK receipt producer configuration exceeds its size limit.",
    )
    fun rejectsConfigurationFilesThatCannotBeReadAsTheEnrolledManifest(
        scenario: String,
        message: String,
    ) {
        val project = project()
        val file = root.resolve("producer.json")
        when (scenario) {
            "missing" -> {
                Files.delete(file)
            }

            "directory" -> {
                Files.delete(file)
                Files.createDirectory(file)
            }

            "alias" -> {
                val renamed = Files.move(file, root.resolve("other-producer.json"))
                Files.createSymbolicLink(file, renamed.fileName)
            }

            else -> {
                Files.writeString(file, " ".repeat(OVERSIZED_CONFIGURATION_BYTES))
            }
        }
        assertRejectedPublication(project, message)
    }

    @Test
    fun ignoresAProducerEnrolledForAnotherProjectWithoutStartingASession() {
        val project = project()
        val file = root.resolve("producer.json")
        val json = ObjectMapper()
        val producer = json.readTree(file.toFile()) as ObjectNode
        producer.put("workspaceUri", root.parent.toUri().toASCIIString())
        json.writeValue(file.toFile(), producer)
        SargaSdkAdapter().use { sdk ->
            courseValue(sdk.prepareGradlePublication(project.target))
            assertTrue(producerHosts(project.session).isEmpty())
        }
    }

    private fun assertRejectedPublication(
        project: PublicationProject,
        message: String,
    ) {
        SargaSdkAdapter().use { sdk ->
            val failure = sdk.prepareGradlePublication(project.target) as Result.Failure
            val diagnosis = failure.diagnostics.single()
            assertEquals("artefact.producer", diagnosis.code)
            assertEquals(message, diagnosis.message)
            assertTrue(producerHosts(project.session).isEmpty())
        }
    }

    private fun project(adjustRegistry: (ObjectNode) -> Unit = {}): PublicationProject {
        val project = root.toRealPath()
        val workspace = WorkspaceRef("lotus-publication", project.toUri(), 1)
        val session = "vinyasa-publish-${UUID.randomUUID().toString().take(12)}"
        val json = ObjectMapper()
        val saved = System.getenv("SARGA_PUBLISHED_ARTEFACT_PROJECT")?.let { Path.of(it).toRealPath() }
        val declarations = project.resolve("sarga.project.json")
        val (producer, registry) =
            if (saved != null) {
                Files.copy(saved.resolve(declarations.fileName), declarations)
                val retainedConfiguration = json.readTree(saved.resolve("producer.json").toFile()) as ObjectNode
                val retainedRegistry = json.readTree(saved.resolve("registry.json").toFile()) as ObjectNode
                retainedConfiguration to retainedRegistry
            } else {
                prepareStarterEnrollment(project, declarations, json)
            }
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

    private fun prepareStarterEnrollment(
        project: Path,
        declarations: Path,
        json: ObjectMapper,
    ): Pair<ObjectNode, ObjectNode> {
        val fixture = InstalledSdkProject(Files.createDirectory(project.resolve("starter")))
        fixture.initializePublishedStarter()
        Files.copy(fixture.root.resolve("sarga.build.json"), project.resolve("sarga.build.json"))
        Files.copy(fixture.root.resolve(declarations.fileName), declarations)
        val key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val privateKey = Files.write(project.resolve("receipt-publisher.key"), key.private.encoded)
        val publicKey = Base64.getUrlEncoder().withoutPadding().encodeToString(key.public.encoded)
        val output =
            mapOf(
                "artifactId" to "compiled-classes",
                "moduleId" to ":",
                "targetId" to ":main",
                "toolchainId" to "jdk",
                "format" to "jvm-class-archive",
                "formatVersion" to 1,
                "locator" to "build/sarga/targets/main/compiled/code.jar",
                "directory" to false,
            )
        val producer =
            mapOf(
                "producerId" to "gradle",
                "producerRevision" to "gallery-sdk-test",
                "outputs" to listOf(output),
            )
        val configuration =
            json.valueToTree<ObjectNode>(
                producer + mapOf("schemaVersion" to 1, "privateKeyFile" to privateKey.toString()),
            )
        val registry =
            json.valueToTree<ObjectNode>(
                mapOf("schemaVersion" to 1, "producers" to listOf(producer + ("publicKey" to publicKey))),
            )
        return configuration to registry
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
        const val OVERSIZED_CONFIGURATION_BYTES = 262_145
    }
}
