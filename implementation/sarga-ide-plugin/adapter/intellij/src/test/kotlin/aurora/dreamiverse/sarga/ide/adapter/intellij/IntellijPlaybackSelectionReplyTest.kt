package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaTimebase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SavedStoryboardPreview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardIdentity
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardPreviewContent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardShot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.DialogWrapper
import java.net.URI

internal class IntellijPlaybackSelectionReplyTest : IntellijNativeReplyTestCase() {
    private val controls get() = IntellijStoryboardPlayback(requests, project.service<IntellijEvidenceViews>())
    private val root = URI("file:///course/")
    private val target =
        TargetRef(WorkspaceRef("course", root, 6), ":course", "course", "sdk", "graph-r6", SourceDialect.KOTLIN)
    private val source = ref("Arrival.sarga", "storyboard-source")
    private val animatic = ref("arrival-animatic", "unreal.storyboard.media", "animatic")
    private val plate = ref("plate.png", "png", "plate")
    private val reel = ref("arrival-audio.m4a", "m4a", "voice-track")
    private val profile = "unreal-sequence-png"
    private val frames = MediaTimebase("arrival-cutscene", "frames", 1, 24)
    private val spans = listOf(MediaRange("frames", 8, 12))
    private val error = Diagnostic("MEDIA_TRACK_STALE", "error", "Publish a new Arrival media track.", null, null, null)
    private val identity =
        StoryboardIdentity("arrival", "typed", "course", "campaign", "source", source.uri, null, null, null)
    private val shot =
        StoryboardShot("entrance", "Beacon entrance", 0, null, null, emptyList(), emptyList(), listOf(plate), null)
    private val catalogue =
        StoryboardView(source, "Arrival", "board-r6", listOf(shot), emptyList(), sdkIdentity = identity)
    private val playable =
        MediaView(
            animatic,
            null,
            "frame-sequence",
            CapabilitySet(emptySet(), emptyMap(), "registered"),
            null,
            "24",
            emptyList(),
            emptyList(),
            metadata = mapOf("pass" to "beauty", "mediaAvailability" to "available"),
            profile = profile,
            timebase = frames,
            availableRanges = spans,
        )

    fun testUnreviewableFrameTracksKeepProviderEvidenceInsteadOfOpeningThePlayer() {
        val missing = "The saved preview has no verified frame interval."
        val cases =
            listOf(
                playable.copy(timebase = null) to missing,
                playable.copy(timebase = MediaTimebase("audio", "samples", 1, 48000)) to missing,
                playable.copy(timebase = MediaTimebase("storyboard", "ticks", 1, 24)) to missing,
                playable.copy(metadata = mapOf("pass" to "beauty", "mediaAvailability" to "stale")) to missing,
                playable.copy(metadata = mapOf("pass" to "beauty", "mediaAvailability" to "missing")) to missing,
                playable.copy(metadata = emptyMap()) to missing,
                playable.copy(profile = null) to missing,
                playable.copy(profile = "another-profile") to missing,
                playable.copy(availableRanges = emptyList()) to missing,
                playable.copy(availableRanges = listOf(MediaRange("ticks", 8, 12))) to missing,
                playable.copy(availableRanges = listOf(MediaRange("frames", 8, 12), MediaRange("frames", 11, 16))) to
                    missing,
                playable.copy(timebase = null, diagnostics = listOf(error)) to error.description(),
            )
        withEvidenceWindow { window ->
            for ((view, message) in cases) {
                val (board, selected) = withMedia(animatic)
                preview(animatic, view)
                interact { controls.open(board, selected, chooseMedia = true) }
                val explanation = evidenceText(window, selected.title)
                assertTrue(view.toString(), explanation.contains(message))
                assertTrue(explanation.contains(animatic.receiptId.orEmpty()))
                assertTrue(explanation.contains("Shot · entrance"))
            }
        }
    }

    fun testAlternateMediaReceiptAndSdkFailureAreShownAgainstTheOriginalShot() =
        withEvidenceWindow { window ->
            val (board, selected) = withMedia(animatic)
            preview(animatic, playable.copy(source = animatic.copy(identity = "replacement-file")))
            interact { controls.open(board, selected, chooseMedia = false) }
            assertTrue(
                evidenceText(window, selected.title).contains("Sarga returned a different storyboard media receipt."),
            )
            nativeReject("preview", error) { assertEquals(animatic, decode<MediaRequest>(it).source) }
            interact { controls.open(board, selected, chooseMedia = false) }
            assertTrue(evidenceText(window, selected.title).contains(error.description()))
        }

