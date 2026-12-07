package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaHandoffPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaHandoffSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaHandoffTool
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRenderChoice
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import java.net.URI
import java.nio.file.Path

internal class IntellijCreativeMediaRouteReplyTest : IntellijNativeReplyTestCase() {
    private val controls get() = project.service<IntellijCreativeViews>()
    private val workspace = WorkspaceRef("course", URI("file:///course/"), 9)
    private val target = TargetRef(workspace, ":course", "storyboard", "sdk", "graph-r9", SourceDialect.KOTLIN)
    private val capabilities = CapabilitySet(emptySet(), emptyMap(), "registered")
    private val media =
        ArtefactRef(
            workspace.root.resolve("review/Arrival.png"),
            "image/png",
            "arrival-image",
            target,
            null,
            null,
            receiptId = "arrival-preview",
        )
    private val scene =
        media.copy(
            uri = workspace.root.resolve("Arrival.blend"),
            format = "sarga.blender.workspace-blend",
            receiptId = "arrival-scene",
            identity = "scene-r9",
        )
    private val asset =
        media.copy(
            uri = workspace.root.resolve("Content/Beacon.uasset"),
            format = "unreal.asset",
            receiptId = "beacon-asset",
            identity = "beacon-r9",
        )
    private val trouble =
        Diagnostic("MEDIA_TOOL_UNREACHABLE", "error", "Restore the reviewed tool profile.", null, null, null)

    fun testProjectMediaPreviewReopensTheExactAvailableOutputAfterSelectingItsScope() =
        withEvidenceWindow { window ->
            selectProject()
            choose("Sarga Media Source", media)
            val requested = MediaRequest(target, media, null, null, null, null, null)
            val view =
                MediaView(
                    media,
                    null,
                    "image/png",
                    capabilities,
                    null,
                    null,
                    emptyList(),
                    emptyList(),
                    metadata = mapOf("product" to "arrival cover"),
                )
            nativeReply("preview", view) { assertEquals(requested, decode<MediaRequest>(it)) }
            interact { controls.media(null, render = false) }
            val text = evidenceText(window, "Sarga Media")
            assertTrue(text.contains(media.identity))
            assertTrue(text.contains("arrival cover"))
        }

    fun testProjectRenderRequiresAnAdvertisedProductBeforeItCanStartAnything() {
        selectProject()
        choose("Sarga Media Source", scene)
        nativeReply("renderOptions", emptyList<MediaRenderChoice>()) {
            assertEquals(MediaRequest(target, scene, null, null, null, null, null), decode<MediaRequest>(it))
        }
        val error = interact { runCatching { controls.media(null, render = true) }.exceptionOrNull() }
        assertEquals("The selected source has no declared render products.", error?.message)
    }

    fun testProjectMediaActionsRespectDismissalBeforeResolvingAnyProviderSelection() {
        for (render in listOf(false, true)) {
            selectProject()
            choose("Sarga Media Source", media, exit = DialogWrapper.CANCEL_EXIT_CODE)
            interact { controls.media(null, render) }
        }
        selectProject()
        choose("Sarga Native Tool Output", asset, exit = DialogWrapper.CANCEL_EXIT_CODE)
        interact { controls.openNative(null) }
        selectProject()
        choose("Sarga Native Tool Output", asset)
        select("Sarga Native Tool", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
            assertEquals(listOf("Asset", "Media"), labels)
            "Asset"
        }
        interact { controls.openNative(null) }
    }

    fun testNativeAssetReviewUsesItsOwnUriReceiptAndGraphBeforeUserApproval() {
        selectProject()
        choose("Sarga Native Tool Output", asset)
        select("Sarga Native Tool") { "Asset" }
        val failure =
            withReview({ note ->
                assertEquals(
                    "Open ${asset.uri} in its configured native tool?\n${asset.receiptId} · ${asset.identity}",
                    note,
                )
                Messages.YES
            }) {
                nativeReject("openNative", trouble) {
                    val request = decode<Confirmed<ArtefactRef>>(it)
                    assertEquals(asset, request.selection)
                    assertEquals("asset.open-native", request.grant.action)
                    assertEquals(target.graphFingerprint, request.grant.selectionFingerprint)
                }
                interact { runCatching { controls.openNative(null) }.exceptionOrNull()?.message }
            }
        assertEquals(trouble.description(), failure)
    }

    fun testNativeMediaReviewUsesTheSdkQualifiedToolAndCanDeclineWithoutOpeningACreativeApp() {
        selectProject()
        choose("Sarga Native Tool Output", scene)
        select("Sarga Native Tool") { "Media" }
        val selected = MediaHandoffSelection(scene, null)
        val tool = MediaHandoffTool("Blender", "desktop-blender", "tool-r9")
        val plan =
            MediaHandoffPlan(selected, scene.format, listOf(tool), emptyList(), MediaReview("native-open", "review-r9"))
        nativeReply("mediaHandoff", plan) { assertEquals(selected, decode<MediaHandoffSelection>(it)) }
        withReview({ note ->
            assertTrue(note.contains(scene.uri.toString()))
            assertTrue(note.contains("Blender (desktop-blender)"))
            Messages.NO
        }) { interact { controls.openNative(null) } }
    }

    fun testStartupTargetSelectionCanBeDismissedBeforeTheCreativeWorkflowsReadSavedEvidence() {
        for (perform in listOf<suspend () -> Unit>(
            { controls.media(null, render = false) },
            { controls.media(null, render = true) },
            { controls.openNative(null) },
            { controls.asset(null, convert = true) },
            { controls.pipeline(null, run = true) },
            { controls.storyboard(null, run = false) },
            { controls.artefact(null) },
        )) {
            selectProject(active = false)
            select("Sarga Target", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                assertEquals(listOf("${target.module} · ${target.target} · ${target.sdk}"), labels)
                labels.single()
            }
            interact { perform() }
        }
    }

    private fun selectProject(active: Boolean = true) {
        val model = TargetModel(target, listOf(workspace.root), emptyList(), emptyList(), emptyList(), capabilities)
        val snapshot = ProjectSnapshot(workspace, target.dialect, listOf(model), target.takeIf { active }, emptyList())
        nativeRead("openProject", snapshot) {
            assertEquals(OpenProject(Path.of(checkNotNull(project.basePath)).toUri()), decode<OpenProject>(it))
        }
    }

    private fun choose(
        title: String,
        ref: ArtefactRef,
        exit: Int = DialogWrapper.OK_EXIT_CODE,
    ) {
        val current = ArtefactView(ref, emptyMap(), emptyList(), emptyList(), null, false, emptyList())
        val stale = current.copy(ref = ref.copy(identity = "superseded"), metadata = mapOf("availability" to "stale"))
        nativeReply("artefacts", Page(listOf(stale, current), null, "saved-r9")) {
            assertEquals(ArtefactQuery(target, null, null, null), decode<ArtefactQuery>(it))
        }
        select(title, exit = exit) { labels ->
            assertEquals(listOf("${ref.format} · ${ref.identity} · ${ref.uri}"), labels)
            labels.single()
        }
    }
}
