package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildReceiptEvidence
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.openapi.components.service
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.future.future
import java.awt.Component
import java.awt.Container
import java.awt.image.BufferedImage
import java.net.URI
import java.nio.file.Files
import javax.imageio.ImageIO
import javax.swing.JButton
import javax.swing.JMenuItem
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.TreePath

class IntellijReceiptPresentationTest : BasePlatformTestCase() {
    private val source = URI("file:///course/src/main/sarga/Beacon.sarga")
    private val asset = URI("file:///course/Content/Props/Beacon/Beacon.uasset")
    private val build =
        BuildReceiptEvidence("import", "unreal-editor", 1, listOf(source), listOf("blender-source"), false)
    private val workspace = WorkspaceRef("course", URI("file:///course/"), 3)
    private val target = TargetRef(workspace, ":course", "editor", "sarga-1", "graph-1", SourceDialect.KOTLIN)
    private val result =
        ArtefactRef(
            asset,
            "unreal.native.asset",
            "sha256-beacon",
            target,
            "Beacon",
            null,
            "import-1",
            "native-import",
            buildEvidence = build,
        )

    fun testReceiptPanelGroupsExactResultsAndSendsOnlyTheSelectedReceiptToActions() {
        val current = view(result, mapOf("pipelineRef" to "Course Props", "availability" to "current"))
        val old =
            view(
                result.copy(receiptId = "import-0"),
                mapOf(
                    "pipelineRef" to "Course Props",
                    "availability" to "stale",
                ),
            )
        val actions = mutableListOf<Pair<IntellijResultCommand, ArtefactView>>()
        var logs = 0
        val panel =
            IntellijResultsPanel(
                listOf(current, old, current),
                listOf("Selected Course role"),
                { logs++ },
            ) { command, row ->
                actions += command to row
            }
        val tree = checkNotNull(UIUtil.findComponentOfType(panel, Tree::class.java))
        val detail = checkNotNull(UIUtil.findComponentOfType(panel, JBTextArea::class.java))
        val group = (tree.model.root as DefaultMutableTreeNode).firstChild as DefaultMutableTreeNode
        assertEquals(":course · editor · Course Props · import", group.toString())
        assertEquals(listOf("current", "stale"), group.children().toList().map(Any::toString))
        assertEquals(1, (group.firstChild as DefaultMutableTreeNode).childCount)
        assertTrue(detail.text.contains("Receipt · import-1"))
        assertTrue(detail.text.contains("Stage · import"))
        assertFalse(detail.isEditable)

        tree.selectionPath = TreePath((group.lastChild as DefaultMutableTreeNode).firstLeaf.path)
        assertTrue(detail.text.contains("Receipt · import-0"))
        button(panel, "Result Actions…").doClick(0)
        button(panel, "Open Result").doClick(0)
        button(panel, "Compare…").doClick(0)
        button(panel, "View Run Logs").doClick(0)
        assertEquals(IntellijResultCommand.entries.map { it to old }.toSet(), actions.toSet())
        assertEquals(1, logs)

        tree.selectionPath = TreePath(group.path)
        assertEquals("Selected Course role\n\nSelect a saved result.", detail.text)
        assertTrue(IntellijResultCommand.entries.none { button(panel, it.label).isEnabled })
    }

    fun testSavedMapMenuOnlyRunsAnActionForItsExactReceipt() {
        val scope = IntellijActionScope(result.target?.workspace, null, null, result.target?.module, result.target)
        val offer =
            IntellijContextualAction(
                "results.open-unreal",
                "Open in Unreal Editor",
                emptyList(),
                Diagnostic("TOOL_REQUIRED", "error", "Readmit the Unreal profile.", null, null, null),
            )
        val called = mutableListOf<String>()
        val unavailable = artefactContextMenu(IntellijActionContext(scope, listOf(offer)), result) { called += it }
        val tool = unavailable.components.single() as JMenuItem
        assertEquals("Open in Unreal Editor", tool.text)
        assertFalse(tool.isEnabled)
        assertTrue(tool.toolTipText.contains("Readmit the Unreal profile."))
        tool.doClick()
        assertTrue(called.isEmpty())
        val foreign = result.copy(identity = "changed-map")

        fun candidate(ref: ArtefactRef): IntellijActionCandidate =
            decode(wireJson.toJsonTree(mapOf("label" to "Course map", "evidence" to mapOf("ref" to ref))))

        val denied = offer.copy(diagnostic = null, candidates = listOf(candidate(foreign)))
        val unknown = artefactContextMenu(IntellijActionContext(scope, listOf(denied)), result) { called += it }
        assertEquals(0, unknown.componentCount)
        val admitted = denied.copy(candidates = listOf(candidate(result)))
        val menu = artefactContextMenu(IntellijActionContext(scope, listOf(admitted)), result) { called += it }
        (menu.components.single() as JMenuItem).doClick()
        assertEquals(listOf("results.open-unreal"), called)
    }

