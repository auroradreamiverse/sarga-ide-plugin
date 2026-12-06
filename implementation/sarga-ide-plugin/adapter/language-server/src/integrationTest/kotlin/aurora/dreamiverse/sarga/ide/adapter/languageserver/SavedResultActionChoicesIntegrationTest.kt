package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CreativeClientApi
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryChannel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryClientApi
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.IdeClients
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaHandoffPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaHandoffSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaHandoffTool
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRenderChoice
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaTimebase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SavedMediaFrame
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Path

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
class SavedResultActionChoicesIntegrationTest {
    @TempDir
    lateinit var sandbox: Path

    @Test
    fun keepsOnlyChannelsForTheSavedReceiptTargetFormatAndVariant() =
        withEditor { editor, target ->
            val build = receipt(target, "Course.zip", "sarga-unreal-package")
            val variant = "desktop"
            val current = view(build, mapOf("variantId" to variant, "availability" to "current"))
            val channel =
                DeliveryChannel(
                    "local-package-review",
                    "local",
                    "Review exported build",
                    target,
                    capabilities,
                    setOf(build.format),
                    actions = listOf("export", "verify"),
                    variantId = variant,
                )
            val mismatches =
                listOf(
                    channel.copy(id = "other-project", target = target.copy(target = "preview")),
                    channel.copy(id = "wrong-format", formats = setOf("sarga-plan-archive")),
                    channel.copy(id = "wrong-variant", variantId = "android"),
                )
            val projection = savedActions(editor, channels = Result.success(mismatches + channel))
            val currentAction = actions(projection, current).getValue("results.delivery")
            val selections = currentAction.candidates.map { it.evidence?.delivery }
            assertEquals(channel.actions.map { DeliveryRequest(target, channel.id, listOf(build), it) }, selections)
            assertTrue(currentAction.candidates.all { it.diagnostic == null })

            val stale = current.copy(metadata = current.metadata + ("availability" to "stale"))
            val staleAction = actions(projection, stale).getValue("results.delivery")
            assertEquals("actions.prerequisite", staleAction.diagnostic?.code)
            assertEquals(selections, staleAction.candidates.map { it.evidence?.delivery })
            val missingAction =
                savedActions(editor, channels = Result.success(listOf(channel.copy(actions = emptyList()))))
            assertEquals(
                "actions.prerequisite",
                actions(missingAction, current).getValue("results.delivery").diagnostic?.code,
            )

            val rejected =
                workspaceFailure("DELIVERY_CHANNEL_UNAVAILABLE", "The local review destination is unavailable.")
            val disabled = savedActions(editor, channels = rejected)
            val blocked = actions(disabled, current).getValue("results.delivery")
            assertEquals(rejected.diagnostics.single(), blocked.diagnostic)
            assertTrue(blocked.candidates.isEmpty())
            assertNull(actions(projection, current.copy(ref = build.copy(receiptId = null)))["results.delivery"])
            val remote = build.copy(uri = URI("sarga://packages/course"))
            assertNull(actions(projection, current.copy(ref = remote))["results.delivery"])
        }

