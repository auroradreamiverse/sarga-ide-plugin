package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaHandoffPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaHandoffSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRenderChoice
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaTimebase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SavedMediaFrame
import com.google.gson.JsonParser
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.UIUtil
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.ImageIcon

internal class IntellijSavedMediaReviewTest : IntellijSdkPlatformTestCase() {
    private val media get() = IntellijMediaViews(requests, project.service())
    private val frame = SavedMediaFrame("main", "sarga.blender.render-tool", 0, "main")

    fun testExactSavedFrameOpensUnderTheVerifiedBundleAndKeepsItsDigest() {
        val bundle = retainedBundle()
        val track = retainedTrack(bundle)
        val rendered = interact { media.savedStoryboardFrame(track, track.clock.start) }
        val view = interact { media.savedStoryboardMedia(bundle.copy(savedFrame = frame)) }
        val expected = checkNotNull(view.preview)
        val path = Path.of(checkNotNull(rendered.image).description)
        assertEquals(Path.of(expected.uri), path)
        assertTrue(path.startsWith(Path.of(bundle.source.uri)))
        assertEquals(expected.identity, storyboardFileDigest(path))
        assertTrue(rendered.status.contains(expected.identity))
    }

    fun testFrameOutsideSavedIntervalsIsRejectedBeforeLookingUpAnImage() {
        val bundle = retainedBundle()
        val track = retainedTrack(bundle)
        val missing = track.clock.last + 1
        assertEquals(
            "Frame $missing is outside the saved intervals.",
            failure { media.savedStoryboardFrame(track, missing) },
        )
    }

    fun testSavedFrameLookupUsesTheProductOriginAndQualifiedTimelineClock() {
        val track = retainedTrack(retainedBundle())
        assertEquals(frame, track.frame(track.clock.start))
        assertEquals(frame.copy(ordinal = 3), track.frame(track.clock.start + 3))
        assertEquals(24L, track.timelinePosition(50, 2, 48))
        assertNull(track.timelinePosition(50, 0, 48))
        assertNull(track.timelinePosition(50, 2, 120))
    }

    fun testLocalMediaVerificationRejectsRemoteDecoratedAndChangedFileReferences() {
        val bundle = retainedBundle()
        val saved = interact { media.savedStoryboardMedia(bundle.copy(savedFrame = frame)) }
        val image = checkNotNull(saved.preview)
        val expected = Path.of(image.uri)
        assertEquals(expected, interact { media.verifiedStoryboardFile(image) })
        val invalid =
            listOf(
                image.copy(uri = URI("https://example.invalid/course.png")),
                image.copy(uri = URI("file://remote/course.png")),
                image.copy(uri = URI(image.uri.toASCIIString() + "?name=untested")),
                image.copy(uri = URI(image.uri.toASCIIString() + "#frame")),
                image.copy(uri = bundle.source.uri),
                image.copy(uri = expected.resolveSibling("missing-frame.png").toUri()),
                image.copy(identity = "0".repeat(64)),
            )
        for (ref in invalid) {
            assertNull(ref.uri.toString(), interact { media.verifiedStoryboardFile(ref) })
        }
    }

    fun testExplicitFramePreviewSkipsTheFramePickerAndShowsTheReceiptMetadata() {
        val request = retainedBundle().copy(savedFrame = frame)
        withWindow { window ->
            withInput({ error("Explicit frame unexpectedly opened: $it") }) {
                interact { media.preview(request) }
            }
            val tab = checkNotNull(window.contentManager.selectedContent)
            assertEquals("Sarga Media", tab.displayName)
            val label = checkNotNull(UIUtil.findComponentOfType(tab.component, JBLabel::class.java))
            val image = label.icon as ImageIcon
            assertTrue(image.iconWidth > 0)
            assertTrue(Path.of(image.description).startsWith(Path.of(request.source.uri)))
            val text = checkNotNull(UIUtil.findComponentOfType(tab.component, JBTextArea::class.java))
            assertTrue(text.text.contains(request.source.identity))
            assertFalse(text.isEditable)
        }
    }

