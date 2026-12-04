package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRenderChoice
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Path

/**
 * Replays replies encoded by the installed SDK's option and review codec using the retained Blender scene and its
 * authored one-frame PNG product. The installed host has the tracked V5 discovery issue for this scene. The
 * integration suite checks that native rejection and separate saved-frame retrieval.
 */
@EnabledOnOs(OS.LINUX, OS.MAC)
class SdkMediaOptionsTest {
    @TempDir
    lateinit var root: Path

    private lateinit var replay: SdkRequestReplay
    private lateinit var options: SdkMediaOptions
    private lateinit var discovery: ObjectNode
    private lateinit var review: ObjectNode
    private lateinit var source: ArtefactView
    private lateinit var request: MediaRequest

    @BeforeEach
    fun loadTheBlenderProductAndSdkIntervalReview() {
        replay = SdkRequestReplay(root, "main")
        options = SdkMediaOptions(replay.requests)
        val wire =
            checkNotNull(javaClass.getResourceAsStream("/sdk-runtime-replies/blender-interval-review.json"))
                .use { sdkIdeJson.readTree(it) }
        discovery = wire.required("discovery") as ObjectNode
        review = wire.required("review") as ObjectNode
        val row = option(discovery)
        val pin = row.required("sourceReceipt")
        val ref =
            ArtefactRef(
                replay.scope.root
                    .resolve("scene")
                    .toUri(),
                "sarga.blender.native-asset-bundle",
                sdkIdeText(pin, "digest"),
                replay.target,
                null,
                null,
                sdkIdeText(pin, "receiptId"),
            )
        source =
            ArtefactView(
                ref = ref,
                metadata = mapOf("workflowGraphRevision" to sdkIdeText(row, "graphRevision")),
                entries = emptyList(),
                members = emptyList(),
                representation = null,
                reconstructed = false,
                diagnostics = emptyList(),
            )
        request = MediaRequest(replay.target, ref, null, null, null, null, null)
    }

    @AfterEach
    fun closeWorkspaceBinding() = replay.close()

    @Test
    fun discoversMainWithItsBeautyPlaneAndReviewsOnlyFrameZero() {
        val first = discovery.deepCopy().put("nextCursor", "course-blender-product-cursor")
        first.putArray("items")
        replay.respond("media.render.options", first)
        val choice = discover()
        assertEquals("main", choice.product)
        assertEquals(listOf("beauty"), choice.planes)
        assertEquals(listOf("png"), choice.formats)
        val selected = MediaRange("frames", 0, 1)
        assertEquals(listOf(selected), choice.ranges)
        assertNull(choice.review)
        assertEquals("course-blender-product-cursor", sdkIdeText(replay.payload(1), "cursor"))

        replay.respond("media.render.options", review)
        val plan = (options.read(interval(choice), source) as Result.Success).value.single()
        assertEquals(choice, plan.copy(review = null))
        assertEquals(sdkIdeText(review, "revision"), plan.review?.planRevision)
        val payload = replay.payload(2)
        assertEquals(source.ref.identity, sdkIdeText(payload.required("sourceReceipt"), "digest"))
        assertEquals(choice.graphRevision, sdkIdeText(payload, "graphRevision"))
        val selection = payload.required("selection")
        assertEquals(choice.id, sdkIdeText(selection, "optionId"))
        assertEquals(choice.revision, sdkIdeText(selection, "optionRevision"))
        assertEquals(selected, mediaRange(selection.items("ranges").single()))
    }

