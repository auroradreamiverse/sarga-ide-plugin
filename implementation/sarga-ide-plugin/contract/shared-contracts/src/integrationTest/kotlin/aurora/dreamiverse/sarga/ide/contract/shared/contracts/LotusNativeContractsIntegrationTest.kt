package aurora.dreamiverse.sarga.ide.contract.shared.contracts

import aurora.dreamiverse.sarga.ide.adapter.languageserver.SargaClientComposition
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_LOTUSRING_PROJECT", matches = ".+")
class LotusNativeContractsIntegrationTest {
    @TempDir
    lateinit var sandbox: Path

    @Test
    @Timeout(NATIVE_OPERATION_TIMEOUT_SECONDS)
    fun reopensTheExactLotusBandBuildAndFindsItsReviewedDesktopDestination() {
        val project = copyBandProject()
        val target = target(project)
        val built = compileArchive(target)
        SargaClientComposition().use { reopened ->
            val clients = value(reopened.bindClients(target))
            val saved =
                value(clients.creative.artefacts(ArtefactQuery(target, built.format, null, null)))
                    .items
                    .single { it.ref.receiptId == built.receiptId }
            val ref = value(clients.creative.open(saved.ref)).ref
            val launch = checkNotNull(ref.launch)
            val role = launch.roles.single()
            assertEquals(built.identity, ref.identity)
            assertEquals(built.launch, launch)
            val query = RunDestinationQuery(target, ref, entry = launch.entries.single(), role = role)
            val destinations = value(clients.execution.runCatalogue.destinationOptions(query))
            assertTrue(destinations.any { it.id == "local-desktop" && it.platform == launch.platform })
            assertEquals(
                destinations,
                value(
                    clients.execution.runCatalogue.destinationOptions(
                        query.copy(
                            build = ref.copy(launch = olderLaunchReceipt(launch)),
                        ),
                    ),
                ),
            )
            val asset = value(clients.creative.asset(ref))
            val provenance = checkNotNull(asset.provenance)
            assertTrue(provenance.dependencyCatalogueAvailable)
            assertEquals(saved.dependencyReceiptIds, provenance.dependencies.map { it.receiptId })
        }
    }

    @Test
    @Timeout(NATIVE_OPERATION_TIMEOUT_SECONDS)
    fun reopensTheProviderReceiptForTheExactExportedLotusArchive() {
        val project = copyBandProject()
        val manifest = project.resolve("sarga.run.json")
        val existing = Files.readString(manifest)
        val distribution =
            """
            "deliveryChannels":[{"id":"lotus-local","provider":"local",
            "destination":"exports","formats":["sarga-plan-archive"]}],
            """.trimIndent()
        Files.writeString(manifest, existing.replaceFirst("{", "{$distribution"))
        val directory = Files.createDirectory(project.resolve("exports"))
        val target = target(project)
        val archive = compileArchive(target)
        val submitted =
            SargaClientComposition().use { composition ->
                val client = value(composition.bindClients(target)).delivery
                val channel = value(client.channels(target)).single { it.id == "lotus-local" }
                val request = DeliveryRequest(target, channel.id, listOf(archive), channel.actions.single())
                val plan = value(client.prepare(request))
                val packagePlan = checkNotNull(plan.native)
                val entry = packagePlan.packages.single()
                assertEquals(archive.receiptId, entry.receiptId)
                assertEquals(archive.identity, entry.digest)
                assertEquals(request.actionId, packagePlan.actionId)
                val grant =
                    ActionGrant(
                        target.workspace,
                        "delivery.submit",
                        true,
                        plan.approvalFingerprint,
                        "export Lotus plan",
                    )
                val finished = client.submit(plan, grant).events().use { it.toList().last() }
                assertEquals(OperationPhase.COMPLETED, finished.phase)
                value(checkNotNull(finished.terminal))
            }
        SargaClientComposition().use { reopened ->
            val client = value(reopened.bindClients(target)).delivery
            val receipt = value(client.status(submitted))
            assertEquals("published", receipt.status)
            assertEquals(submitted.native, receipt.native)
            val folder = Path.of(checkNotNull(receipt.native?.destination))
            assertEquals(directory, folder.parent)
            val exportedName = checkNotNull(receipt.plan.native).packages.single().artifactName
            val published = folder.resolve("packages").resolve(exportedName)
            assertEquals(-1L, Files.mismatch(Path.of(archive.uri), published))
            assertEquals(1L, Files.list(directory).use { it.count() })
        }
    }