    fun testCancellingSavedFrameSelectionPreservesTheCurrentMediaTab() {
        val request = retainedBundle()
        withWindow { window ->
            interact { project.service<IntellijEvidenceViews>().show("Previous Evidence", "Saved viewport") }
            val previous = window.contentManager.selectedContent
            withInput({ prompt ->
                when {
                    "declared product ID" in prompt -> "main"
                    "frame ordinal" in prompt -> null
                    else -> error("Unexpected frame query: $prompt")
                }
            }) { interact { media.preview(request) } }
            assertSame(previous, window.contentManager.selectedContent)
        }
    }

    fun testReviewedHandoffReturnsTheSdkQualifiedToolForTheExactFrame() {
        val request = retainedBundle()
        val selected = MediaHandoffSelection(request.source, frame)
        val plan = interact { requests.query<MediaHandoffPlan>(selected, SargaWorkflowServer::mediaHandoff) }
        assertEquals(selected, plan.selection)
        assertNotNull(plan.review)
        assertEquals(plan.tools.single(), interact { media.storyboardHandoff(request, frame) })
    }

    fun testNativeHandoffRejectsASupersededApplicationPinBeforeApproval() {
        val request = retainedBundle().copy(savedFrame = frame)
        val pinned = checkNotNull(interact { media.storyboardHandoff(request, frame) })
        withApproval({ error("A changed tool revision unexpectedly asked for approval: $it") }) {
            assertEquals(
                "The reviewed native media selection changed. Open the saved result again.",
                failure { media.openNative(request, pinned.copy(revision = "superseded-tool-revision")) },
            )
        }
    }

    fun testDeclinedExplicitHandoffShowsTheExactToolProfileAndFrameWithoutLaunching() {
        val request = retainedBundle().copy(savedFrame = frame)
        val tool = checkNotNull(interact { media.storyboardHandoff(request, frame) })
        var approvedPrompt: String? = null
        withWindow { window ->
            val previous = window.contentManager.selectedContent
            withApproval({ prompt ->
                approvedPrompt = prompt
                Messages.NO
            }) {
                withInput({ error("Explicit handoff frame unexpectedly opened a picker: $it") }) {
                    interact { media.openNative(request, tool) }
                }
            }
            assertSame(previous, window.contentManager.selectedContent)
        }
        val prompt = checkNotNull(approvedPrompt)
        assertTrue(prompt.contains(request.source.uri.toString()))
        assertTrue(prompt.contains("frame ordinal 0 from main"))
        assertTrue(prompt.contains("${tool.id} (${tool.profile})"))
    }

    fun testCancellingNativeFrameSelectionDoesNotRequestHandoffApproval() {
        val request = retainedBundle()
        var frameAsked = false
        withApproval({ error("Cancelled native frame unexpectedly asked for approval: $it") }) {
            withInput({ prompt ->
                when {
                    "declared product ID" in prompt -> {
                        "main"
                    }

                    "frame ordinal" in prompt -> {
                        frameAsked = true
                        null
                    }

                    else -> {
                        error("Unexpected native handoff query: $prompt")
                    }
                }
            }) { interact { media.openNative(request) } }
        }
        assertTrue(frameAsked)
    }

    fun testUnavailableFrameDoesNotOfferANativeApplication() {
        val request = retainedBundle()
        val missing = frame.copy(ordinal = 100)
        assertNull(interact { media.storyboardHandoff(request, missing) })
    }

