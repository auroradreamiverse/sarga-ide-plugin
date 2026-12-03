package aurora.dreamiverse.sarga.ide.contract.shared.contracts

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class CreativeContractsIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun keepsPipelineHandoffsAndAssetVariantsAttachedToTheirOrigin() {
        val target = target()
        val pipeline = writeArtifact("review.pipeline", "pipeline", target, "pipeline-1", "stage lighting -> preview")
        val source = writeArtifact("lighting.txt", "txt", target, "lighting-v1", "lighting=wide")
        val converted = writeArtifact("lighting-review.json", "json", target, "lighting-v2", """{"lighting":"wide"}""")
        val grant = ActionGrant(target.workspace, "pipeline.run", true, pipeline.identity, "review-pipeline")
        val discovery = PipelineQuery(target, "review", null, grant)
        val registered = PipelineEntry("review", "Review", "1", "workspace", true, pipeline, "graph-1")
        val selected = PipelineRequest(discovery.target, pipeline, null, listOf(source), "preview", grant)
        val request = selected.copy(registration = registered)
        val lighting =
            PipelineNode("lighting", "Lighting", mapOf("script" to "Text"), mapOf("scene" to "Scene"), null, null)
        val preview =
            PipelineNode("preview", "Preview", mapOf("scene" to "Scene"), mapOf("clip" to "Media"), converted.uri, null)
                .copy(parameterTypes = mapOf("parameters" to "sarga.blender.preview-frame-parameters@1"))
        val transfer = PipelineHandoff(lighting.id, "scene", preview.id, "scene", "Scene")
        val graph = PipelineGraph(request.pipeline, registered.revision, listOf(lighting, preview), listOf(transfer))
        val run =
            PipelineRun(
                graph,
                request.pipeline,
                mapOf(
                    lighting.id to OperationPhase.REUSED,
                    preview.id to OperationPhase.COMPLETED,
                ),
                listOf(converted),
                emptyList(),
            )
        val conversion = AssetConversion(source, target, "preview-lighting", converted.uri, grant)
        val search = AssetQuery(target, "lighting", "studio-lighting", pipeline, null)
        val asset = AssetView(source, emptyList(), listOf(pipeline), listOf(converted), emptyList(), emptyList())
        val query = ArtefactQuery(target, "json", "studio", null)
        val viewed =
            ArtefactView(
                converted,
                mapOf("recipe" to conversion.recipe),
                emptyList(),
                emptyList(),
                "json",
                false,
                emptyList(),
            )
        val results = Page(listOf(viewed), query.cursor, graph.revision)
        val runGraph = checkNotNull(run.graph)
        val edge = runGraph.handoffs.single()

        assertEquals(lighting.outputTypes[edge.fromSlot], preview.inputTypes[edge.toSlot])
        assertEquals(preview.parameterTypes, runGraph.nodes.single { it.id == edge.toNode }.parameterTypes)
        assertNull(selected.registration)
        assertEquals(registered.ref, request.registration?.ref)
        assertEquals(search.usedBy, asset.usedBy.single())
        assertEquals(conversion.destination, asset.variants.single().uri)
        assertEquals(run.evidence.single(), results.items.single().ref)
        assertEquals(
            query.format,
            results.items
                .single()
                .ref.format,
        )
        assertEquals("""{"lighting":"wide"}""", Files.readString(Path.of(asset.variants.single().uri)))
    }

    @Test
    fun linksStoryboardTimingAndPreviewSettingsToReturnedFrames() {
        val target = target()
        val board = writeArtifact("review.board", "board", target, "board-v1", "shot orbit")
        val frame =
            writeArtifact("orbit-024.svg", "svg", target, "frame-24", "<svg xmlns=\"http://www.w3.org/2000/svg\"/>")
        val output =
            writeArtifact("orbit-024-preview.svg", "svg", target, "frame-preview", Files.readString(Path.of(frame.uri)))
        val offset = Duration.ofSeconds(1)
        val length = Duration.ofSeconds(2)
        val shot =
            StoryboardShot(
                "orbit",
                "Orbit",
                1,
                offset,
                length,
                listOf("Check the silhouette."),
                listOf("orbit"),
                listOf(frame),
                null,
            )
        val group = StoryboardGroup("camera", "Camera", null, listOf(shot.id), "Camera review shots")
        val storyboard = StoryboardView(board, "Review", "board-v1", listOf(shot), listOf(output), listOf(group))
        val selected = storyboard.shots.single { it.id in storyboard.groups.single().entries }
        val defaultRequest = MediaRequest(target, selected.media.single(), "proxy", 24L, 24L, selected.start, null)
        val request = defaultRequest.copy(profile = "preview")
        val media =
            MediaView(
                request.source,
                output.uri,
                "image",
                CapabilitySet(setOf("preview"), emptyMap(), storyboard.revision),
                length,
                "24",
                listOf(frame),
                emptyList(),
                position = request.time,
                variant = request.variant,
                preview = output,
                profile = request.profile,
            )
        val result = RenderResult(request, listOf(output), emptyList(), emptyList())
        val comparison = ComparisonView(frame, result.outputs.single(), mapOf("profile" to "preview"), emptyList())

        assertEquals(selected.start, media.position)
        assertNull(defaultRequest.profile)
        assertEquals(selected.length, media.duration)
        assertEquals(selected.media.single(), comparison.before)
        assertEquals(storyboard.outputs.single(), comparison.after)
        assertEquals(request.profile, media.profile)
        assertEquals(comparison.after, media.preview)
        assertTrue(result.missingFrames.isEmpty())
        assertEquals(Files.readString(Path.of(comparison.before.uri)), Files.readString(Path.of(comparison.after.uri)))
    }

    private fun target(): TargetRef {
        val workspace = WorkspaceRef("review", root.toUri(), 1L)
        return TargetRef(workspace, ":preview", "review", "sarga", "graph-1", SourceDialect.KOTLIN)
    }

    private fun writeArtifact(
        name: String,
        format: String,
        target: TargetRef,
        identity: String,
        content: String,
    ): ArtefactRef =
        ArtefactRef(Files.writeString(root.resolve(name), content).toUri(), format, identity, target, "studio", null)
}
