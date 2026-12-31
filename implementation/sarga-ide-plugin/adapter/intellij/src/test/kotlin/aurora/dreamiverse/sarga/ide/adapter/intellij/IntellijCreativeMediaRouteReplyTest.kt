package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetView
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
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.VfsUtil
import java.net.URI
import java.nio.file.Files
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

    fun testContextualPreviewOffersOnlyLocalSavedFilesAndKeepsTheExactChoice() =
        withEvidenceWindow { window ->
            val scratch = Files.createTempDirectory("sarga-asset-preview-").toRealPath()
            val first = Files.writeString(scratch.resolve("Arrival.txt"), "Arrival design review\n")
            val second = Files.writeString(scratch.resolve("Departure.txt"), "Departure design review\n")
            val firstFile = checkNotNull(VfsUtil.findFile(first, true))
            val secondFile = checkNotNull(VfsUtil.findFile(second, true))
            val editors = FileEditorManager.getInstance(project)
            val one = media.copy(uri = first.toUri(), format = "text/plain", identity = "arrival-preview")
            val two = media.copy(uri = second.toUri(), format = "text/plain", identity = "departure-preview")
            val nonlocal = media.copy(uri = URI.create("urn:sarga:preview"), identity = "provider-managed")
            val view = AssetView(asset, emptyList(), emptyList(), emptyList(), listOf(one, nonlocal, two), emptyList())
            val choice =
                IntellijActionCandidate(
                    "Preview Beacon",
                    target,
                    null,
                    null,
                    null,
                    null,
                    null,
                    false,
                    null,
                    null,
                    IntellijEvidenceChoice(asset, null, null, null, null, null, null, null, null, null),
                    null,
                    null,
                )
            val before = editors.openFiles.toSet()
            try {
                nativeReply("asset", view) { assertEquals(asset, decode<ArtefactRef>(it)) }
                select("Sarga Asset Previews", DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                    assertEquals(listOf(one, two).map { "${it.format} · ${it.identity} · ${it.uri}" }, labels)
                    labels.last()
                }
                interact { controls.contextual(IntellijCreativeAction.ASSET_PREVIEW, choice) }
                assertEquals(before, editors.openFiles.toSet())
                assertEquals("Sarga Asset Preview", window.contentManager.selectedContent?.displayName)

                nativeReply("asset", view) { assertEquals(asset, decode<ArtefactRef>(it)) }
                select("Sarga Asset Previews") { labels -> labels.single { it.contains(two.identity) } }
                interact { controls.contextual(IntellijCreativeAction.ASSET_PREVIEW, choice) }
                assertEquals(before + secondFile, editors.openFiles.toSet())
                assertEquals("Departure design review\n", editors.selectedTextEditor?.document?.text)

                editors.closeFile(secondFile)
                nativeReply("asset", view.copy(previews = listOf(nonlocal, one)))
                interact { controls.contextual(IntellijCreativeAction.ASSET_PREVIEW, choice) }
                assertEquals(before + firstFile, editors.openFiles.toSet())
            } finally {
                editors.closeFile(firstFile)
                editors.closeFile(secondFile)
                Files.delete(first)
                Files.delete(second)
                Files.delete(scratch)
            }
        }

    fun testReconstructedArtefactKeepsItsOwnSourceAndInputProvenanceWithoutInspectingANonreceipt() =
        withEvidenceWindow { window ->
            selectProject()
            val reconstructed = asset.copy(receiptId = null, uri = URI("urn:sarga:construction:beacon"))
            val current =
                ArtefactView(
                    reconstructed,
                    mapOf("stageId" to "import"),
                    emptyList(),
                    emptyList(),
                    null,
                    false,
                    emptyList(),
                )
            val before = workspace.root.resolve("materials/Beacon.sarga")
            nativeReply("artefacts", Page(listOf(current), null, "saved-r9")) {
                assertEquals(ArtefactQuery(target, null, null, null), decode<ArtefactQuery>(it))
            }
            select("Saved Artefact") { labels ->
                assertEquals(listOf("unreal.asset · import"), labels)
                labels.single()
            }
            nativeReply(
                "artefact",
                current.copy(
                    reconstructed = true,
                    sources = listOf(before),
                    dependencyReceiptIds = listOf("beacon-mesh"),
                    representation = "Generated Beacon metadata",
                ),
            ) { assertEquals(reconstructed, decode<ArtefactRef>(it)) }
            interact { controls.artefact(null) }
            val report = evidenceText(window, "Reconstructed Artefact")
            for (expected in listOf(
                reconstructed.identity,
                "Source · $before",
                "Input receipt · beacon-mesh",
                "Generated Beacon metadata",
            )) {
                assertTrue(report.contains(expected))
            }
        }

    fun testArtefactBrowserCanInspectAReportedNativeReceiptByItsOwnRevision() =
        withEvidenceWindow { window ->
            selectProject()
            val current =
                ArtefactView(
                    asset,
                    mapOf("availability" to "current", "nativeKind" to "Unreal Blueprint"),
                    emptyList(),
                    emptyList(),
                    null,
                    false,
                    emptyList(),
                )
            val other =
                current.copy(
                    ref = asset.copy(uri = workspace.root.resolve("Content/Alternate.uasset"), receiptId = "alternate"),
                )
            nativeReply("artefacts", Page(listOf(other, current), null, "saved-r9")) {
                assertEquals(ArtefactQuery(target, null, null, null), decode<ArtefactQuery>(it))
            }
            select("Saved Artefact") { labels ->
                assertEquals(
                    listOf(
                        "Alternate.uasset · unreal.asset · current · alternate",
                        "Beacon.uasset · unreal.asset · current · beacon-asset",
                    ),
                    labels,
                )
                labels.last()
            }
            nativeReply("artefact", current) { assertEquals(asset, decode<ArtefactRef>(it)) }
            select("Inspect Saved SDK Receipt", DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                assertEquals(listOf("Native inventory", "Preview capabilities"), labels)
                labels.last()
            }
            interact { controls.artefact(null) }
            val report = evidenceText(window, "Unreal Blueprint")
            assertTrue(report.contains(asset.identity))
            assertTrue(report.contains(asset.uri.toString()))
            assertFalse(report.contains(other.ref.uri.toString()))
        }

    fun testArtefactPickerCanCancelBeforeAnySavedProjectionIsReopened() =
        withEvidenceWindow { window ->
            val initial = window.contentManager.selectedContent
            val row =
                ArtefactView(
                    asset,
                    mapOf("availability" to "stale"),
                    emptyList(),
                    emptyList(),
                    null,
                    false,
                    emptyList(),
                )
            selectProject()
            nativeReply("artefacts", Page(listOf(row), null, "saved-r9")) {
                assertEquals(ArtefactQuery(target, null, null, null), decode<ArtefactQuery>(it))
            }
            select("Saved Artefact", DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                assertEquals(listOf("Beacon.uasset · unreal.asset · stale · beacon-asset"), labels)
                labels.single()
            }
            interact { controls.artefact(null) }
            assertSame(initial, window.contentManager.selectedContent)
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