    fun testNativeHandoffForAnUnavailableFrameCannotRequestApproval() {
        val request = retainedBundle()
        val missing = frame.copy(ordinal = 100)
        val selected = MediaHandoffSelection(request.source, missing)
        val expected =
            interact { runCatching { requests.query<MediaHandoffPlan>(selected, SargaWorkflowServer::mediaHandoff) } }
        val reason =
            expected.fold(
                onSuccess = { plan ->
                    assertEmpty(plan.tools)
                    checkNotNull(plan.prerequisites.firstOrNull()).message
                },
                onFailure = { problem -> checkNotNull(problem.message) },
            )
        withApproval({ error("Unavailable frame unexpectedly asked for approval: $it") }) {
            assertEquals(reason, failure { media.openNative(request.copy(savedFrame = missing)) })
        }
    }

    fun testCancellingRenderProductSelectionNeverRequestsAFrameInterval() {
        val source = retainedScene()
        withInput({ error("A dismissed product picker cannot request a frame range: $it") }) {
            select("Sarga Render Product and Profile", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                labels.single { it.startsWith("main · sarga.blender.render-tool") }
            }
            withApproval({ error("A dismissed product picker cannot request approval: $it") }) {
                interact { assertNull(media.selectRenderRange(source, listOf(renderChoice()))) }
            }
        }
    }

    fun testCancellingTheReviewedProductFrameRangeNeverStartsRendering() {
        val source = retainedScene()
        select("Sarga Render Product and Profile") { labels ->
            labels.single { it.startsWith("main · sarga.blender.render-tool") }
        }
        var asked = false
        withInput({ prompt ->
            assertTrue(prompt.startsWith("Choose an interval within "))
            asked = true
            null
        }) {
            withApproval({ error("A dismissed range cannot request approval: $it") }) {
                interact { assertNull(media.selectRenderRange(source, listOf(renderChoice()))) }
            }
        }
        assertTrue(asked)
    }

    fun testRenderRejectsReversedAndUnpublishedFrameRangesBeforeApproval() {
        val source = retainedScene()
        val choice = renderChoice()
        assertTrue(choice.ranges.any { it.start == 0L && it.endExclusive == 1L })
        val cases = listOf(1L to 0L, 0L to 1L, -1L to 0L)
        for ((first, last) in cases) {
            val selection = source.copy(firstFrame = first, lastFrame = last)
            select("Sarga Render Product and Profile") { labels ->
                labels.single { it.startsWith("main · sarga.blender.render-tool") }
            }
            val failure =
                interact { runCatching { media.selectRenderRange(selection, listOf(choice)) }.exceptionOrNull() }
            assertEquals(
                "Frame interval $first:$last",
                "Enter a frame interval within the selected render product's ranges.",
                failure?.message,
            )
        }
    }

    fun testUnparsableRenderRangeDoesNotBecomeAZeroFrameRequest() {
        val source = retainedScene()
        for (invalid in listOf("0", "0:0:1", "frame:0", "0:0.5", "9223372036854775808:0")) {
            select("Sarga Render Product and Profile") { labels ->
                labels.single { it.startsWith("main · sarga.blender.render-tool") }
            }
            withInput({ invalid }) {
                val failure =
                    interact {
                        runCatching {
                            media.selectRenderRange(
                                source,
                                listOf(renderChoice()),
                            )
                        }.exceptionOrNull()
                    }
                assertEquals(invalid, "Enter two whole frame numbers.", failure?.message)
            }
        }
    }

    fun testDeclinedFrameZeroRenderShowsProductProfileAndExactBuildIdentity() {
        val source = retainedScene()
        var review: String? = null
        withApproval({ prompt ->
            review = prompt
            Messages.NO
        }) {
            val choice = renderChoice()
            val selected = source.copy(firstFrame = 0, lastFrame = 0, renderChoice = choice)
            val reviewed = choice.copy(review = MediaReview("render-review", choice.revision))
            interact { assertNull(media.approveRenderRange(selected, reviewed)) }
        }
        val text = checkNotNull(review)
        assertTrue(text.contains(source.source.identity))
        assertTrue(text.contains("from 0 through 0"))
        assertTrue(text.contains("product main, profile sarga.blender.render-tool"))
    }

