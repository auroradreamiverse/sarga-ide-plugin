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
            val prerequisite = rejected.diagnostics.single()
            val warning = prerequisite.copy(severity = "warning")
            val unrestricted = channel.copy(variantId = null, prerequisites = listOf(warning))
            val allowed = savedActions(editor, channels = Result.success(listOf(unrestricted)))
            val offered = actions(allowed, current).getValue("results.delivery")
            assertTrue(offered.candidates.all { it.diagnostic == null })
            assertEquals(selections, offered.candidates.map { it.evidence?.delivery })
            val restricted = unrestricted.copy(prerequisites = listOf(warning, prerequisite))
            val denied = savedActions(editor, channels = Result.success(listOf(restricted)))
            val deniedChoices = actions(denied, current).getValue("results.delivery")
            assertEquals(prerequisite, deniedChoices.diagnostic)
            assertTrue(deniedChoices.candidates.all { it.diagnostic == prerequisite })
            val noVariant = current.copy(metadata = mapOf("availability" to "current"))
            assertNull(actions(allowed, noVariant)["results.delivery"])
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

    @Test
    fun keepsTimelineAndVariantChoicesBoundToAPlayableSavedReceipt() =
        withEditor { editor, target ->
            val bundle = receipt(target, "arrival-frames", "sarga.blender.rendered-frame-files")
            val image = receipt(target, "arrival-0008.png", "png")
            val interval = MediaRange("frames", 8, 24)
            val timeline =
                MediaView(
                    bundle,
                    null,
                    "frames",
                    capabilities,
                    null,
                    null,
                    emptyList(),
                    emptyList(),
                    timebase = MediaTimebase("arrival-clock", "frames", 1, 24),
                    availableRanges = listOf(interval),
                )
            val byteOnly = timeline.copy(availableRanges = emptyList(), variants = listOf(image))
            val variantsOnly = actions(savedActions(editor, preview = Result.success(byteOnly)), view(bundle))
            val choice =
                variantsOnly
                    .getValue("results.preview")
                    .candidates
                    .single()
                    .evidence
            assertEquals(listOf(image), choice?.mediaView?.variants)
            assertNull(variantsOnly["results.open-native"])

            val withVariant = timeline.copy(variants = listOf(image))
            val nativeTimeline = actions(savedActions(editor, preview = Result.success(withVariant)), view(bundle))
            val selection =
                nativeTimeline
                    .getValue("results.open-native")
                    .candidates
                    .single()
                    .evidence
            assertEquals(MediaHandoffSelection(image, null), selection?.nativeMedia)
            val unrelated = receipt(target, "arrival-0009.png", "png")
            val ambiguous = timeline.copy(variants = listOf(image, unrelated))
            val bundleChoice = actions(savedActions(editor, preview = Result.success(ambiguous)), view(bundle))
            val fallback =
                bundleChoice
                    .getValue("results.open-native")
                    .candidates
                    .single()
                    .evidence
            assertEquals(MediaHandoffSelection(bundle, null), fallback?.nativeMedia)

            val untimed = timeline.copy(timebase = null)
            assertNull(
                actions(savedActions(editor, preview = Result.success(untimed)), view(bundle))["results.open-native"],
            )
            val transient = timeline.copy(variants = listOf(image.copy(receiptId = null)))
            val transientChoices = actions(savedActions(editor, preview = Result.success(transient)), view(bundle))
            assertTrue("results.preview" in transientChoices)
            assertNull(transientChoices["results.open-native"])
        }

    @Test
    fun keepsAnExactSavedFrameUnavailableWhenTheProviderHasNoPlayableResult() =
        withEditor { editor, target ->
            val bundle = receipt(target, "arrival-frames", "sarga.blender.rendered-frame-files")
            val frame = SavedMediaFrame("main", "sarga.blender.render-tool", 8, "main")
            val metadataOnly = MediaView(bundle, null, "frames", capabilities, null, null, emptyList(), emptyList())
            // A provider can return an empty projection or lose its error payload across the tool boundary.
            for (preview in listOf(Result.success(metadataOnly), Result.failure(emptyList()))) {
                val checked = actions(savedActions(editor, preview = preview), view(bundle), frame)
                val choice = checked.getValue("results.preview")
                assertEquals("actions.prerequisite", choice.diagnostic?.code)
                assertTrue(choice.candidates.isEmpty())
                assertNull(checked["results.open-native"])
                assertNull(checked["results.render"])
            }
        }

    @Test
    fun preservesRenderPrerequisitesAndOmitsUnpublishedChoices() =
        withEditor { editor, target ->
            val scene = receipt(target, "arrival.blend", "sarga.blender.native-asset-bundle")
            val graph = mapOf("workflowGraphRevision" to "arrival-graph")
            val retained = view(scene, graph)
            val prerequisite =
                workspaceFailure("TOOL_PROFILE_REQUIRED", "Install the reviewed render profile.").diagnostics.single()
            val render =
                MediaRenderChoice(
                    "main-render",
                    "option-revision",
                    "arrival-graph",
                    "scene-input",
                    "beauty",
                    "main",
                    listOf("beauty"),
                    "sarga.blender.render-tool",
                    "render-profile-revision",
                    MediaTimebase("arrival-clock", "frames", 1, 24),
                    listOf(MediaRange("frames", 0, 25)),
                    listOf("png"),
                    listOf(prerequisite),
                    MediaReview("native-plan", "native-plan-revision"),
                )
            val blocked =
                actions(savedActions(editor, options = Result.success(listOf(render))), retained)
                    .getValue("results.render")
            val offered = blocked.candidates.single()
            assertEquals(prerequisite, blocked.diagnostic)
            assertEquals(render.copy(review = null), offered.evidence?.media?.renderChoice)
            assertNull(offered.evidence?.media?.grant)

            for (options in listOf(Result.success(emptyList<MediaRenderChoice>()), Result.failure(emptyList()))) {
                val unavailable = actions(savedActions(editor, options = options), retained)
                assertNull(unavailable["results.render"])
            }
            val available = savedActions(editor, options = Result.success(listOf(render)))
            assertNull(actions(available, view(scene.copy(receiptId = null), graph))["results.render"])
            assertNull(actions(available, view(scene))["results.render"])
        }

    @Test
    fun showsProviderPrerequisitesForSavedNativeHandoffAndRenderWithoutGrantingThem() =
        withEditor { editor, target ->
            val bundle = receipt(target, "arrival-frames", "sarga.blender.rendered-frame-files")
            val png = receipt(target, "arrival-0008.png", "png")
            val frame = SavedMediaFrame("main", "sarga.blender.render-tool", 8, "main")
            val preview =
                MediaView(bundle, png.uri, "image", capabilities, null, null, emptyList(), emptyList(), preview = png)
            val selection = MediaHandoffSelection(bundle, frame)
            val tool = MediaHandoffTool("preview", "png-review", "tool-revision")
            val other = MediaHandoffTool("blender", "native-preview", "blender-tool-revision")
            val review = MediaReview("native-plan", "native-plan-revision")
            val ambiguous = MediaHandoffPlan(selection, "png", listOf(tool, other), emptyList(), review)
            val unavailable = workspaceFailure("TOOL_PROFILE_REQUIRED", "Install an admitted preview tool.")
            val problem = unavailable.diagnostics.single()
            val unsupportedPreview = preview.copy(resource = null, preview = null, diagnostics = listOf(problem))
            val withoutPreview =
                actions(savedActions(editor, preview = Result.success(unsupportedPreview)), view(bundle), frame)
            assertEquals(problem, withoutPreview.getValue("results.preview").diagnostic)
            assertTrue(withoutPreview.getValue("results.preview").candidates.isEmpty())

            val ambiguousChoice =
                savedActions(editor, preview = Result.success(preview), handoff = Result.success(ambiguous))
            val unavailableChoice = actions(ambiguousChoice, view(bundle), frame).getValue("results.open-native")
            assertEquals("actions.prerequisite", unavailableChoice.diagnostic?.code)
            assertNull(
                unavailableChoice.candidates
                    .single()
                    .evidence
                    ?.nativeTool,
            )
            val withProblem = ambiguous.copy(tools = listOf(tool), prerequisites = listOf(problem))
            val prerequisite =
                savedActions(editor, preview = Result.success(preview), handoff = Result.success(withProblem))
            val native = actions(prerequisite, view(bundle), frame).getValue("results.open-native")
            assertEquals(problem, native.diagnostic)
            assertEquals(
                tool,
                native.candidates
                    .single()
                    .evidence
                    ?.nativeTool,
            )
            val rejected = savedActions(editor, preview = Result.success(preview), handoff = unavailable)
            assertEquals(problem, actions(rejected, view(bundle), frame).getValue("results.open-native").diagnostic)

            val scene = receipt(target, "arrival.blend", "sarga.blender.native-asset-bundle")
            val saved = view(scene, mapOf("workflowGraphRevision" to "arrival-graph"))
            val disabled = actions(savedActions(editor, options = unavailable), saved).getValue("results.render")
            assertTrue(disabled.candidates.isEmpty())
            assertEquals(problem, disabled.diagnostic)

            val sceneSelection = MediaHandoffSelection(scene)
            val scenePlan = ambiguous.copy(selection = sceneSelection, format = "blend", tools = listOf(other))
            val sceneEditor = savedActions(editor, handoff = Result.success(scenePlan))
            val selected = ContextualActionCandidate("Studio", target, evidence = ContextualEvidenceChoice(scene))
            val open = checkNotNull(SavedResultActionChoices().blenderScene(sceneEditor.creative, saved, selected))
            assertEquals("Open in Blender", open.label)
            val nativeEvidence = open.candidates.single().evidence
            assertEquals(sceneSelection, nativeEvidence?.nativeMedia)
            assertEquals(other, nativeEvidence?.nativeTool)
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