    @ParameterizedTest
    @CsvSource(
        "cursor type,Sarga did not return nextCursor.",
        "cursor repetition,Sarga returned a repeated render options cursor.",
        "catalogue revision,Sarga changed the render options during paging.",
        "duplicate option,Sarga repeated a render option.",
        "different receipt,Sarga returned an option for a different source or graph.",
        "different digest,Sarga returned an option for a different source or graph.",
        "different graph,Sarga returned an option for a different source or graph.",
        "premature review,Sarga returned an interval review during render discovery.",
    )
    fun refusesBrokenDiscoveryEvidence(
        scenario: String,
        message: String,
    ) {
        val first = discovery.deepCopy()
        val second = discovery.deepCopy()
        when (scenario) {
            "cursor type" -> {
                first.put("nextCursor", 1)
            }

            "cursor repetition" -> {
                first.put("nextCursor", "same")
                second.put("nextCursor", "same")
            }

            "catalogue revision" -> {
                first.put("nextCursor", "next")
                second.put("revision", "unrelated-catalogue")
            }

            "duplicate option" -> {
                first.put("nextCursor", "next")
            }

            "different receipt" -> {
                (option(first).required("sourceReceipt") as ObjectNode).put("receiptId", "other")
            }

            "different digest" -> {
                (option(first).required("sourceReceipt") as ObjectNode).put("digest", "0".repeat(64))
            }

            "different graph" -> {
                option(first).put("graphRevision", "unrelated-graph")
            }

            else -> {
                option(first).replace("reviewPlan", option(review).required("reviewPlan"))
            }
        }
        replay.respond("media.render.options", first)
        if (scenario in setOf("cursor repetition", "catalogue revision", "duplicate option")) {
            replay.respond("media.render.options", second)
        }
        assertEquals(
            message,
            assertThrows(IllegalArgumentException::class.java) { options.read(request, source) }.message,
        )
    }

    @ParameterizedTest
    @ValueSource(strings = ["continuation", "missing review", "changed plan pin", "changed profile", "changed product"])
    fun refusesAReviewForOtherRenderSettings(scenario: String) {
        val offered = discover()
        val row = option(review)
        when (scenario) {
            "continuation" -> review.put("nextCursor", "unrelated-work")
            "missing review" -> row.remove("reviewPlan")
            "changed plan pin" -> review.put("revision", "unrelated-plan")
            "changed profile" -> row.put("profileId", "unrelated-profile")
            else -> row.put("productId", "beauty")
        }
        replay.respond("media.render.options", review)
        val invalid = assertThrows(IllegalArgumentException::class.java) { options.read(interval(offered), source) }
        assertEquals("Sarga returned a review for different render settings.", invalid.message)
    }

    @Test
    fun rejectsMissingOrOutdatedSelectionsBeforeRequestingAnIntervalReview() {
        val choice = discover()
        val valid = interval(choice)
        val invalidInputs =
            listOf(
                request.copy(firstFrame = 0),
                valid.copy(lastFrame = null),
                valid.copy(renderChoice = choice.copy(graphRevision = "old-graph")),
                valid.copy(lastFrame = 1),
            )
        for (invalid in invalidInputs) {
            val rejected = options.read(invalid, source) as Result.Failure
            assertEquals("media.render-selection", rejected.diagnostics.single().code)
        }
        assertEquals(1L, replay.requestCount())
    }

    @Test
    fun retainsNativeDiagnosticsFromDiscoveryAndIntervalReview() {
        replay.fail("media.render.options", "RENDER_OPTIONS_UNAVAILABLE")
        val unavailable = options.read(request, source) as Result.Failure
        assertEquals("RENDER_OPTIONS_UNAVAILABLE", unavailable.diagnostics.single().code)
        val choice = discover()
        replay.fail("media.render.options", "RENDER_OPTION_STALE")
        val changed = options.read(interval(choice), source) as Result.Failure
        assertEquals("RENDER_OPTION_STALE", changed.diagnostics.single().code)
    }

    private fun discover(): MediaRenderChoice {
        replay.respond("media.render.options", discovery)
        return (options.read(request, source) as Result.Success).value.single()
    }

    private fun interval(choice: MediaRenderChoice): MediaRequest =
        request.copy(firstFrame = 0, lastFrame = 0, renderChoice = choice)

    private fun option(page: JsonNode): ObjectNode = page.items("items").single() as ObjectNode
}