    fun testAChangedRenderProductDoesNotSilentlyFallBackToTheCurrentBeautyPlane() {
        val source = retainedScene()
        val pinned = renderChoice().copy(id = "changed-render-product")
        withInput({ error("A stale render pin selected a new frame range: $it") }) {
            withApproval({ error("A stale render pin requested approval: $it") }) {
                assertEquals(
                    "The selected source has no declared render products.",
                    failure { media.selectRenderRange(source.copy(renderChoice = pinned), listOf(renderChoice())) },
                )
            }
        }
    }

    fun testUnreviewedAndChangedRenderOptionsCannotObtainAnApprovalGrant() {
        val choice = renderChoice()
        val source = retainedScene().copy(firstFrame = 0, lastFrame = 0, renderChoice = choice)
        val reviewed = choice.copy(review = MediaReview("render-review", choice.revision))
        val mismatches =
            listOf(
                choice,
                reviewed.copy(revision = "later-option"),
                reviewed.copy(graphRevision = "later-graph"),
                reviewed.copy(inputRevision = "later-input"),
                reviewed.copy(profileRevision = "another-profile-revision"),
                reviewed.copy(product = "other-product"),
                reviewed.copy(planes = listOf("depth")),
                reviewed.copy(ranges = listOf(MediaRange("frames", 1, 2))),
            )
        withApproval({ error("A changed render selection requested approval: $it") }) {
            for (changed in mismatches) {
                assertEquals(
                    "Sarga returned a different render selection. Review the current product and frame range.",
                    failure { media.approveRenderRange(source, changed) },
                )
            }
        }
    }

    fun testPinnedRenderProductSkipsPickerAndSendsOnlyItsExactRangeForReview() {
        val source = retainedScene()
        val choice = renderChoice()
        val base = source.copy(firstFrame = 0, lastFrame = 0, renderChoice = choice)
        val selected = interact { media.selectRenderRange(base, listOf(choice.copy(id = "another-choice"), choice)) }
        assertEquals(base, selected)
    }

    fun testCancellingTheSavedProductsLeavesTheExistingToolWindowUntouched() {
        val bundle = retainedBundle()
        withWindow { window ->
            interact { project.service<IntellijEvidenceViews>().show("Previous Evidence", "Saved viewport") }
            val previous = window.contentManager.selectedContent
            withInput({ prompt ->
                assertTrue(prompt.contains("declared product ID"))
                null
            }) { interact { media.preview(bundle) } }
            assertSame(previous, window.contentManager.selectedContent)
        }
    }

    fun testInvalidFrameOrdinalDoesNotOpenAnyFrameBundleMember() {
        val bundle = retainedBundle()
        for (invalid in listOf("-1", "1.5", "not-a-frame", "9223372036854775808")) {
            withInput({ prompt ->
                if ("declared product ID" in prompt) {
                    "main"
                } else if ("frame ordinal" in prompt) {
                    invalid
                } else {
                    error("Unexpected saved media query: $prompt")
                }
            }) {
                assertEquals(invalid, "Enter a nonnegative frame ordinal.", failure { media.preview(bundle) })
            }
        }
    }

    fun testTheSelectedProductAndWhitespacePaddedOrdinalReopenTheSameVerifiedFrame() {
        val bundle = retainedBundle()
        val exact = interact { media.savedStoryboardMedia(bundle.copy(savedFrame = frame)) }
        val expected = checkNotNull(exact.preview)
        withWindow { window ->
            withInput({ prompt ->
                when {
                    "declared product ID" in prompt -> "main"
                    "frame ordinal" in prompt -> "  0  "
                    else -> error("Unexpected saved media query: $prompt")
                }
            }) { interact { media.preview(bundle) } }
            val content = checkNotNull(window.contentManager.selectedContent)
            val image =
                checkNotNull(
                    UIUtil.findComponentOfType(content.component, JBLabel::class.java),
                ).icon as ImageIcon
            assertEquals(Path.of(expected.uri), Path.of(image.description))
            assertEquals(expected.identity, storyboardFileDigest(Path.of(image.description)))
        }
    }

