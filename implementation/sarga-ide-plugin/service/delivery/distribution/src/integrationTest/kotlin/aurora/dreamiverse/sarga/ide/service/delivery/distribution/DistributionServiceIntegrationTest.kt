package aurora.dreamiverse.sarga.ide.service.delivery.distribution

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
class DistributionServiceIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `reviews a real SDK output and refuses submission from a local review plan`() {
        val target = TargetRef(WorkspaceRef("review", root.toUri(), 1), ":", "main",
            System.getenv("SARGA_SDK_EXECUTABLE"), "graph", SourceDialect.KOTLIN)
        SargaSdkAdapter().use { sdk ->
            writeModel(sdk, target)
            val providers = success(sdk.bind(target))
            val compileGrant = ActionGrant(target.workspace, "compile", true, target.graphFingerprint, "approved")
            val build = providers.build.build(BuildRequest(target, "main", "model", "jvm", "any", null, "compile", compileGrant))
            val artefact = build.events().use { checkNotNull(success(checkNotNull(it.toList().last().terminal)).primary) }

            val service = DistributionService(providers.delivery)
            val channel = success(service.channels(target)).single()
            assertTrue("review" in channel.capabilities.available)
            assertFalse("submit" in channel.capabilities.available)
            val request = DeliveryRequest(target, channel.id, listOf(artefact))
            val plan = success(service.prepare(request))
            assertEquals(artefact, plan.request.outputs.single())
            assertEquals(plan.approvalFingerprint, success(service.prepare(request)).approvalFingerprint)
            assertEquals("sdk.unsupported", (service.prepare(request.copy(channelId = "steam")) as Result.Failure).diagnostics.single().code)

            val approve = ActionGrant(target.workspace, "delivery.submit", true, plan.approvalFingerprint, "approved")
            val denied = service.submit(plan, approve).events().use { it.toList().single().terminal } as Result.Failure
            assertEquals("delivery.read-only", denied.diagnostics.single().code)
            Files.writeString(Path.of(artefact.uri), "stale output")
            assertEquals("delivery.package-changed", (service.prepare(request) as Result.Failure).diagnostics.single().code)
        }
    }

    private fun writeModel(sdk: SargaSdkAdapter, target: TargetRef) {
        val request = ScaffoldRequest(
            target.workspace, root.toUri(), "gallery", "project", target.sdk, target.dialect,
            "default", emptyList(), emptySet(), emptyList(), true,
        )
        val model = success(sdk.prepareScaffold(request)).single { it.relativePath == "src/main/sarga/example/Main.sarga" }
        val authored = root.resolve(model.relativePath)
        Files.createDirectories(authored.parent)
        Files.write(authored, model.content.toByteArray())
        Files.writeString(root.resolve("sarga.project.json"), """
            {
              "schemaVersion": 1,
              "projects": [{"projectPath": ":", "directory": ""}],
              "targets": [{"id": ":main", "kind": "MODEL", "providerClass": "example.MainModel"}]
            }
        """.trimIndent())
    }

    private fun <T> success(result: Result<T>): T = when (result) {
        is Result.Success -> result.value
        is Result.Failure -> error(result.diagnostics.joinToString { it.message })
    }
}