    @Test
    fun bindsHandoffAndRenderChoicesToTheExactSavedSource() =
        withEditor { editor, target ->
            val bundle = receipt(target, "arrival-frames", "sarga.blender.rendered-frame-files")
            val png = receipt(target, "arrival-0008.png", "png")
            val frame = SavedMediaFrame("main", "sarga.blender.render-tool", 8, "main")
            val selection = MediaHandoffSelection(bundle, frame)
            val tool = MediaHandoffTool("preview", "png-review", "tool-revision")
            val review = MediaReview("native-plan", "native-plan-revision")
            val preview =
                MediaView(bundle, png.uri, "image", capabilities, null, null, emptyList(), emptyList(), preview = png)
            val handoff = MediaHandoffPlan(selection, "png", listOf(tool), emptyList(), review)
            val previewClient =
                savedActions(editor, preview = Result.success(preview), handoff = Result.success(handoff))
            val choices = actions(previewClient, view(bundle), frame)
            val shown =
                choices
                    .getValue("results.preview")
                    .candidates
                    .single()
                    .evidence
            assertEquals(frame, shown?.media?.savedFrame)
            assertEquals(png, shown?.mediaView?.preview)
            val open =
                choices
                    .getValue("results.open-native")
                    .candidates
                    .single()
                    .evidence
            assertEquals(tool, open?.nativeTool)
            assertEquals(selection, open?.nativeMedia)
            assertNull(choices["results.render"])

            val noReview =
                savedActions(
                    editor,
                    preview = Result.success(preview),
                    handoff = Result.success(handoff.copy(review = null)),
                )
            assertEquals(
                "actions.prerequisite",
                actions(noReview, view(bundle), frame).getValue("results.open-native").diagnostic?.code,
            )
            val missing = workspaceFailure("MEDIA_FORMAT_UNAVAILABLE", "The selected frame has no native application.")
            val unsupported = savedActions(editor, preview = Result.success(preview), handoff = missing)
            assertNull(actions(unsupported, view(bundle), frame)["results.open-native"])
            val absentFrame = actions(savedActions(editor, preview = missing), view(bundle), frame)
            assertEquals(missing.diagnostics.single(), absentFrame.getValue("results.preview").diagnostic)

            val scene = receipt(target, "arrival.blend", "sarga.blender.native-asset-bundle")
            val nativeScene = view(scene, mapOf("workflowGraphRevision" to "arrival-graph"))
            val clock = MediaTimebase("arrival-clock", "frames", 1, 24)
            val options =
                MediaRenderChoice(
                    "main-render",
                    "option-revision",
                    "arrival-graph",
                    "scene-input",
                    "beauty",
                    "main",
                    listOf("beauty"),
                    frame.profile,
                    "render-profile-revision",
                    clock,
                    listOf(MediaRange("frames", 0, 25)),
                    listOf("png"),
                    emptyList(),
                    review,
                )
            val emptyRange = options.copy(id = "empty-pass", product = null, ranges = emptyList())
            val render = savedActions(editor, options = Result.success(listOf(options, emptyRange)))
            val offered = actions(render, nativeScene).getValue("results.render").candidates
            assertEquals(options.copy(review = null), offered[0].evidence?.media?.renderChoice)
            assertNull(offered[0].evidence?.media?.grant)
            assertEquals("actions.prerequisite", offered[1].diagnostic?.code)
            assertEquals("beauty · ${frame.profile}", offered[1].label)
        }

    private fun savedActions(
        editor: IdeClients,
        preview: Result<MediaView> = workspaceFailure("MEDIA_FORMAT_UNAVAILABLE", "This receipt has no media."),
        handoff: Result<MediaHandoffPlan> =
            workspaceFailure("MEDIA_FORMAT_UNAVAILABLE", "No tool supports this receipt."),
        options: Result<List<MediaRenderChoice>> = Result.success(emptyList()),
        channels: Result<List<DeliveryChannel>> = Result.success(emptyList()),
    ): IdeClients {
        // Replay optional provider choices without opening a native tool or submitting a delivery.
        val media =
            object : CreativeClientApi by editor.creative {
                override fun preview(request: MediaRequest): Result<MediaView> = preview

                override fun renderOptions(request: MediaRequest): Result<List<MediaRenderChoice>> = options

                override fun mediaHandoff(selection: MediaHandoffSelection): Result<MediaHandoffPlan> = handoff
            }
        val delivery =
            object : DeliveryClientApi by editor.delivery {
                override fun channels(target: TargetRef): Result<List<DeliveryChannel>> = channels
            }
        return editor.copy(creative = media, delivery = delivery)
    }

    private fun actions(
        editor: IdeClients,
        receipt: ArtefactView,
        frame: SavedMediaFrame? = null,
    ): Map<String, ContextualAction> {
        val candidate =
            ContextualActionCandidate(
                "Course result",
                receipt.ref.target,
                evidence = ContextualEvidenceChoice(receipt.ref),
            )
        return SavedResultActionChoices().resolve(editor, receipt, frame, candidate).associateBy(ContextualAction::id)
    }

    private fun view(
        ref: ArtefactRef,
        metadata: Map<String, String> = emptyMap(),
    ) = ArtefactView(ref, metadata, emptyList(), emptyList(), null, false, emptyList())

    private fun receipt(
        target: TargetRef,
        name: String,
        format: String,
    ) = ArtefactRef(
        target.workspace.root.resolve(name),
        format,
        "$name-digest",
        target,
        "course-build",
        null,
        "$name-receipt",
    )

    private fun withEditor(check: (IdeClients, TargetRef) -> Unit) {
        val project = scaffoldAuthoringProject(sandbox).toRealPath()
        SargaClientComposition().use { clients ->
            val snapshot = checkNotNull(clients.project.open(project.toUri()).value())
            val grant = ActionGrant(snapshot.workspace, "gradle.import", true, "", "Review the studio model")
            val prepared =
                clients.project.refresh(snapshot.workspace, grant).events().use { events ->
                    val terminal = checkNotNull(events.toList().last().terminal)
                    checkNotNull(
                        terminal.value(),
                    ) { (terminal as Result.Failure).diagnostics.joinToString { it.message } }
                }
            val target = prepared.targets.single { it.ref.target == "main" }.ref
            val editor = checkNotNull(clients.bindClients(target).value())
            check(editor, target)
        }
    }

    private companion object {
        val capabilities = CapabilitySet(emptySet(), emptyMap(), "course-review")
    }
}