    fun testNativeHandoffUnknownProductDoesNotRequestApprovalForTheFirstAvailableTool() {
        val bundle = retainedBundle()
        withInput({ prompt ->
            when {
                "declared product ID" in prompt -> "unknown-product"
                "frame ordinal" in prompt -> "0"
                else -> error("Unexpected native media query: $prompt")
            }
        }) {
            withApproval({ error("An unknown product cannot request native handoff approval: $it") }) {
                assertNotNull(failure { media.openNative(bundle) })
            }
        }
    }

    fun testApprovedRenderRangeBindsTheExactPassProfileGrantAndOption() {
        val scene = retainedScene()
        val option = renderChoice()
        val reviewed = option.copy(review = MediaReview("signed-render-option", option.revision))
        val selected = scene.copy(firstFrame = 0, lastFrame = 0, renderChoice = option)
        withApproval({ prompt ->
            assertTrue(prompt.contains(scene.source.identity))
            assertTrue(prompt.contains("from 0 through 0"))
            Messages.YES
        }) {
            val result = checkNotNull(interact { media.approveRenderRange(selected, reviewed) })
            assertEquals(reviewed, result.renderChoice)
            assertEquals(option.pass, result.variant)
            assertEquals(option.profile, result.profile)
            assertEquals(scene.source, result.source)
            assertEquals(0L, result.firstFrame)
            assertEquals(0L, result.lastFrame)
            val grant = checkNotNull(result.grant)
            assertEquals("media.render", grant.action)
            assertEquals(scene.target.workspace, grant.workspace)
        }
    }

    fun testMissingRenderProductUsesTheSdkPrerequisiteInsteadOfOfferingARange() {
        val scene = retainedScene()
        val option = renderChoice()
        val required =
            Diagnostic(
                "RENDER_ENGINE_REQUIRED",
                "error",
                "Register the profile that produced the saved scene.",
                null,
                null,
                null,
            )
        withInput({ error("An unavailable product must not request frames: $it") }) {
            withApproval({ error("An unavailable product must not request approval: $it") }) {
                assertEquals(
                    required.message,
                    failure { media.selectRenderRange(scene, listOf(option.copy(prerequisites = listOf(required)))) },
                )
            }
        }
    }

    fun testProductsWithoutRangesRemainUnavailableEvenWhenTheProfileIsCurrent() {
        val scene = retainedScene()
        val option = renderChoice()
        withInput({ error("No declared frames may be inferred: $it") }) {
            for (options in listOf(emptyList(), listOf(option.copy(ranges = emptyList())))) {
                assertEquals(
                    "The selected source has no declared render products.",
                    failure { media.selectRenderRange(scene, options) },
                )
            }
        }
    }

    fun testOnlyTheCurrentProductWithDeclaredIntervalsCanReachRangeSelection() {
        val scene = retainedScene()
        val option = renderChoice()
        val missing = Diagnostic("BLENDER_SETUP", "error", "Resolve the Blender profile.", null, null, null)
        val blocked = option.copy(id = "prior-review", product = "blocked-preview", prerequisites = listOf(missing))
        val empty = option.copy(id = "empty-review", product = "empty-preview", ranges = emptyList())
        val pinned = scene.copy(firstFrame = 0, lastFrame = 0)
        select("Sarga Render Product and Profile") { labels ->
            assertTrue(labels.single().startsWith("${option.product} · ${option.profile}"))
            labels.single()
        }
        withInput({ error("The exact existing interval requires no input: $it") }) {
            assertEquals(
                pinned.copy(renderChoice = option),
                interact {
                    media.selectRenderRange(pinned, listOf(blocked, option, empty))
                },
            )
        }
    }