    fun testReceiptPanelKeepsMissingProducerAndAvailabilityExplicitAndPreservesEmptyNotes() {
        val empty =
            IntellijResultsPanel(emptyList(), listOf("Sarga returned no results")) { _, _ ->
                fail("An empty result must never dispatch a command")
            }
        val text = checkNotNull(UIUtil.findComponentOfType(empty, JBTextArea::class.java))
        assertEquals("Sarga returned no results", text.text)
        assertTrue(IntellijResultCommand.entries.none { button(empty, it.label).isEnabled })

        val unknown =
            view(result.copy(target = null, producer = null, buildEvidence = null, receiptId = null), emptyMap())
        val panel = IntellijResultsPanel(listOf(unknown), emptyList()) { _, _ -> }
        val tree = checkNotNull(UIUtil.findComponentOfType(panel, Tree::class.java))
        val group = (tree.model.root as DefaultMutableTreeNode).firstChild as DefaultMutableTreeNode
        assertEquals("Producer unreported", group.toString())
        assertEquals("Availability unreported", group.firstChild.toString())
        assertEquals("Beacon.uasset · sha256-beacon", group.firstLeaf.toString())
    }

    fun testReceiptDetailsDeduplicateExactInputsAndExposeTheOperationsAndNativeStage() {
        val view =
            view(result, emptyMap()).copy(
                representation = "Native Unreal package",
                sources = listOf(source, URI("file:///course/Source/Beacon.cpp")),
                dependencyReceiptIds = listOf("blender-source", "materials"),
            )
        val description = IntellijEvidenceViews.describeReceipt(view)

        assertEquals(1, description.lineSequence().count { it == "Source · $source" })
        assertEquals(1, description.lineSequence().count { it == "Input receipt · blender-source" })
        assertTrue(description.contains("Input receipt · materials"))
        assertTrue(description.contains("Operation · native-import"))
        assertTrue(description.contains("Toolchain · unreal-editor"))
        assertTrue(description.contains("Native Unreal package"))
    }

    fun testStoryboardImageChecksDigestFormatAndDimensionsBeforeShowingCover() {
        val file = Files.createTempFile("arrival-cover-", ".png")
        val scope = CoroutineScope(Dispatchers.Default)
        val evidence = project.service<IntellijEvidenceViews>()
        try {
            ImageIO.write(BufferedImage(680, 380, BufferedImage.TYPE_INT_ARGB), "png", file.toFile())
            val cover = result.copy(uri = file.toUri(), format = "image/PNG", identity = storyboardFileDigest(file))
            val thumbnail =
                checkNotNull(PlatformTestUtil.waitForFuture(scope.future { evidence.storyboardImage(cover) }, 15_000))
            assertEquals(340, thumbnail.iconWidth)
            assertEquals(190, thumbnail.iconHeight)
            val full =
                checkNotNull(
                    PlatformTestUtil.waitForFuture(
                        scope.future { evidence.storyboardImage(cover, thumbnail = false) },
                        15_000,
                    ),
                )
            assertEquals(680, full.iconWidth)
            assertEquals(380, full.iconHeight)
            assertNull(
                PlatformTestUtil.waitForFuture(
                    scope.future {
                        evidence.storyboardImage(cover.copy(format = "mp4"))
                    },
                    15_000,
                ),
            )
            assertNull(
                PlatformTestUtil.waitForFuture(
                    scope.future {
                        evidence.storyboardImage(
                            cover.copy(uri = URI("https://example.invalid/arrival.png")),
                        )
                    },
                    15_000,
                ),
            )

            Files.writeString(file, "tampered preview")
            assertNull(PlatformTestUtil.waitForFuture(scope.future { evidence.storyboardImage(cover) }, 15_000))
            val badImage = cover.copy(identity = storyboardFileDigest(file))
            assertNull(PlatformTestUtil.waitForFuture(scope.future { evidence.storyboardImage(badImage) }, 15_000))
            Files.delete(file)
            assertNull(PlatformTestUtil.waitForFuture(scope.future { evidence.storyboardImage(cover) }, 15_000))
        } finally {
            scope.cancel()
            Files.deleteIfExists(file)
        }
    }

    private fun view(
        ref: ArtefactRef,
        metadata: Map<String, String>,
    ): ArtefactView = ArtefactView(ref, metadata, emptyList(), emptyList(), null, false, emptyList())

    private fun button(
        panel: Container,
        title: String,
    ): JButton = descendants(panel).filterIsInstance<JButton>().single { it.text == title }

    private fun descendants(component: Component): Sequence<Component> =
        sequence {
            yield(component)
            if (component is Container) for (child in component.components) yieldAll(descendants(child))
        }
}
