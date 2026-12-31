package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactProducerSelection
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
    private val reader get() = IntellijProjectInventory(requests)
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

    fun testPipelineLookupUsesTheExactRegistrationAcrossMultiplePages() {
        val alternate = pipeline.copy(id = ":course:captions", name = "Course Captions", ref = null, runnable = false)
        page("listedPipelines", listOf(alternate), null, "course")
        page("listedPipelines", listOf(pipeline), "course", null)
        assertEquals(pipeline, interact { reader.pipeline(target, pipeline.id) })
    }

    fun testInconsistentCataloguePagesDoNotExposeMixedResults() {
        page("listedPipelines", listOf(pipeline), null, "later")
        page("listedPipelines", emptyList(), "later", null, revision = "inventory-r10")
        assertEquals(
            "The Sarga catalogue changed. Open the selection again.",
            interact { runCatching { reader.pipeline(target, pipeline.id) }.exceptionOrNull()?.message },
        )
        page("listedPipelines", listOf(pipeline), null, "later")
        page("listedPipelines", emptyList(), "later", "later")
        assertEquals(
            "The Sarga provider repeated a catalogue cursor.",
            interact { runCatching { reader.pipeline(target, pipeline.id) }.exceptionOrNull()?.message },
        )
    }

    fun testTestInventoryKeepsOneExactSuitePointerAndEveryCaseInSdkOrder() {
        val first = TestCaseRef("meshNormals", "geometry", target, emptyList(), null, ":course:test")
        val second = first.copy(id = "meshBounds")
        val third = first.copy(id = "readableMaterials", suite = "materials")
        nativeReply("tests", listOf(first, second, third)) { assertEquals(target, decode<TargetRef>(it)) }
        val found = interact { reader.tests(target) }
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

    fun testSavedArtefactsKeepThePipelineAndStepScopeAcrossPages() {
        val scope = ArtefactProducerSelection(pipelineRef = ":course", graphRevision = "registered-r9")
        val query = ArtefactQuery(target, null, null, null, stageId = "map", selection = scope)
        val saved = ref("Maps/Course.umap", "unreal.map")
        val view =
            ArtefactView(
                saved,
                mapOf("stageId" to "map", "availability" to "removed"),
                emptyList(),
                emptyList(),
                null,
                false,
                emptyList(),
            )
        nativeReply("artefacts", Page(emptyList<ArtefactView>(), "later", "r9")) {
            assertEquals(query, decode<ArtefactQuery>(it))
        }
        nativeReply("artefacts", Page(listOf(view), null, "r9")) {
            assertEquals(query.copy(cursor = "later"), decode<ArtefactQuery>(it))
        }
        assertEquals(listOf(view), interact { readScopedArtefacts(requests, query) })
    }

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
}
