package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineEntry
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import java.net.URI

internal class IntellijInventoryPageReplyTest : IntellijNativeReplyTestCase() {
    private val reader get() = IntellijProjectInventory(requests, IntellijRunDebugViews(project))
    private val workspace = WorkspaceRef("course", URI("file:///course/"), 9)
    private val target = TargetRef(workspace, ":course", "course", "sdk", "graph-r9", SourceDialect.KOTLIN)
    private val pipeline =
        PipelineEntry(
            ":course",
            "Course Artefacts",
            "1",
            "project",
            true,
            ref("course.yaml", "pipeline"),
            "pipeline-r9",
        )
    private val board =
        StoryboardView(ref("Arrival.sarga", "storyboard-source"), "Arrival", "arrival-r9", emptyList(), emptyList())

    fun testPipelineInventoryUsesExactSdkRegistrationAndSupportsMultiplePages() {
        val alternate = pipeline.copy(id = ":course:captions", name = "Course Captions", ref = null, runnable = false)
        page("listedPipelines", listOf(pipeline), null, "captions")
        page("listedPipelines", listOf(alternate), "captions", null)
        assertEquals(
            listOf(
                IntellijInventoryEntry(pipeline.name, pipeline.id, IntellijInventorySelection.Pipeline(pipeline)),
                IntellijInventoryEntry(alternate.name, alternate.id, IntellijInventorySelection.Pipeline(alternate)),
            ),
            entries(IntellijInventorySection.PIPELINES),
        )
    }

    fun testStoryboardInventoryReopensExactBoardsAndPreservesReportedMediaKinds() {
        val departure = board.copy(title = "Departure", board = ref("Departure.json", "storyboard-manifest"))
        page("storyboards", listOf(board), null, "next")
        page("storyboards", listOf(departure), "next", null)
        assertEquals(
            listOf(board, departure).map {
                IntellijInventoryEntry(it.title, it.board.format, IntellijInventorySelection.Storyboard(it.board))
            },
            entries(IntellijInventorySection.STORYBOARDS),
        )
    }

    fun testCancelledOrInconsistentCataloguePagesDoNotExposeMixedResults() {
        for ((method, section, row) in listOf(
            Triple("listedPipelines", IntellijInventorySection.PIPELINES, pipeline),
            Triple("storyboards", IntellijInventorySection.STORYBOARDS, board),
        )) {
            page(method, listOf(row), null, "later")
            page(method, emptyList<Any>(), "later", null, revision = "inventory-r10")
            assertEquals(
                "The Sarga catalogue changed. Open the selection again.",
                interact { runCatching { reader.entries(section, target) }.exceptionOrNull()?.message },
            )
            page(method, listOf(row), null, "later")
            page(method, emptyList<Any>(), "later", "later")
            assertEquals(
                "The Sarga provider repeated a catalogue cursor.",
                interact { runCatching { reader.entries(section, target) }.exceptionOrNull()?.message },
            )
        }
    }

    fun testAssetInventoryUsesSdkNameThenPathThenExactFormatForNonPathReceipts() {
        val authored = ref("mesh/beacon.fbx", "fbx")
        val packaged = ref("parts/Beacon/", "unreal.asset")
        val noPath = authored.copy(uri = URI("sarga:retained-shader"), format = "material.graph")
        val root = authored.copy(uri = URI("file:///"), format = "catalogue")
        val sources =
            listOf(
                asset(authored, mapOf("name" to "Beacon mesh", "availability" to "current")),
                asset(packaged),
                asset(noPath, mapOf("availability" to "unavailable")),
                asset(root),
            )
        nativeReply("assets", Page(sources, null, "inventory-r9")) {
            assertEquals(AssetQuery(target, null, null, null, null), decode<AssetQuery>(it))
        }
        assertEquals(
            listOf(
                "Beacon mesh" to "current",
                "Beacon" to null,
                "material.graph" to "unavailable",
                "catalogue" to null,
            ),
            entries(IntellijInventorySection.ASSETS).map { it.title to it.detail },
        )
    }

    fun testResultInventoryKeepsSeparateRevisionsEvenWhenTheyShareAFile() {
        val first = ref("output/frame.png", "png")
        val second = first.copy(identity = "latest-frame", receiptId = "latest")
        val noPath = ref("none", "sarga.test-matrix").copy(uri = URI("sarga:archived-matrix"))
        val views = listOf(row(first, "superseded"), row(second, "current"), row(noPath))
        nativeReply("artefacts", Page(views, null, "inventory-r9")) {
            assertEquals(ArtefactQuery(target, null, null, null), decode<ArtefactQuery>(it))
        }
        val found = entries(IntellijInventorySection.RESULTS)
        assertEquals(listOf("frame.png", "frame.png", "sarga.test-matrix"), found.map { it.title })
        assertEquals(
            listOf(first, second, noPath),
            found.map { (it.selection as IntellijInventorySelection.Result).ref },
        )
        assertEquals(listOf("superseded", "current", null), found.map { it.detail })
    }

    fun testTestInventoryKeepsOneExactSuitePointerAndEveryCaseInSdkOrder() {
        val first = TestCaseRef("meshNormals", "geometry", target, emptyList(), null, ":course:test")
        val second = first.copy(id = "meshBounds")
        val third = first.copy(id = "readableMaterials", suite = "materials")
        nativeReply("tests", listOf(first, second, third)) { assertEquals(target, decode<TargetRef>(it)) }
        val found = entries(IntellijInventorySection.TESTS)
        assertEquals(listOf("geometry", "materials", first.id, second.id, third.id), found.map { it.title })
        assertEquals(
            listOf(true, true, false, false, false),
            found.map {
                (it.selection as IntellijInventorySelection.Test).suite
            },
        )
        assertEquals(
            listOf(first, third, first, second, third),
            found.map {
                (it.selection as IntellijInventorySelection.Test).test
            },
        )
    }

    private fun entries(section: IntellijInventorySection): List<IntellijInventoryEntry> =
        interact { reader.entries(section, target) }

    private fun page(
        method: String,
        items: List<Any>,
        cursor: String?,
        next: String?,
        revision: String = "inventory-r9",
    ) {
        nativeReply(
            method,
            Page(items, next, revision),
        ) { assertEquals(BoardList(target, cursor), decode<BoardList>(it)) }
    }

    private fun ref(
        path: String,
        format: String,
    ): ArtefactRef = ArtefactRef(workspace.root.resolve(path), format, "digest-$path", target, null, null, path)

    private fun row(
        ref: ArtefactRef,
        status: String? = null,
    ): ArtefactView =
        ArtefactView(
            ref,
            status
                ?.let {
                    mapOf("availability" to it)
                }.orEmpty(),
            emptyList(),
            emptyList(),
            null,
            false,
            emptyList(),
        )

    private fun asset(
        ref: ArtefactRef,
        fields: Map<String, String> = emptyMap(),
    ): AssetView = AssetView(ref, emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), fields)
}