    fun testLegacyRenderChoiceWithoutProductIdLabelsThePassAndKeepsItsProfile() {
        val scene = retainedScene()
        val legacy = renderChoice().copy(pass = "beauty", product = null)
        val selected = scene.copy(firstFrame = 0, lastFrame = 0)
        select("Sarga Render Product and Profile") { labels ->
            labels.single { it.startsWith("beauty · ${legacy.profile}") }
        }
        val interval = checkNotNull(interact { media.selectRenderRange(selected, listOf(legacy)) })
        val reviewed = legacy.copy(review = MediaReview("pass-only", legacy.revision))
        withApproval({ prompt ->
            assertTrue(prompt.contains("product beauty, profile ${legacy.profile}"))
            Messages.YES
        }) {
            val approved = checkNotNull(interact { media.approveRenderRange(interval, reviewed) })
            assertEquals("beauty", approved.variant)
            assertEquals(legacy.profile, approved.profile)
            assertEquals(reviewed.review, approved.renderChoice?.review)
        }
    }

    fun testEachDeclaredRenderRangeMustContainTheWholeReviewedInterval() {
        val scene = retainedScene()
        val qualified = renderChoice().copy(ranges = listOf(MediaRange("frames", 0, 3), MediaRange("frames", 5, 8)))
        val pinned = scene.copy(renderChoice = qualified)
        for ((first, last) in listOf(0L to 2L, 1L to 1L, 5L to 7L, 7L to 7L)) {
            val expected = pinned.copy(firstFrame = first, lastFrame = last)
            assertEquals(expected, interact { media.selectRenderRange(expected, listOf(qualified)) })
        }
        for ((first, last) in listOf(2L to 5L, 3L to 4L, 0L to 7L, 7L to 8L)) {
            assertEquals(
                "Enter a frame interval within the selected render product's ranges.",
                failure {
                    media.selectRenderRange(pinned.copy(firstFrame = first, lastFrame = last), listOf(qualified))
                },
            )
        }
    }

    fun testPartiallyPinnedFrameRangeRequiresOneCompleteInterval() {
        val scene = retainedScene()
        val option = renderChoice()
        val qualified = option.copy(ranges = listOf(MediaRange("frames", 10, 13), MediaRange("frames", 24, 27)))
        for (incomplete in listOf(scene.copy(firstFrame = 10), scene.copy(lastFrame = 26))) {
            withInput({ prompt ->
                assertEquals("Choose an interval within 10:12, 24:26", prompt)
                " 24 : 26 "
            }) {
                val selected =
                    interact { media.selectRenderRange(incomplete.copy(renderChoice = qualified), listOf(qualified)) }
                assertEquals(incomplete.copy(firstFrame = 24, lastFrame = 26, renderChoice = qualified), selected)
            }
        }
    }

    fun testUnqualifiedSceneHandoffKeepsTheSdkReasonAndDoesNotRequestApproval() {
        val scene = retainedScene()
        assertNull(interact { media.storyboardHandoff(scene) })
        val result =
            interact {
                runCatching {
                    requests.query<MediaHandoffPlan>(
                        MediaHandoffSelection(scene.source, null),
                        SargaWorkflowServer::mediaHandoff,
                    )
                }
            }
        val expected =
            result.exceptionOrNull()?.message ?: result
                .getOrThrow()
                .prerequisites
                .firstOrNull()
                ?.message
                ?: "Sarga has no qualified native application for this selection."
        withInput({ error("A whole scene handoff must not ask for a frame: $it") }) {
            withApproval({ error("An unqualified scene requested approval: $it") }) {
                assertEquals(expected, failure { media.openNative(scene) })
            }
        }
    }

    fun testAChangedRenderReceiptFailsBeforeAnEditorCanExposeItsRangePicker() {
        val scene = retainedScene()
        val substituted = scene.copy(source = scene.source.copy(identity = "0".repeat(64)))
        val before = interact { readSavedArtefacts(requests, scene.target) }.map { it.ref }.toSet()
        withInput({ error("A changed receipt requested a frame interval: $it") }) {
            withApproval({ error("A changed receipt requested render approval: $it") }) {
                assertNotNull(failure { media.render(substituted) })
            }
        }
        assertEquals(before, interact { readSavedArtefacts(requests, scene.target) }.map { it.ref }.toSet())
    }

