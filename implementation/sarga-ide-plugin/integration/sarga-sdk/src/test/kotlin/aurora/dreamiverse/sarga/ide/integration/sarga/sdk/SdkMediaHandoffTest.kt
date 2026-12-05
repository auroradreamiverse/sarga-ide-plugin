package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaHandoffPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaHandoffSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ReviewedMediaHandoff
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SavedMediaFrame
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files
import java.nio.file.Path

@EnabledOnOs(OS.LINUX, OS.MAC)
class SdkMediaHandoffTest {
    @TempDir
    lateinit var root: Path

    private lateinit var fixture: SdkArrivalReplay
    private lateinit var selection: MediaHandoffSelection
    private lateinit var handoff: SdkMediaHandoff

    @BeforeEach
    fun bindTheExactArrivalFrame() {
        fixture = SdkArrivalReplay(root)
        selection = MediaHandoffSelection(fixture.current.ref, SavedMediaFrame("main", "production", 0))
        handoff = SdkMediaHandoff(fixture.replay.scope, fixture.replay.requests, selection)
    }

    @AfterEach
    fun closeWorkspaceBinding() = fixture.close()

    @Test
    fun approvesTheRecordedPreviewToolAndReopensTheExactSavedPng() {
        fixture.replay.respond(PLAN, fixture.handoff)
        fixture.replay.respond(FRAME, fixture.frameReply)
        val planned = planned(handoff)
        assertEquals(selection, planned.selection)
        assertEquals("png", planned.format)
        assertEquals("macos-preview", planned.tools.single().profile)
        assertNotNull(planned.review)
        val preview = (handoff.framePreview() as Result.Success).value
        assertEquals(fixture.frame.toUri(), preview.uri)
        assertEquals(artefactDigest(fixture.frame), preview.identity)
        assertEquals("png", preview.format)
        val payload = fixture.replay.payload(1)
        assertEquals(0L, payload.required("ordinal").longValue())
        assertEquals("production", sdkIdeText(payload, "profileId"))
    }

    @ParameterizedTest
    @ValueSource(
        strings = ["kind", "id", "digest", "passId", "profileId", "ordinal", "fractional ordinal", "overflow ordinal"],
    )
    fun refusesApprovalForAnotherReceiptOrFrame(dimension: String) {
        val record = fixture.handoff.required("selection") as ObjectNode
        val bundle = record.required("bundle") as ObjectNode
        when (dimension) {
            "kind" -> record.put("kind", "savedMedia")
            "id" -> bundle.put("receiptId", "another")
            "digest" -> bundle.put("digest", "other")
            "passId", "profileId" -> record.put(dimension, "foreign")
            "ordinal" -> record.put("ordinal", 3)
            "fractional ordinal" -> record.put("ordinal", 0.5)
            else -> record.replace("ordinal", sdkIdeJson.readTree("18446744073709551616"))
        }
        fixture.replay.respond(PLAN, fixture.handoff)
        assertThrows(IllegalArgumentException::class.java) { handoff.plan() }
    }

    @ParameterizedTest
    @ValueSource(strings = ["product", "content", "digest", "linked frame"])
    fun refusesAnUnexpectedProductOrFrameFile(dimension: String) {
        val exact = checkNotNull(selection.frame).copy(product = "main")
        val reviewed = SdkMediaHandoff(fixture.replay.scope, fixture.replay.requests, selection.copy(frame = exact))
        val reply = fixture.frameReply
        val content = reply.required("content") as ObjectNode
        when (dimension) {
            "product" -> {
                reply.put("productId", "other")
            }

            "content" -> {
                val wrong =
                    Files.writeString(
                        fixture.replay.scope.root
                            .resolve("different.txt"),
                        "not a frame",
                    )
                content.put("uri", wrong.toUri().toASCIIString())
            }

            "linked frame" -> {
                val alias = Files.createSymbolicLink(fixture.frame.resolveSibling("linked-frame.png"), fixture.frame)
                content.put("uri", alias.toUri().toASCIIString())
            }

            else -> {
                content.put("digest", "0".repeat(64))
            }
        }
        fixture.replay.respond(FRAME, reply)
        assertThrows(IllegalArgumentException::class.java) { reviewed.framePreview() }
        assertEquals("main", sdkIdeText(fixture.replay.payload(0), "productId"))
    }