    fun testRetainedNonPlayableOutputsKeepTheirExactEvidenceWithoutResolvingAnExternalTool() =
        withEvidenceWindow { window ->
            val cases =
                listOf(
                    plate to "Select a saved sheet or a supported media track.",
                    reel to error.description(),
                    ref("notes.txt", "text/plain", "notes") to "Select a saved sheet or a supported media track.",
                )
            for ((selected, expected) in cases) {
                val view =
                    playable.copy(
                        source = selected,
                        resource = selected.uri,
                        preview = selected.copy(uri = root.resolve("other")),
                        diagnostics = if (selected == reel) listOf(error) else emptyList(),
                    )
                preview(selected, view)
                val (board, entry) = withMedia(selected)
                interact { controls.open(board, entry, chooseMedia = true) }
                val note = evidenceText(window, entry.title)
                assertTrue(note.contains(expected))
                assertTrue(note.contains(selected.receiptId.orEmpty()))
            }
        }

    fun testCancelledMediaPickerDoesNotResolveAnyReceiptOrRewriteTheStoryboard() =
        withEvidenceWindow { window ->
            interact { controls.open(catalogue, shot, chooseMedia = true) }
            val initial = evidenceText(window, shot.title)
            val (board, selected) = withMedia(animatic, reel)
            select("Saved Storyboard Media", DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                assertEquals(IntellijStoryboardPlayback.attachments(board, selected).map { it.label }, labels)
                labels.last()
            }
            interact { controls.open(board, selected, chooseMedia = true) }
            assertEquals(initial, evidenceText(window, shot.title))
        }

    fun testCancellingTheBoardTimelineDoesNotFallBackToAStaticPreview() =
        withEvidenceWindow { window ->
            interact { controls.open(catalogue, shot, chooseMedia = true) }
            val initial = evidenceText(window, shot.title)
            val (board, selected) = withMedia(animatic)
            nativeExchange("preview") { payload ->
                assertEquals(animatic, decode<MediaRequest>(payload).source)
                java.util.concurrent.CompletableFuture.completedFuture(
                    reply(
                        null,
                        phase = aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase.CANCELLED,
                    ),
                )
            }
            val problem =
                interact { runCatching { controls.open(board, selected, chooseMedia = false) }.exceptionOrNull() }
            assertTrue(problem is kotlinx.coroutines.CancellationException)
            assertEquals(initial, evidenceText(window, shot.title))
        }

    fun testStaticBoardAndSelectedShotKeepTheirSeparatePublishedEvidence() =
        withEvidenceWindow { window ->
            val other = shot.copy(id = "exit", title = "Beacon exit", media = listOf(reel))
            val board = catalogue.copy(shots = listOf(shot, other), diagnostics = listOf(error))
            interact { controls.open(board, null, chooseMedia = false) }
            val complete = evidenceText(window, board.title)
            assertTrue(complete.contains("Beacon entrance · png · plate"))
            assertTrue(complete.contains("Beacon exit · m4a · voice-track"))
            assertTrue(complete.contains(error.description()))
            interact { controls.open(board, shot, chooseMedia = false) }
            val selected = evidenceText(window, shot.title)
            assertTrue(selected.contains("Shot · entrance"))
            assertFalse(selected.contains("voice-track"))
            assertTrue(selected.contains("No current playable media was published for this selection."))
        }

    fun testShotEvidenceUsesResolvedCuesAndUnreceiptedMediaFromThatShotOnly() =
        withEvidenceWindow { window ->
            val legacyAudio = reel.copy(receiptId = null)
            val entrance =
                shot.copy(
                    media = listOf(legacyAudio),
                    resolvedCues =
                        listOf(
                            aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardCuePosition(
                                "beacon-line",
                                "dialogue",
                                23,
                            ),
                        ),
                )
            val exit = shot.copy(id = "exit", title = "Beacon exit", media = listOf(plate))
            val board = catalogue.copy(shots = listOf(entrance, exit))
            interact { controls.open(board, entrance, chooseMedia = false) }
            val notes = evidenceText(window, entrance.title)
            assertTrue(notes.contains("dialogue · beacon-line · tick 23"))
            assertTrue(notes.contains("${entrance.title} · m4a · ${legacyAudio.uri}"))
            assertFalse(notes.contains(exit.title))
            assertFalse(notes.contains(plate.uri.toString()))
        }

    fun testUnreceiptedAudioReferenceRemainsVisibleWhenItCannotBeOpenedAsALocalStream() =
        withEvidenceWindow { window ->
            val audio = reel.copy(uri = URI("urn:sarga:media:arrival-audio"), receiptId = null)
            val (board, selected) = withMedia(audio)
            interact { controls.open(board, selected, chooseMedia = true) }
            val note = evidenceText(window, selected.title)
            assertTrue(note.contains("Select a saved sheet or a supported media track."))
            assertTrue(note.contains(audio.uri.toString()))
        }

