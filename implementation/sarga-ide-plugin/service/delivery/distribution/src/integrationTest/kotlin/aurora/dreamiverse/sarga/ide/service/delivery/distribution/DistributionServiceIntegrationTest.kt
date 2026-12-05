package aurora.dreamiverse.sarga.ide.service.delivery.distribution

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryReceipt
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SdkProviders
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
class DistributionServiceIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `reviews a real SDK output and refuses submission from a local review plan`() {
        val target =
            TargetRef(
                WorkspaceRef("review", root.toUri(), 1),
                ":",
                "main",
                System.getenv("SARGA_SDK_EXECUTABLE"),
                "graph",
                SourceDialect.KOTLIN,
            )
        SargaSdkAdapter().use { sdk ->
            writeModel()
            val providers = success(sdk.bind(target))
            val artefact = compile(target, providers)

            val service = DistributionService(providers.delivery)
            val channel = success(service.channels(target)).single { it.id == "local-package-review" }
            assertTrue("review" in channel.capabilities.available)
            assertFalse("submit" in channel.capabilities.available)
            val request = DeliveryRequest(target, channel.id, listOf(artefact))
            val plan = success(service.prepare(request))
            assertEquals(artefact, plan.request.outputs.single())
            assertEquals(plan.approvalFingerprint, success(service.prepare(request)).approvalFingerprint)
            assertEquals("delivery.channel", failure(service.prepare(request.copy(channelId = "steam"))))

            val approve = ActionGrant(target.workspace, "delivery.submit", true, plan.approvalFingerprint, "approved")
            val denied = service.submit(plan, approve).events().use { it.toList().single().terminal } as Result.Failure
            assertEquals("delivery.read-only", denied.diagnostics.single().code)
            Files.writeString(Path.of(artefact.uri), "stale output")
            assertEquals(
                "delivery.package-changed",
                (service.prepare(request) as Result.Failure).diagnostics.single().code,
            )
        }
    }

    @Test
    fun exportsAnExactSdkArchiveAndReconcilesTheSameReviewInANewHost() {
        val target =
            TargetRef(
                WorkspaceRef("export", root.toRealPath().toUri(), 1),
                ":",
                "main",
                System.getenv("SARGA_SDK_EXECUTABLE"),
                "export-graph",
                SourceDialect.KOTLIN,
            )
        val exportRoot = Files.createDirectory(root.resolve("packages"))
        Files.writeString(
            root.resolve("sarga.run.json"),
            """{"deliveryChannels":[
                {"id":"local-export","provider":"local","destination":"packages","formats":["jvm-class-archive"]},
                {"id":"steam","provider":"steam","formats":["jvm-class-archive"]}]}""",
        )
        val exported =
            SargaSdkAdapter().use { sdk ->
                writeModel()
                val providers = success(sdk.bind(target))
                val service = DistributionService(providers.delivery)
                val archive = compile(target, providers)
                val channels = success(service.channels(target))
                val unavailable = channels.single { it.id == "steam" }
                assertEquals("DELIVERY_PROVIDER_UNAVAILABLE", unavailable.prerequisites.single().code)
                assertFalse("submit" in unavailable.capabilities.available)
                val request = DeliveryRequest(target, "local-export", listOf(archive), "export")
                val denied = service.prepare(request.copy(channelId = "steam"))
                assertEquals("DELIVERY_PROVIDER_UNAVAILABLE", failure(denied))
                val plan = success(service.prepare(request))
                val selected = checkNotNull(plan.native).packages.single()
                assertEquals(archive.receiptId, selected.receiptId)
                assertEquals(archive.identity, selected.digest)
                val granted = approval(plan)
                val tampered = plan.copy(channel = plan.channel.copy(destination = root.toUri()))
                assertEquals("delivery.unapproved", failure(terminal(service.submit(tampered, granted))))
                assertTrue(Files.list(exportRoot).use { it.findAny().isEmpty })
                success(terminal(service.submit(plan, granted)))
            }
        assertExport(exported, exportRoot)
        SargaSdkAdapter().use { sdk ->
            val service = DistributionService(success(sdk.bind(target)).delivery)
            assertStatus(service, exported, "published")
            val samePlan = success(service.prepare(exported.plan.request))
            assertEquals(exported.plan, samePlan)
            val repeated = success(terminal(service.submit(samePlan, approval(samePlan))))
            assertEquals(exported, repeated)
            assertEquals(1L, Files.list(exportRoot).use { it.count() })
            val pin = checkNotNull(repeated.native)
            val packageName = checkNotNull(samePlan.native).packages.single().artifactName
            val copied = Path.of(checkNotNull(pin.destination)).resolve("packages").resolve(packageName)
            Files.writeString(copied, "Changed after publication.")
            val unresolved = success(terminal(service.submit(samePlan, approval(samePlan))))
            assertEquals("unknown", unresolved.status)
            assertEquals(pin.id, unresolved.native?.id)
            assertStatus(service, repeated, "unknown")
            assertEquals("Changed after publication.", Files.readString(copied))
        }
    }

    private fun assertStatus(
        service: DistributionService,
        receipt: DeliveryReceipt,
        status: String,
    ) {
        val current = success(service.status(receipt))
        assertEquals(receipt.native?.id, current.native?.id)
        assertEquals(status, current.status)
    }

    private fun assertExport(
        receipt: DeliveryReceipt,
        exportRoot: Path,
    ) {
        assertEquals("published", receipt.status)
        val native = checkNotNull(receipt.native)
        assertNotNull(native.providerReceiptId)
        val directory = Path.of(checkNotNull(native.destination))
        assertEquals(exportRoot.toRealPath(), directory.parent)
        assertEquals(native.id, directory.fileName.toString())
        val selected = checkNotNull(receipt.plan.native).packages.single()
        val exported = directory.resolve("packages").resolve(selected.artifactName)
        val digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(exported))
        assertEquals(selected.digest, HexFormat.of().formatHex(digest))
    }

    private fun approval(plan: DeliveryPlan): ActionGrant =
        ActionGrant(
            plan.request.target.workspace,
            "delivery.submit",
            true,
            plan.approvalFingerprint,
            "reviewed SDK export",
        )

    private fun compile(
        target: TargetRef,
        providers: SdkProviders,
    ): ArtefactRef {
        val action = success(providers.build.actions(target)).single { it.id == "compile" }
        val grant = ActionGrant(target.workspace, action.id, true, action.selectionFingerprint, "reviewed compilation")
        val request =
            BuildRequest(
                target,
                action.variant,
                action.roles.single(),
                action.platform,
                action.architecture,
                action.profile,
                action.id,
                grant,
                action,
            )
        val build = success(terminal(providers.build.build(request)))
        return (listOfNotNull(build.primary) + build.produced).distinct().single { it.format == "jvm-class-archive" }
    }

    private fun <T> terminal(operation: Operation<T>) =
        operation.events().use { checkNotNull(it.toList().last().terminal) }

    private fun failure(result: Result<*>) = (result as Result.Failure).diagnostics.single().code

    private fun writeModel() {
        val source = root.resolve("src/main/sarga/example/Main.sarga")
        Files.createDirectories(source.parent)
        Files.writeString(
            source,
            """
            package example

            import aurora.dreamiverse.sarga.libraries.foundation.model.CreativeContext
            import aurora.dreamiverse.sarga.libraries.foundation.model.CreativeModel
            import aurora.dreamiverse.sarga.libraries.foundation.model.CreativeModelProvider

            class MainModel : CreativeModelProvider {
                override fun buildModel(context: CreativeContext): CreativeModel =
                    context.model("gallery") {}
            }
            """.trimIndent(),
        )
        Files.writeString(
            root.resolve("sarga.project.json"),
            """{"projects":[{"directory":"","projectPath":":"}],"schemaVersion":1,"targets":[""" +
                """{"id":":main","kind":"MODEL","providerClass":"example.MainModel"}]}""",
        )
    }

    private fun <T> success(result: Result<T>): T = when (result) {
        is Result.Success -> result.value
        is Result.Failure -> error(result.diagnostics.joinToString { it.message })
    }
}
