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
        val origin = SourceSpan(pipeline.uri, null, Range(0, 5), pipeline.identity)
        val graph = previewPipeline(request, converted, origin)
        val run =
            PipelineRun(
                graph,
                request.pipeline,
                mapOf(
                    "lighting" to OperationPhase.REUSED,
                    "preview" to OperationPhase.COMPLETED,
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
                listOf(source),
                listOf(SourceMatch("lighting", "declaration", origin, "Lighting source")),
                "json",
                false,
                emptyList(),
            )
        val results = Page(listOf(viewed), query.cursor, graph.revision)
        val runGraph = checkNotNull(run.graph)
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
        verifyPipelinePreview(request, runGraph, viewed, source)
    }

    private fun previewPipeline(
        request: PipelineRequest,
        converted: ArtefactRef,
        origin: SourceSpan,
    ): PipelineGraph {
        val lighting =
            PipelineNode("lighting", "Lighting", mapOf("script" to "Text"), mapOf("scene" to "Scene"), null, null)
        val preview =
            PipelineNode(
                "preview",
                "Preview",
                mapOf("scene" to "Scene"),
                mapOf("clip" to "Media"),
                converted.uri,
                origin,
                parameterTypes = mapOf("parameters" to "sarga.blender.preview-frame-parameters@1"),
            )
        val transfer = PipelineHandoff(lighting.id, "scene", preview.id, "scene", "Scene")
        return PipelineGraph(
            request.pipeline,
            checkNotNull(request.registration).revision,
            listOf(lighting, preview),
            listOf(transfer),
            profile = request.profile,
        )
    }

    private fun verifyPipelinePreview(
        request: PipelineRequest,
        graph: PipelineGraph,
        artefact: ArtefactView,
        source: ArtefactRef,
    ) {
        val registration = checkNotNull(request.registration)
        assertEquals("Review", registration.name)
        assertEquals("1", registration.version)
        assertEquals("workspace", registration.origin)
        assertEquals(request.profile, graph.profile)
        assertTrue(graph.diagnostics.isEmpty())
        val edge = graph.handoffs.single()
        val producer = graph.nodes.single { it.id == edge.fromNode }
        val stage = graph.nodes.single { it.id == edge.toNode }
        assertEquals(producer.outputTypes[edge.fromSlot], stage.inputTypes[edge.toSlot])
        assertEquals("sarga.blender.preview-frame-parameters@1", stage.parameterTypes["parameters"])
        assertEquals("Preview", stage.label)
        assertEquals(artefact.ref.uri, stage.destination)
        assertEquals(source, artefact.entries.single())
        assertEquals(stage.source, artefact.members.single().source)
        assertEquals(graph.pipeline.identity, stage.source?.contentDigest)
        assertEquals(artefact.ref.format, artefact.representation)
        assertTrue(!artefact.reconstructed)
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
        val authoredShot =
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
        assertTrue(authoredShot.directionDigests.isEmpty() && authoredShot.cueTiming.isEmpty())
        val shot = authoredShot.copy(directionDigests = listOf("orbit-direction-v1"), cueTiming = listOf("orbit:0"))
        val group = StoryboardGroup("camera", "Camera", null, listOf(shot.id), "Camera review shots")
        val storyboard = StoryboardView(board, "Review", "board-v1", listOf(shot), listOf(output), listOf(group))
        val selected = storyboard.shots.single { it.id in storyboard.groups.single().entries }
        val defaultRequest = MediaRequest(target, selected.media.single(), "proxy", 24L, 24L, selected.start, null)
        val request = defaultRequest.copy(profile = "preview")
        val media = framePreview(request, output, storyboard.revision, length)
        val result = frameResult(request, media, output)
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
        verifyFrameReview(storyboard, selected, media, result, comparison)
    }

    private fun framePreview(
        request: MediaRequest,
        output: ArtefactRef,
        boardRevision: String,
        length: Duration,
    ): MediaView {
        val firstFrame = checkNotNull(request.firstFrame)
        val endExclusive = checkNotNull(request.lastFrame) + 1
        return MediaView(
            request.source,
            output.uri,
            "image",
            CapabilitySet(setOf("preview"), emptyMap(), boardRevision),
            length,
            ORBIT_FRAMES_PER_SECOND.toString(),
            listOf(request.source),
            emptyList(),
            position = request.time,
            variant = request.variant,
            preview = output,
            profile = request.profile,
            settings = mapOf("scale" to "1"),
            timebase = MediaTimebase("camera-orbit", "frames", 1, ORBIT_FRAMES_PER_SECOND),
            availableRanges = listOf(MediaRange("frames", firstFrame, endExclusive)),
        )
    }

    private fun frameResult(
        request: MediaRequest,
        media: MediaView,
        output: ArtefactRef,
    ): RenderResult {
        val retained = RenderResult(request, listOf(output), emptyList(), emptyList())
        assertTrue(retained.frameOutcomes.isEmpty())
        val frame = MediaFrameOutcome(media.availableRanges.single(), "completed", output, emptyList())
        return retained.copy(frameOutcomes = listOf(frame))
    }

    private fun verifyFrameReview(
        storyboard: StoryboardView,
        shot: StoryboardShot,
        media: MediaView,
        result: RenderResult,
        comparison: ComparisonView,
    ) {
        val camera = storyboard.groups.single()
        assertEquals("Camera", camera.title)
        assertEquals("Camera review shots", camera.description)
        assertEquals("Orbit", shot.title)
        assertEquals(listOf("Check the silhouette."), shot.annotations)
        assertEquals(listOf("orbit"), shot.cues)
        assertEquals(listOf("orbit-direction-v1"), shot.directionDigests)
        assertEquals(listOf("orbit:0"), shot.cueTiming)
        assertTrue(storyboard.diagnostics.isEmpty() && media.diagnostics.isEmpty())
        val timeline = checkNotNull(media.timebase)
        assertEquals("camera-orbit", timeline.timelineId)
        assertEquals(timeline.denominator.toString(), media.frameRate)
        assertEquals("1", media.settings["scale"])
        val range = media.availableRanges.single()
        assertEquals(timeline.unit, range.unit)
        val frame = result.frameOutcomes.single()
        assertEquals(range, frame.range)
        assertEquals("completed", frame.state)
        assertEquals(comparison.after, frame.receipt)
        assertEquals(range.start, result.request.firstFrame)
        assertNull(result.request.grant)
        assertTrue(result.diagnostics.isEmpty() && comparison.diagnostics.isEmpty())
        assertEquals(result.request.profile, comparison.differences["profile"])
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

private const val ORBIT_FRAMES_PER_SECOND = 24L