    @Test
    @Timeout(NATIVE_OPERATION_TIMEOUT_SECONDS)
    fun preservesTheResolvedLotusStudioGraphAndItsNativeExport() {
        val target = target(copyBandProject())
        SargaClientComposition().use { composition ->
            val client = value(composition.bindClients(target)).creative
            val selector = ":lotus-m1-studio-assets"
            val discovery =
                ActionGrant(
                    target.workspace,
                    "pipeline.discover",
                    true,
                    target.graphFingerprint,
                    "read studio graph",
                )
            val query = PipelineQuery(target, selector, null, discovery)
            val registration = value(client.discoverPipelines(query)).items.single()
            val source = checkNotNull(registration.ref)
            val approval = discovery.copy(action = "pipeline.inspect")
            val request = PipelineRequest(target, source, null, emptyList(), null, approval, registration)
            val graph = value(client.pipeline(request))
            assertTrue(graph.resolved)
            assertEquals(source, graph.pipeline)
            assertTrue(checkNotNull(graph.inputRevision).isNotBlank())
            val stage = graph.nodes.single { it.id == "cup-petal-json/build" }
            val details = checkNotNull(stage.sdkStage)
            assertEquals("workspace.workspace-plan.build", details.operation)
            assertEquals(1, details.operationVersion)
            assertEquals("sarga.blender.native", details.executor)
            assertEquals(details.outputs.associate { it.id to it.type }, stage.outputTypes)
            val exported =
                checkNotNull(graph.exports.singleOrNull { it.id == "cup-petal-json" }) {
                    "The SDK graph did not retain the cup petal export: ${graph.exports}"
                }
            assertEquals("studio/cup-petal-json.blend", exported.destination)
            assertTrue(exported.producer.identity.isNotBlank())
        }
    }

    private fun olderLaunchReceipt(launch: LaunchArtefact): LaunchArtefact =
        LaunchArtefact(
            launch.entries,
            launch.roles,
            launch.variant,
            launch.profile,
            launch.buildFingerprint,
            launch.platform,
            launch.architecture,
        )

    private fun compileArchive(target: TargetRef): ArtefactRef =
        SargaClientComposition().use { composition ->
            val client = value(composition.bindClients(target)).execution
            val action = value(client.buildCatalogue.actions(target)).single { it.id == "plan-archive" }
            val request = buildRequest(target, action)
            assertBuildApproval(request, action)
            val finished = client.build(request).events().use { it.toList().last() }
            assertEquals(OperationPhase.COMPLETED, finished.phase, finished.diagnostics.joinToString { it.message })
            val output = value(checkNotNull(finished.terminal))
            val ref = checkNotNull(output.primary)
            val launch = checkNotNull(ref.launch)
            assertEquals(action.inputRevision, launch.buildFingerprint)
            assertEquals(action.platform, launch.platform)
            assertEquals(action.architecture, launch.architecture)
            assertEquals(listOf(":band"), launch.entries)
            assertEquals(listOf("desktop"), launch.destinationKinds)
            ref
        }

    private fun assertBuildApproval(
        request: BuildRequest,
        action: BuildAction,
    ) {
        assertTrue(action.matches(request))
        assertEquals(action.selectionFingerprint, request.approvalFingerprint)
        assertEquals(request.target.graphFingerprint, request.copy(declaredAction = null).approvalFingerprint)
        val alternatives =
            listOf(
                request.copy(action = "compile"),
                request.copy(variant = "shipping"),
                request.copy(role = "server"),
                request.copy(platform = "windows"),
                request.copy(architecture = "x86_64"),
                request.copy(profile = "packaged"),
            )
        alternatives.forEach { assertFalse(action.matches(it), "Admitted a changed build selection: $it") }
    }

    private fun buildRequest(
        target: TargetRef,
        action: BuildAction,
    ) = BuildRequest(
        target,
        action.variant,
        action.roles.single(),
        action.platform,
        action.architecture,
        action.profile,
        action.id,
        ActionGrant(target.workspace, action.id, true, action.selectionFingerprint, "reviewed plan archive"),
        action,
    )

    private fun target(project: Path): TargetRef {
        val declarations = Files.readAllBytes(project.resolve("sarga.project.json"))
        val digest = MessageDigest.getInstance("SHA-256").digest(declarations)
        return TargetRef(
            WorkspaceRef("lotus-launch-review", project.toUri(), 1),
            ":",
            "component-band",
            checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE")),
            HexFormat.of().formatHex(digest),
            SourceDialect.KOTLIN,
        )
    }

    private fun copyBandProject(): Path {
        val lotus = Path.of(checkNotNull(System.getenv("SARGA_LOTUSRING_PROJECT"))).resolve("lotus-ring")
        val project = Files.createDirectory(sandbox.resolve("lotus-band")).toRealPath()
        val inputs =
            listOf(
                "sarga.build.json",
                "sarga.run.json",
                "sarga.project.json",
                "blender-package.local.properties",
            )
        inputs.forEach { input -> Files.copy(lotus.resolve(input), project.resolve(input)) }
        Files.walk(lotus.resolve("src")).use { paths ->
            paths.forEach { file -> Files.copy(file, project.resolve(lotus.relativize(file))) }
        }
        return project
    }

    private fun <T> value(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { "${it.code}: ${it.message}" })
        }
}

private const val NATIVE_OPERATION_TIMEOUT_SECONDS = 180L