    @Test
    fun refusesToOpenWhenTheQualifiedNativeToolChangesAfterReview() {
        val original = fixture.handoff
        val current = original.deepCopy()
        (current.items("tools").single() as ObjectNode).put("profileRevision", "new-profile")
        fixture.replay.respond(PLAN, original)
        fixture.replay.respond(PLAN, current)
        val selected = planned(handoff)
        val rejected = handoff.open(selected) as Result.Failure
        assertEquals("media.handoff-review", rejected.diagnostics.single().code)
        assertEquals("macos-preview", sdkIdeText(fixture.replay.payload(1), "toolProfileId"))
        assertEquals(2L, fixture.replay.requestCount())
    }

    @Test
    fun propagatesAnUnavailableNativeToolAfterRecheckingTheSavedFrame() {
        fixture.replay.respond(PLAN, fixture.handoff)
        fixture.replay.respond(PLAN, fixture.handoff)
        fixture.replay.respond(FRAME, fixture.frameReply)
        fixture.replay.fail("media.handoff.open", "NATIVE_TOOL_UNAVAILABLE")
        val plan = planned(handoff)
        val declined = handoff.open(plan) as Result.Failure
        assertEquals("NATIVE_TOOL_UNAVAILABLE", declined.diagnostics.single().code)
        val offered = fixture.replay.payload(3).required("review")
        assertEquals(plan.review?.planId, sdkIdeText(offered, "planId"))
        assertEquals(plan.review?.planRevision, sdkIdeText(offered, "planRevision"))
    }

    @ParameterizedTest
    @CsvSource("review,MEDIA_HANDOFF_STALE,2", "frame,FRAME_NOT_RETAINED,3")
    fun doesNotStartTheViewerWhenTheApprovedArrivalReviewOrFrameDisappears(
        point: String,
        expected: String,
        reads: Long,
    ) {
        fixture.replay.respond(PLAN, fixture.handoff)
        if (point == "review") {
            fixture.replay.fail(PLAN, expected)
        } else {
            fixture.replay.respond(PLAN, fixture.handoff)
            fixture.replay.fail(FRAME, expected)
        }
        val selection = planned(handoff)

        val unavailable = handoff.open(selection) as Result.Failure

        assertEquals(expected, unavailable.diagnostics.single().code)
        assertEquals(reads, fixture.replay.requestCount())
        assertEquals(selection.tools.single().profile, sdkIdeText(fixture.replay.payload(1), "toolProfileId"))
    }

    @ParameterizedTest
    @CsvSource(
        "missing receipt,sdk.unsupported",
        "start only,media.range",
        "end only,media.range",
        "reversed interval,media.range",
        "overflowing interval,media.range",
    )
    fun rejectsInvalidArrivalPreviewSelectionsBeforeOpeningTheNativeReceipt(
        reason: String,
        expected: String,
    ) {
        val media = mediaInTheArrivalProject()
        val saved = fixture.request
        val request =
            when (reason) {
                "missing receipt" -> saved.copy(source = saved.source.copy(receiptId = null))
                "start only" -> saved.copy(lastFrame = null)
                "end only" -> saved.copy(firstFrame = null)
                "reversed interval" -> saved.copy(firstFrame = 9)
                else -> saved.copy(lastFrame = Long.MAX_VALUE)
            }

        val rejected = media.preview(request) as Result.Failure
        assertEquals(expected, rejected.diagnostics.single().code)
        assertEquals(0L, fixture.replay.requestCount())
    }