    fun testTwoAvailableProductsWithTheSamePassKeepTheSelectedProductAndProfile() {
        val scene = retainedScene()
        val primary = renderChoice()
        val depth = primary.copy(id = "depth-output", product = "depth", profile = "depth-profile")
        assertEquals(primary.pass, depth.pass)
        select("Sarga Render Product and Profile") { labels ->
            assertEquals(
                listOf(
                    "${primary.product} · ${primary.profile} · ${primary.planes.joinToString()}",
                    "depth · depth-profile · ${depth.planes.joinToString()}",
                ),
                labels,
            )
            labels.last()
        }
        withInput({ "0:0" }) {
            val selection = interact { media.selectRenderRange(scene, listOf(primary, depth)) }
            assertEquals(scene.copy(firstFrame = 0, lastFrame = 0, renderChoice = depth), selection)
        }
    }

    fun testIntervalReviewCannotSubstituteTheProfileForAnOtherwiseMatchingRenderProduct() {
        val scene = retainedScene()
        val choice = renderChoice()
        val pinned = scene.copy(firstFrame = 0, lastFrame = 0, renderChoice = choice)
        val selected = checkNotNull(interact { media.selectRenderRange(pinned, listOf(choice)) })
        val wrong =
            choice.copy(
                profile = "retired-blender-profile",
                review = MediaReview("retired-profile-interval", choice.revision),
            )
        withApproval({ error("A changed profile cannot reach final approval: $it") }) {
            assertEquals(
                "Sarga returned a different render selection. Review the current product and frame range.",
                failure { media.approveRenderRange(selected, wrong) },
            )
        }
    }

    fun testNativeHandoffOfTheVerifiedBundleCanDeclineTheExactChosenFrame() {
        val bundle = retainedBundle()
        val before = interact { readSavedArtefacts(requests, bundle.target) }.map { it.ref }.toSet()
        var frameAsked = false
        withInput({ prompt ->
            if ("frame ordinal" in prompt) {
                frameAsked = true
                "0"
            } else {
                assertTrue(prompt.contains("declared product ID"))
                "main"
            }
        }) {
            withApproval({ prompt ->
                assertTrue(prompt.contains("frame ordinal 0"))
                assertTrue(prompt.contains(bundle.source.uri.toString()))
                Messages.NO
            }) {
                interact { media.openNative(bundle) }
            }
        }
        assertTrue(frameAsked)
        assertEquals(before, interact { readSavedArtefacts(requests, bundle.target) }.map { it.ref }.toSet())
    }

    private fun renderChoice(): MediaRenderChoice {
        val evidence = environmentPath("SARGA_INTELLIJ_MEDIA_EVIDENCE")
        val wire = JsonParser.parseString(Files.readString(evidence.resolve("fresh-options.jsonl"))).asJsonObject
        val choice =
            wire
                .getAsJsonObject("result")
                .getAsJsonArray("items")
                .single()
                .asJsonObject
        return MediaRenderChoice(
            choice.get("optionId").asString,
            choice.get("optionRevision").asString,
            choice.get("graphRevision").asString,
            choice.get("inputRevision").asString,
            choice.get("passId").asString,
            choice.get("productId").asString,
            choice.getAsJsonArray("planes").map { it.asString },
            choice.get("profileId").asString,
            choice.get("profileRevision").asString,
            decode(choice.get("clock")),
            decode(choice.get("allowedRanges")),
            choice.getAsJsonArray("formats").map { it.asString },
            decode(choice.get("prerequisites")),
            null,
        )
    }

