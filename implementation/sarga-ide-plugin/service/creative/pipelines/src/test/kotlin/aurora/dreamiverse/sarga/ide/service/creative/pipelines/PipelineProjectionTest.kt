package aurora.dreamiverse.sarga.ide.service.creative.pipelines

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationEvent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineGraph
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineHandoff
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineNode
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRun
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.net.URI

class PipelineProjectionTest {
    private val projection = PipelineProjection()
    private val source = ArtefactRef(URI("file:///project/pipelines/preview.yaml"), "yaml", "saved-source", null, null, null)
    private val animation = "sarga.blender.native-asset-bundle@1"
    private val graph = PipelineGraph(
        source,
        "resolved-revision",
        listOf(
            PipelineNode("performance", "Performance", emptyMap(), mapOf("animation" to animation), null, null),
            PipelineNode("preview", "Preview frames", mapOf("animation" to animation), emptyMap(), null, null),
        ),
        listOf(PipelineHandoff("performance", "animation", "preview", "animation", animation)),
    )

    @Test
    fun `rejects a resolved edge with a different consumer slot contract`() {
        val incompatible = graph.nodes.last().copy(inputTypes = mapOf("animation" to "sarga.audio.native-clip-bundle@1"))
        val result = projection.check(graph.copy(nodes = listOf(graph.nodes.first(), incompatible))) as Result.Failure
        assertEquals("pipeline.graph-invalid", result.diagnostics.single().code)
    }

    @Test
    fun `retains reused stage evidence and rejects a different graph revision`() {
        val previous = PipelineRun(graph, source, emptyMap(), emptyList(), emptyList())
        val clip = ArtefactRef(URI("file:///project/build/animation.blend"), "blend", "native-output", null, "run-1", null)
        val event = OperationEvent<PipelineRun>("run-1", 1, "performance", OperationPhase.REUSED, null,
            listOf(clip), emptyList(), null)
        val updated = (projection.apply(previous, event) as Result.Success).value
        assertEquals(mapOf("performance" to OperationPhase.REUSED), updated.states)
        assertEquals(listOf(clip), updated.evidence)
        val replacement = updated.copy(graph = graph.copy(revision = "later-revision"))
        val refused = projection.apply(updated, event.copy(snapshot = replacement)) as Result.Failure
        assertEquals("pipeline.event-graph", refused.diagnostics.single().code)
    }
}