    @ParameterizedTest
    @ValueSource(strings = ["preview", "render options", "render", "native review"])
    fun refusesToUseARemovedArrivalReceiptAcrossTheMediaEntryPoints(action: String) {
        val media = mediaInTheArrivalProject()
        val saved = fixture.request
        val target = saved.target
        fixture.replay.fail("receipts.open", "RECEIPT_NOT_FOUND")
        val result: Result<*> =
            when (action) {
                "preview" -> {
                    media.preview(saved)
                }

                "render options" -> {
                    media.renderOptions(saved.copy(variant = null, firstFrame = null, lastFrame = null))
                }

                "render" -> {
                    val grant =
                        ActionGrant(target.workspace, "media.render", true, target.graphFingerprint, "Arrival frame 8")
                    media.render(saved.copy(grant = grant)).events().use { checkNotNull(it.toList().last().terminal) }
                }

                else -> {
                    media.mediaHandoff(selection)
                }
            }

        assertEquals("RECEIPT_NOT_FOUND", (result as Result.Failure).diagnostics.single().code)
        assertEquals(saved.source.receiptId, sdkIdeText(fixture.replay.payload(0), "receiptId"))
        assertEquals(saved.source.identity, sdkIdeText(fixture.replay.payload(0), "expectedDigest"))
        assertEquals(1L, fixture.replay.requestCount())
    }

    @ParameterizedTest
    @ValueSource(strings = ["render options", "render", "native review", "legacy open"])
    fun requiresADurableArrivalReceiptForEveryNativeMediaOperation(action: String) {
        val media = mediaInTheArrivalProject()
        val source = fixture.request.source.copy(receiptId = null)
        val saved = fixture.request.copy(source = source)
        val target = saved.target
        val grant = ActionGrant(target.workspace, "media.render", true, target.graphFingerprint, "Review Arrival")

        val result =
            when (action) {
                "render options" -> {
                    media.renderOptions(saved)
                }

                "render" -> {
                    media.render(saved.copy(grant = grant)).events().use {
                        checkNotNull(it.toList().last().terminal)
                    }
                }

                "native review" -> {
                    media.mediaHandoff(selection.copy(source = source))
                }

                else -> {
                    media.openNative(source, grant)
                }
            }

        assertEquals("sdk.unsupported", (result as Result.Failure).diagnostics.single().code)
        assertEquals(0L, fixture.replay.requestCount())
    }

    @ParameterizedTest
    @ValueSource(strings = ["untrusted workspace", "wrong purpose", "changed target", "missing target"])
    fun rejectsAnArrivalViewerActionBeforeReopeningItsReceipt(reason: String) {
        val media = mediaInTheArrivalProject()
        fixture.replay.respond(PLAN, fixture.handoff)
        val plan = planned(handoff)
        val target = fixture.request.target
        val approval =
            ActionGrant(target.workspace, "media.open-native", true, target.graphFingerprint, "Open Arrival frame")
        val request =
            when (reason) {
                "untrusted workspace" -> {
                    ReviewedMediaHandoff(plan, approval.copy(trusted = false))
                }

                "wrong purpose" -> {
                    ReviewedMediaHandoff(plan, approval.copy(action = "media.render"))
                }

                "changed target" -> {
                    ReviewedMediaHandoff(plan, approval.copy(selectionFingerprint = "another-build"))
                }

                else -> {
                    val source = plan.selection.source.copy(target = null)
                    ReviewedMediaHandoff(plan.copy(selection = plan.selection.copy(source = source)), approval)
                }
            }

        val result = media.openMedia(request) as Result.Failure

        assertEquals("media.unapproved", result.diagnostics.single().code)
        assertEquals(1L, fixture.replay.requestCount())
    }

    private fun mediaInTheArrivalProject(): SdkMedia {
        val replay = fixture.replay
        replay.announceSession("recorded-arrival-handoff")
        Files.writeString(replay.scope.root.resolve("sarga.project.json"), """{"targets":[{"id":":boards"}]}""")
        return SdkMedia(replay.channel)
    }

    private fun planned(value: SdkMediaHandoff): MediaHandoffPlan = (value.plan() as Result.Success).value

    private companion object {
        const val PLAN = "media.handoff.plan"
        const val FRAME = "media.frames.open"
    }
}