    fun testCancellationReopeningAnExactSavedFrameBundleDoesNotReplaceEditorialView() =
        withEvidenceWindow { window ->
            interact { controls.open(catalogue, shot, chooseMedia = false) }
            val before = window.contentManager.selectedContent
            val (board, selected) = withMedia(animatic)
            nativeExchange("preview") { body ->
                assertEquals(animatic, decode<MediaRequest>(body).source)
                java.util.concurrent.CompletableFuture.completedFuture(
                    reply(
                        null,
                        phase = aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase.CANCELLED,
                    ),
                )
            }
            val cancelled =
                interact {
                    runCatching { controls.open(board, selected, chooseMedia = true) }.exceptionOrNull()
                }
            assertTrue(cancelled is kotlinx.coroutines.CancellationException)
            assertSame(before, window.contentManager.selectedContent)
        }

    fun testBoardWithOnlyAThumbnailKeepsItAsStaticEvidenceAndNeverOffersAFrameTimeline() =
        withEvidenceWindow { window ->
            val board = catalogue.copy(shots = emptyList(), thumbnail = plate)
            interact { controls.open(board, null, chooseMedia = false) }
            assertEquals(board.title, window.contentManager.selectedContent?.displayName)
            assertTrue(evidenceText(window, board.title).contains("No current playable media was published"))
            val panel = checkNotNull(window.contentManager.selectedContent).component
            val tree =
                checkNotNull(
                    com.intellij.util.ui.UIUtil.findComponentOfType(
                        panel,
                        com.intellij.ui.treeStructure.Tree::class.java,
                    ),
                )
            val root = tree.model.root as javax.swing.tree.DefaultMutableTreeNode
            assertEquals("plate.png", root.firstChild.toString())
        }

    fun testLegacyStoryboardWithNoOptionalMediaStillShowsTheSelectedShotAndWholeBoard() =
        withEvidenceWindow { window ->
            val raw =
                wireJson.toJsonTree(catalogue).asJsonObject.apply {
                    remove("diagnostics")
                    getAsJsonArray("shots").single().asJsonObject.apply {
                        remove("media")
                        remove("resolvedCues")
                    }
                }
            val older = decode<StoryboardView>(raw)
            val selected = older.shots.single()
            interact { controls.open(older, selected, chooseMedia = false) }
            val shotNote = evidenceText(window, selected.title)
            assertTrue(shotNote.contains("Shot · ${selected.id}"))
            assertTrue(shotNote.contains(older.revision))
            assertFalse(shotNote.contains("tick"))
            interact { controls.open(older, null, chooseMedia = false) }
            val boardNote = evidenceText(window, older.title)
            assertTrue(boardNote.contains("No current playable media was published"))
            assertFalse(boardNote.contains("voice-track"))
        }

    fun testSavedFrameBundleWithoutLegacyMetadataKeepsTheOriginalReceiptAndNeverGuessesAPass() =
        withEvidenceWindow { window ->
            val (board, selected) = withMedia(animatic)
            val raw = wireJson.toJsonTree(playable).asJsonObject.apply { remove("metadata") }
            nativeReply("preview", raw) { assertEquals(animatic, decode<MediaRequest>(it).source) }
            interact { controls.open(board, selected, chooseMedia = true) }
            val shown = evidenceText(window, selected.title)
            assertTrue(shown.contains("The saved preview has no verified frame interval."))
            assertTrue(shown.contains(checkNotNull(animatic.receiptId)))
        }

    private fun withMedia(vararg refs: ArtefactRef): Pair<StoryboardView, StoryboardShot> {
        val entry =
            shot.copy(
                media = refs.toList(),
                savedPreviews =
                    refs.map { output ->
                        SavedStoryboardPreview(
                            "arrival",
                            catalogue.revision,
                            "entry-${output.receiptId}",
                            shot.id,
                            listOf(source.uri),
                            StoryboardPreviewContent(output.uri, output.identity, output.receiptId, output.format),
                            "action-r6",
                            profile,
                            "profile-r6",
                            emptyMap(),
                            "render-${output.receiptId}",
                            "current",
                        )
                    },
            )
        return catalogue.copy(shots = listOf(entry)) to entry
    }

    private fun preview(
        source: ArtefactRef,
        result: MediaView,
    ) {
        nativeReply("preview", result) { body ->
            assertEquals(MediaRequest(target, source, null, null, null, null, null), decode<MediaRequest>(body))
        }
    }

    private fun ref(
        name: String,
        format: String,
        id: String? = null,
    ): ArtefactRef = ArtefactRef(root.resolve(name), format, "digest-$name", target, "storyboard", null, id)
}
