package aurora.dreamiverse.sarga.ide.client.delivery

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryReceipt
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SdkProviders
import aurora.dreamiverse.sarga.ide.service.delivery.distribution.DistributionService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.nio.file.Files
import java.nio.file.Path

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
class NativeDeliveryClientIntegrationTest {
    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_COURSE_DELIVERY_PROJECT", matches = ".+")
    fun reopensOneCourseExportFromItsRetainedReceiptInAFreshHost() =
        verifyExport("SARGA_COURSE_DELIVERY_PROJECT", "sarga-plan-archive", "plan.jar")

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_PACKAGE_ARTEFACT_PROJECT", matches = ".+")
    fun exportsAndReopensTheExactCookedCoursePackage() =
        verifyExport("SARGA_PACKAGE_ARTEFACT_PROJECT", "unreal-cooked-file", "Course-Mac.pak")

    private fun verifyExport(
        fixture: String,
        format: String,
        packageName: String,
    ) = withCourse(fixture, format) { target, export ->
        val submitted = publish(target, format, packageName)
        val native = checkNotNull(submitted.native)
        assertEquals(packageName, checkNotNull(submitted.plan.native).packages.single().artifactName)
        val output = Path.of(checkNotNull(native.destination)).resolve("packages").resolve(packageName)
        val source =
            submitted.plan.request.outputs
                .single()
        assertEquals(-1L, Files.mismatch(Path.of(source.uri), output))

        withSdk(target) { _, client ->
            assertEquals(submitted, success(client.status(submitted)))
            val differentKey = submitted.copy(native = native.copy(idempotencyKey = "another-review"))
            val rejected = client.status(differentKey) as Result.Failure
            assertEquals("delivery.receipt", rejected.diagnostics.single().code)
            Files.list(export).use { assertEquals(1L, it.count()) }

            Files.writeString(output, "The exported copy was modified after publication.")
            val changed = success(client.status(submitted))
            assertEquals("unknown", changed.status)
            assertEquals(native.id, changed.native?.id)
            assertEquals(native.idempotencyKey, changed.native?.idempotencyKey)
            assertEquals("The exported copy was modified after publication.", Files.readString(output))
        }
    }

    private fun publish(
        target: TargetRef,
        format: String,
        packageName: String,
    ): DeliveryReceipt =
        withSdk(target) { providers, client ->
            val packages = success(providers.artefacts.browse(ArtefactQuery(target, format, null, null)))
            val selected =
                packages.items
                    .first {
                        it.metadata["availability"] == "current" &&
                            Path.of(it.ref.uri).fileName.toString() == packageName
                    }.ref
            val output = success(providers.artefacts.open(selected)).ref
            assertEquals(selected, output)
            val channels = success(client.channels(target))
            val channel = channels.single { it.id == "course-local" }
            val steam = channels.single { it.id == "course-steam" }
            assertFalse("submit" in steam.capabilities.available)
            val plan = success(client.prepare(DeliveryRequest(target, channel.id, listOf(output), "export")))
            val retained = checkNotNull(plan.native).packages.single()
            assertEquals(output.receiptId, retained.receiptId)
            assertEquals(output.identity, retained.digest)
            assertEquals(channel.capabilities.revision, plan.channel.capabilities.revision)
            val grant =
                ActionGrant(target.workspace, "delivery.submit", true, plan.approvalFingerprint, "Review Course export")
            val submitted = success(terminal(client.submit(plan, grant)))
            assertEquals("published", submitted.status)
            assertEquals(plan, submitted.plan)
            submitted
        }

    private fun withCourse(
        fixture: String,
        format: String,
        run: (TargetRef, Path) -> Unit,
    ) {
        val root = Path.of(checkNotNull(System.getenv(fixture))).toRealPath()
        val declaration = root.resolve("sarga.run.json")
        val original = Files.readAllBytes(declaration)
        val export = Files.createTempDirectory(root, "course-client-export-")
        val workspace = WorkspaceRef("course-delivery", root.toUri(), 1)
        val target =
            TargetRef(workspace, ":", "course", System.getenv("SARGA_SDK_EXECUTABLE"), "reviewed", SourceDialect.KOTLIN)
        try {
            Files.writeString(
                declaration,
                """{"deliveryChannels":[
                   {"id":"course-local","provider":"local","destination":"${export.fileName}","formats":["$format"]},
                   {"id":"course-steam","provider":"steam","formats":["$format"]}
                   ]}""",
            )
            run(target, export)
        } finally {
            Files.write(declaration, original)
        }
    }

    private fun <T> withSdk(
        target: TargetRef,
        run: (SdkProviders, DeliveryClient) -> T,
    ): T =
        SargaSdkAdapter().use { sdk ->
            val providers = success(sdk.bind(target))
            run(providers, DeliveryClient(DistributionService(providers.delivery)))
        }

    private fun <T> terminal(operation: Operation<T>) =
        operation.events().use { checkNotNull(it.toList().last().terminal) }

    private fun <T> success(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { "${it.code}: ${it.message}" })
        }
}
