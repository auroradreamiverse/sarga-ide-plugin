package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaHandoffSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ReviewedMediaHandoff
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SavedMediaFrame
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import org.eclipse.lsp4j.InitializedParams
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

@EnabledIfEnvironmentVariable(named = "SARGA_BLENDER_RENDER_PROJECT", matches = ".+")
@Timeout(BLENDER_MEDIA_WORKFLOW_SECONDS)
class BlenderMediaLanguageServerIntegrationTest {
    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_BLENDER_RENDER_SOURCE_RECEIPT", matches = ".+")
    fun keepsTheCurrentSceneRenderOptionsBoundToItsReceipt() {
        withProject { server, target ->
            val scene =
                server.receipt(
                    target,
                    "sarga.blender.native-asset-bundle",
                    "SARGA_BLENDER_RENDER_SOURCE_RECEIPT",
                )
            assertRenderOptions(server, target, scene)
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_BLENDER_RENDER_OUTPUT_RECEIPT", matches = ".+")
    fun keepsTheSavedFrameHandoffBoundToItsReceiptAndCurrentTarget() {
        withProject { server, target ->
            val bundle =
                server.receipt(
                    target,
                    "sarga.blender.rendered-frame-files",
                    "SARGA_BLENDER_RENDER_OUTPUT_RECEIPT",
                )
            assertSavedFrameHandoff(server, target, bundle)
        }
    }

    private fun withProject(exercise: (TestServer, TargetRef) -> Unit) {
        val root = Path.of(checkNotNull(System.getenv("SARGA_BLENDER_RENDER_PROJECT"))).toRealPath()
        session { server, _ ->
            await(server.initialize(initialize(root)))
            server.initialized(InitializedParams())
            val project = value(server.openProject(OpenProject(root.toUri())))
            exercise(server, project.targets.single { it.ref.target == "main" }.ref)
        }
    }

    private fun TestServer.receipt(
        target: TargetRef,
        format: String,
        variable: String,
    ): ArtefactRef {
        val id = checkNotNull(System.getenv(variable))
        return value(artefacts(ArtefactQuery(target, format, null, null))).items.single { it.ref.receiptId == id }.ref
    }

    private fun assertRenderOptions(
        server: TestServer,
        target: TargetRef,
        source: ArtefactRef,
    ) {
        val request = MediaRequest(target, source, null, null, null, null, null)
        val choices = value(server.renderOptions(request), BLENDER_RENDER_REVIEW_SECONDS)
        val choice = choices.single { it.product == "main" && it.profile == BLENDER_RENDER_PROFILE }
        assertTrue("beauty" in choice.planes)
        assertTrue(choice.ranges.any { it.start == 0L && it.endExclusive >= 1L })
        val context = value(server.actionContext(savedResult(source)), BLENDER_RENDER_REVIEW_SECONDS)
        val render = context.actions.single { it.id == "results.render" }
        val selection = render.candidates.mapNotNull { it.evidence }.single { it.media?.renderChoice?.id == choice.id }
        assertEquals(request.copy(renderChoice = choice), selection.media)
        assertNull(selection.media?.grant)
        assertNull(selection.media?.renderChoice?.review)
        assertTrue(context.actions.none { it.id == "results.delivery" })
        val changed = request.copy(target = target.copy(graphFingerprint = "older-blender-graph"))
        assertFailure("workspace.target", server.renderOptions(changed))
    }

    private fun assertSavedFrameHandoff(
        server: TestServer,
        target: TargetRef,
        bundle: ArtefactRef,
    ) {
        val frame = SavedMediaFrame("main", BLENDER_RENDER_PROFILE, 0, "main")
        val media = MediaRequest(target, bundle, null, null, null, null, null, savedFrame = frame)
        val preview = checkNotNull(value(server.previewMedia(media)).preview)
        val resource = Path.of(preview.uri)
        assertTrue(Files.isRegularFile(resource) && resource.startsWith(Path.of(bundle.uri)))
        assertFailure("media.selection", server.renderOptions(media))

        val selection = MediaHandoffSelection(bundle, frame)
        val plan = value(server.mediaHandoff(selection))
        assertEquals(selection, plan.selection)
        assertEquals("png", plan.format)
        val context = value(server.actionContext(savedResult(bundle, frame)))
        val previewAction = context.actions.single { it.id == "results.preview" }
        val previewEvidence = previewAction.candidates.single().evidence
        assertEquals(media, previewEvidence?.media)
        assertEquals(preview, previewEvidence?.mediaView?.preview)
        val native = context.actions.single { it.id == "results.open-native" }
        val handoff = native.candidates.single()
        assertEquals(selection, handoff.evidence?.nativeMedia)
        assertEquals(plan.tools.singleOrNull(), handoff.evidence?.nativeTool)
        assertEquals(plan.prerequisites.firstOrNull(), handoff.diagnostic)
        assertTrue(context.actions.none { it.id in setOf("results.render", "results.delivery") })

        assertUnavailableFrameChoices(server, media, bundle, frame)
        assertFailure("workspace.target", server.mediaHandoff(selection.copy(source = bundle.copy(target = null))))

        val grant =
            ActionGrant(target.workspace, "media.open-native", false, target.graphFingerprint, "Review the saved frame")
        assertFailure("media.unapproved", server.openReviewedMedia(ReviewedMediaHandoff(plan, grant)))
        val incomplete = plan.copy(review = null)
        assertFailure(
            "media.handoff-review",
            server.openReviewedMedia(ReviewedMediaHandoff(incomplete, grant.copy(trusted = true))),
        )

        val older = target.copy(graphFingerprint = "earlier-render-graph")
        for (ref in listOf(bundle.copy(target = null), bundle.copy(target = older))) {
            val scoped = selection.copy(source = ref)
            assertFailure("workspace.target", server.mediaHandoff(scoped))
            val review = ReviewedMediaHandoff(plan.copy(selection = scoped), grant)
            assertFailure("workspace.target", server.openReviewedMedia(review))
        }
        assertFailure("workspace.target", server.renderOptions(media.copy(target = older)))
    }

    private fun assertUnavailableFrameChoices(
        server: TestServer,
        request: MediaRequest,
        bundle: ArtefactRef,
        frame: SavedMediaFrame,
    ) {
        for (invalid in listOf(
            frame.copy(ordinal = -1),
            frame.copy(pass = " "),
            frame.copy(profile = ""),
            frame.copy(product = ""),
        )) {
            assertFailure("actions.media-frame", server.actionContext(savedResult(bundle, invalid)))
        }
        assertFailure("actions.media-frame", server.actionContext(savedResult(bundle.copy(receiptId = null), frame)))
        val selected = savedResult(bundle, frame)
        val oldWorkspace = request.target.workspace.copy(revision = request.target.workspace.revision - 1)
        assertFailure("actions.workspace-stale", server.actionContext(selected.copy(workspace = oldWorkspace)))

        val wrongProduct = frame.copy(pass = "beauty", product = "beauty")
        val missingFrame = frame.copy(ordinal = 100_000)
        for (unavailable in listOf(wrongProduct, missingFrame)) {
            val rejected = await(server.previewMedia(request.copy(savedFrame = unavailable)))
            assertNull(rejected.value)
            val context = value(server.actionContext(savedResult(bundle, unavailable)))
            val preview = context.actions.single { it.id == "results.preview" }
            assertEquals(rejected.diagnostics.single(), preview.diagnostic)
            assertTrue(preview.candidates.isEmpty())
            assertTrue(context.actions.none { it.id in setOf("results.open-native", "results.render") })
        }

        val differentDigest = bundle.copy(identity = "0".repeat(bundle.identity.length))
        val rejected = await(server.openArtefact(differentDigest))
        assertNull(rejected.value)
        val stale = await(server.actionContext(savedResult(differentDigest, frame)))
        assertNull(stale.value)
        assertEquals(rejected.diagnostics, stale.diagnostics)
    }

    private fun savedResult(
        ref: ArtefactRef,
        frame: SavedMediaFrame? = null,
    ): ActionContextSelection =
        ActionContextSelection(
            ActionContextSubject(evidence = ActionEvidenceSelection(result = ref, frame = frame)),
            checkNotNull(ref.target).workspace,
        )

    private fun <T> value(
        response: CompletableFuture<WorkflowReply<T>>,
        timeoutSeconds: Long = BLENDER_MEDIA_REQUEST_SECONDS,
    ): T {
        val reply = response.get(timeoutSeconds, TimeUnit.SECONDS)
        return checkNotNull(reply.value) { reply.diagnostics.joinToString { "${it.code}: ${it.message}" } }
    }

    private fun assertFailure(
        expected: String,
        response: CompletableFuture<out WorkflowReply<*>>,
    ) {
        val reply = await(response)
        assertNull(reply.value)
        assertEquals(expected, reply.diagnostics.single().code)
    }

    private fun <T> await(reply: CompletableFuture<T>): T = reply.get(BLENDER_MEDIA_REQUEST_SECONDS, TimeUnit.SECONDS)
}

private const val BLENDER_RENDER_PROFILE = "sarga.blender.render-tool"
private const val BLENDER_MEDIA_REQUEST_SECONDS = 120L
private const val BLENDER_RENDER_REVIEW_SECONDS = 480L
private const val BLENDER_MEDIA_WORKFLOW_SECONDS = 600L
