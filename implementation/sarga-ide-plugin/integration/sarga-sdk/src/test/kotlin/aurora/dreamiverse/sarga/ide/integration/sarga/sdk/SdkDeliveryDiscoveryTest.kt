package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

@EnabledOnOs(OS.LINUX, OS.MAC)
class SdkDeliveryDiscoveryTest {
    @TempDir
    lateinit var root: Path

    private lateinit var replay: SdkRequestReplay
    private lateinit var planning: SdkDeliveryPlanning
    private lateinit var channels: ObjectNode
    private lateinit var archive: ObjectNode
    private lateinit var review: ObjectNode
    private lateinit var request: DeliveryRequest

    @BeforeEach
    fun loadTheInstalledSdkCourseExport() {
        replay = SdkRequestReplay(root, "course")
        replay.announceSession("recorded-sdk-host")
        planning = SdkDeliveryPlanning(replay.channel)
        val project = replay.scope.root
        Files.writeString(project.resolve("sarga.project.json"), """{"targets":[{"id":":course"}]}""")
        val wire =
            checkNotNull(javaClass.getResourceAsStream("/sdk-runtime-replies/course-delivery-discovery.json"))
                .use { sdkIdeJson.readTree(it) }
        channels = wire.required("channels") as ObjectNode
        archive = wire.required("archive") as ObjectNode
        review = wire.required("review") as ObjectNode
        val destination = Files.createDirectory(project.resolve("export")).toUri().toASCIIString()
        channelRow(channels).put("destination", destination)
        (review.required("channel") as ObjectNode).put("destination", destination)
        val archivePath = project.resolve("plan.jar")
        checkNotNull(javaClass.getResourceAsStream("/sdk-runtime-replies/course-reviewed-plan.jar"))
            .use { Files.copy(it, archivePath) }
        val uri = archivePath.toUri().toASCIIString()
        archive.put("contentUri", uri)
        val record = archive.required("receipt") as ObjectNode
        record.put("uri", uri)
        val ref = SdkReceiptRecord(record, replay.scope, "current").summary(replay.target, emptyList()).ref
        request = DeliveryRequest(replay.target, "course-local", listOf(ref))
    }

    @AfterEach
    fun closeWorkspaceBinding() = replay.close()

    @Test
    fun reopensTheSelectedArchiveAndRequestsAnExactVariantReview() {
        replay.respond("receipts.open", archive)
        replay.respond("delivery.channels.list", channels)
        replay.respond("delivery.plan", review)
        val plan = (planning.prepare(request) as Result.Success).value
        assertEquals(
            request.outputs.single().identity,
            plan.native
                ?.packages
                ?.single()
                ?.digest,
        )
        assertEquals("jvm", replay.payload(1).required("variantId").textValue())
        val payload = replay.payload(2)
        assertEquals("export", payload.required("actionId").textValue())
        assertEquals(
            sdkIdeText(channelRow(channels), "channelRevision"),
            payload.required("channelRevision").textValue(),
        )
        assertEquals(request.outputs.single().receiptId, payload.required("packageReceiptIds").get(0).textValue())
        assertFalse(Files.list(Path.of(checkNotNull(plan.channel.destination))).use { it.findAny().isPresent })
    }

    @Test
    fun refusesAChannelForAnotherVariantBeforePlanning() {
        channelRow(channels).put("variantId", "android")
        replay.respond("receipts.open", archive)
        replay.respond("delivery.channels.list", channels)
        val error = (planning.prepare(request) as Result.Failure).diagnostics.single()
        assertEquals("Sarga returned a channel for a different build variant.", error.message)
        assertEquals(2L, replay.requestCount())
    }

    @Test
    fun keepsDiscoveryScopedAcrossAContinuation() {
        // The Course has one channel. Split its response to exercise opaque pagination without inventing a provider.
        val first = channels.deepCopy().put("nextCursor", "course-continuation")
        first.putArray("items")
        replay.respond("delivery.channels.list", first)
        replay.respond("delivery.channels.list", channels)
        val listed = (planning.channels(replay.target) as Result.Success).value
        assertEquals("course-local", listed.single().id)
        assertEquals(":course", replay.payload(1).required("targetId").textValue())
        assertEquals("course-continuation", replay.payload(1).required("cursor").textValue())
    }

    @ParameterizedTest
    @CsvSource(
        "cursor type,Sarga did not return nextCursor.",
        "repeated cursor,Sarga repeated a delivery catalogue cursor.",
        "revision,Sarga changed the delivery catalogue during discovery.",
        "duplicate,Sarga repeated a delivery channel.",
    )
    fun refusesInconsistentChannelDiscovery(
        scenario: String,
        message: String,
    ) {
        // The SDK cannot intentionally emit a corrupted continuation or a duplicated channel.
        val first = channels.deepCopy()
        if (scenario == "cursor type") {
            first.put("nextCursor", 1)
        } else {
            first.put("nextCursor", "course-continuation")
        }
        replay.respond("delivery.channels.list", first)
        when (scenario) {
            "cursor type" -> Unit
            "repeated cursor" -> replay.respond("delivery.channels.list", first)
            "revision" -> replay.respond("delivery.channels.list", channels.put("revision", "other"))
            else -> replay.respond("delivery.channels.list", channels)
        }
        val error = (planning.channels(replay.target) as Result.Failure).diagnostics.single()
        assertEquals("sdk.delivery", error.code)
        assertEquals(message, error.message)
    }