    private fun retainedScene(): MediaRequest {
        val evidence = environmentPath("SARGA_INTELLIJ_MEDIA_EVIDENCE")
        val record = JsonParser.parseString(Files.readString(evidence.resolve("fixture-receipts.json"))).asJsonObject
        val root = Path.of(record.get("project").asString)
        val snapshot = interact { requests.read { it.openProject(OpenProject(root.toUri())) } }
        val owner = snapshot.targets.single { it.ref.target == "main" }.ref
        val scene = record.getAsJsonObject("scene")
        val ref =
            interact { readSavedArtefacts(requests, owner, scene.get("format").asString) }
                .single { it.ref.receiptId == scene.get("receiptId").asString }
        assertTrue(ref.isAvailable())
        return MediaRequest(owner, ref.ref, null, null, null, null, null)
    }

    private fun retainedBundle(): MediaRequest {
        val dir = environmentPath("SARGA_INTELLIJ_MEDIA_EVIDENCE")
        val record = JsonParser.parseString(Files.readString(dir.resolve("fixture-receipts.json"))).asJsonObject
        val root = Path.of(record.get("project").asString)
        val receipt = record.getAsJsonObject("rendered")
        val expected = receipt.get("receiptId").asString
        val format = receipt.get("format").asString
        val snapshot = interact { requests.read { it.openProject(OpenProject(root.toUri())) } }
        val owner = snapshot.targets.single { it.ref.target == "main" }.ref
        val saved = interact { readSavedArtefacts(requests, owner, format) }.single { it.ref.receiptId == expected }
        assertTrue("The retained SDK media fixture must be current.", saved.isAvailable())
        return MediaRequest(owner, saved.ref, null, null, null, null, null)
    }

    private fun retainedTrack(bundle: MediaRequest): IntellijStoryboardFrameSource {
        val evidence = environmentPath("SARGA_INTELLIJ_MEDIA_EVIDENCE")
        val wire = JsonParser.parseString(Files.readString(evidence.resolve("fresh-options.jsonl"))).asJsonObject
        val choice =
            wire
                .getAsJsonObject("result")
                .getAsJsonArray("items")
                .single()
                .asJsonObject
        val source = choice.getAsJsonObject("sourceReceipt").get("receiptId").asString
        val published =
            interact { readSavedArtefacts(requests, bundle.target, bundle.source.format) }
                .single { it.ref == bundle.source }
        assertTrue(source in published.dependencyReceiptIds)
        val timebase = decode<MediaTimebase>(choice.get("clock"))
        val ranges = decode<List<MediaRange>>(choice.get("allowedRanges"))
        val clock = checkNotNull(IntellijPlaybackClock.create(timebase, ranges))
        val product = choice.get("productId").asString
        val selected = bundle.copy(variant = choice.get("passId").asString, profile = choice.get("profileId").asString)
        return IntellijStoryboardFrameSource(selected, clock, product, 2, 48)
    }

    private fun failure(execute: suspend () -> Any?): String? =
        interact { runCatching { execute() }.exceptionOrNull()?.message }

    private fun withWindow(exercise: (ToolWindow) -> Unit) {
        val manager = ToolWindowManager.getInstance(project)
        val existing = manager.getToolWindow("Sarga")
        val window = existing ?: manager.registerToolWindow("Sarga") { canCloseContent = true }
        try {
            exercise(window)
        } finally {
            if (existing == null) manager.unregisterToolWindow("Sarga")
        }
    }

    private fun withInput(
        answer: (String) -> String?,
        exercise: () -> Unit,
    ) {
        val previous = TestDialogManager.setTestInputDialog { prompt -> answer(prompt) }
        try {
            exercise()
        } finally {
            TestDialogManager.setTestInputDialog(previous)
        }
    }

    private fun withApproval(
        answer: (String) -> Int,
        exercise: () -> Unit,
    ) {
        val previous = TestDialogManager.setTestDialog { prompt -> answer(prompt) }
        try {
            exercise()
        } finally {
            TestDialogManager.setTestDialog(previous)
        }
    }
}