    @ParameterizedTest
    @CsvSource(
        "OPERATION_UNAVAILABLE,sdk.unsupported",
        "UNKNOWN_OPERATION,sdk.unsupported",
        "DELIVERY_PLAN_STALE,DELIVERY_PLAN_STALE",
    )
    fun preservesTheDifferenceBetweenUnsupportedAndRejectedDiscovery(
        code: String,
        expected: String,
    ) {
        replay.fail("delivery.channels.list", code)
        val result = planning.channels(replay.target) as Result.Failure
        assertEquals(expected, result.diagnostics.single().code)
    }

    @ParameterizedTest
    @CsvSource("no package", "duplicate package", "foreign target", "external uri", "missing receipt", "blank receipt")
    fun declinesAnInexactCoursePackageBeforeAnyNativeReview(reason: String) {
        val retained = request.outputs.single()
        val selection =
            when (reason) {
                "no package" -> emptyList()
                "duplicate package" -> listOf(retained, retained)
                "foreign target" -> listOf(retained.copy(target = request.target.copy(target = "other-game")))
                "external uri" -> listOf(retained.copy(uri = URI("https://example.invalid/course/plan.jar")))
                "blank receipt" -> listOf(retained.copy(receiptId = " "))
                else -> listOf(retained.copy(receiptId = null))
            }

        val rejected = planning.prepare(request.copy(outputs = selection)) as Result.Failure
        assertEquals("delivery.package-receipt", rejected.diagnostics.single().code)
        assertEquals(0L, replay.requestCount())
    }

    @ParameterizedTest
    @CsvSource(
        "missing variant,delivery.package-variant,1",
        "inconsistent launch identity,sdk.delivery,1",
        "missing channel,delivery.channel,2",
        "missing action,delivery.action,2",
        "foreign action,delivery.action,2",
        "provider prerequisite,DELIVERY_CREDENTIALS_REQUIRED,2",
        "provider rejection,DELIVERY_PLAN_STALE,3",
    )
    fun preservesTheReasonTheExactCoursePackageCannotBeReviewed(
        reason: String,
        expected: String,
        reads: Long,
    ) {
        val row = channelRow(channels)
        val selection =
            when (reason) {
                "missing channel" -> request.copy(channelId = "other-course-channel")
                "foreign action" -> request.copy(actionId = "upload")
                else -> request
            }
        when (reason) {
            "missing variant" -> {
                (archive.required("receipt") as ObjectNode).remove(listOf("variantId", "launch"))
            }

            "inconsistent launch identity" -> {
                val launch = archive.required("receipt").required("launch") as ObjectNode
                launch.put("variantId", "android")
            }

            "missing action" -> {
                row.putArray("actions")
            }

            "provider prerequisite" -> {
                row.putArray("actions")
                row
                    .withArray("prerequisites")
                    .addObject()
                    .put("code", "DELIVERY_CREDENTIALS_REQUIRED")
                    .put("message", "The reviewed delivery profile is unavailable.")
            }
        }
        replay.respond("receipts.open", archive)
        if (reads > 1) replay.respond("delivery.channels.list", channels)
        if (reason == "provider rejection") replay.fail("delivery.plan", "DELIVERY_PLAN_STALE")

        val rejected = planning.prepare(selection) as Result.Failure
        assertEquals(expected, rejected.diagnostics.single().code)
        assertEquals(reads, replay.requestCount())
    }

    @ParameterizedTest
    @CsvSource("receipts.open,RECEIPT_NOT_FOUND", "delivery.channels.list,DELIVERY_PROFILE_UNAVAILABLE")
    fun preservesTheSdkDenialBeforeAChannelCanBeReviewed(
        operation: String,
        code: String,
    ) {
        if (operation == "delivery.channels.list") replay.respond("receipts.open", archive)
        replay.fail(operation, code)

        val rejected = planning.prepare(request) as Result.Failure

        assertEquals(code, rejected.diagnostics.single().code)
        assertEquals(if (operation == "receipts.open") 1L else 2L, replay.requestCount())
    }

    @Test
    fun retainsAChannelDeclaredForTheWholeTargetWhenTheCourseArchiveIsPinned() {
        channelRow(channels).remove("variantId")
        (review.required("channel") as ObjectNode).remove("variantId")
        replay.respond("receipts.open", archive)
        replay.respond("delivery.channels.list", channels)
        replay.respond("delivery.plan", review)

        val planned = (planning.prepare(request) as Result.Success).value

        assertEquals("jvm", planned.native?.variantId)
        assertEquals("course-local", planned.channel.id)
        assertEquals("jvm", sdkIdeText(replay.payload(1), "variantId"))
    }

    @Test
    fun rejectsTheDeliveryCatalogueWhenItIgnoresTheSelectedArchiveVariant() {
        replay.respond("receipts.open", archive)
        channelRow(channels).put("variantId", "android")
        replay.respond("delivery.channels.list", channels)

        val rejected = planning.prepare(request) as Result.Failure

        assertEquals("sdk.delivery", rejected.diagnostics.single().code)
        assertEquals("Sarga returned a channel for a different build variant.", rejected.diagnostics.single().message)
        assertEquals("jvm", sdkIdeText(replay.payload(1), "variantId"))
        assertEquals(2L, replay.requestCount())
    }

    private fun channelRow(page: JsonNode): ObjectNode = page.items("items").single() as ObjectNode
}
