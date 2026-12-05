package aurora.dreamiverse.sarga.ide.client.creative

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetConversion
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaHandoffSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
import aurora.dreamiverse.sarga.ide.service.creative.artefacts.ArtefactService
import aurora.dreamiverse.sarga.ide.service.creative.assets.AssetService
import aurora.dreamiverse.sarga.ide.service.creative.media.MediaService
import aurora.dreamiverse.sarga.ide.service.creative.pipelines.PipelineService
import aurora.dreamiverse.sarga.ide.service.creative.storyboards.StoryboardService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_LOTUSRING_PROJECT", matches = ".+")
class CreativeClientIntegrationTest {
    @TempDir
    lateinit var sandbox: Path

    @Test
    fun opensLotusRingHeroWithExactBoardAndMediaReceipts() =
        withClient { client, target ->
            val header = success(client.boards(target, null)).items.single()
            val view = success(client.board(header.board))
            val board = view.board
            val shot = success(client.shot(board, "entry-c9a05"))
            val media = shot.media.single()
            assertEquals(view, success(client.board(board)))
            assertEquals("storyboard.timeline-unavailable", failure(client.shotAt(board, Duration.ZERO)))

            val preview = success(client.shotPreview(board, shot.id, Duration.ZERO))
            assertEquals(media, preview.source)
            assertEquals(media, preview.preview)
            assertEquals("product_hero_key.png", Path.of(checkNotNull(preview.resource)).fileName.toString())
            assertEquals("image", preview.kind)
            assertEquals(preview, success(client.shotPreview(board, shot.id, Duration.ZERO, media)))
            val request = MediaRequest(target, media, null, null, null, null, null)
            val direct = success(client.preview(request))
            assertEquals(shot.id, preview.metadata["shot"])
            assertEquals(board.identity, preview.metadata["boardRevision"])
            assertEquals(media.identity, preview.metadata["mediaRevision"])
            assertTrue(
                success(client.compareMedia(preview.copy(metadata = direct.metadata), direct)).differences.isEmpty(),
            )
            assertEquals("media.seek-unavailable", failure(client.seek(preview, Duration.ZERO)))

            val stale = if (view.sdkIdentity == null) "storyboard.revision" else "STORYBOARD_REVISION_CHANGED"
            assertEquals(
                stale,
                failure(
                    client.shotPreview(
                        board.copy(identity = "0".repeat(board.identity.length)),
                        shot.id,
                        Duration.ZERO,
                    ),
                ),
            )
            assertEquals("storyboard.shot", failure(client.shotPreview(board, "unknown-entry", Duration.ZERO)))
            assertEquals(
                "creative.shot-media",
                failure(
                    client.shotPreview(
                        board,
                        shot.id,
                        Duration.ZERO,
                        media.copy(identity = board.identity),
                    ),
                ),
            )
            assertEquals("creative.shot-time", failure(client.shotPreview(board, shot.id, Duration.ofMillis(-1))))
            assertEquals("creative.shot-time", failure(client.shotPreview(board, shot.id, checkNotNull(shot.length))))
        }

    @Test
    fun routesSavedAssetsAndReportsUnsupportedActionsForSelection() =
        withClient { client, target ->
            val header = success(client.boards(target, null)).items.single()
            val view = success(client.board(header.board))
            val media =
                view.shots
                    .first()
                    .media
                    .single()
            val known =
                success(client.assets(AssetQuery(target, "product_hero_key", null, null, null, listOf(media.uri))))
            assertEquals(
                media.identity,
                known.items
                    .single()
                    .asset.identity,
            )
            val asset = success(client.asset(media))
            assertEquals(media, asset.asset)
            assertTrue(success(client.compareAssets(asset, asset)).differences.isEmpty())
            val browse = success(client.artefacts(ArtefactQuery(target, "jar", null, null)))
            assertTrue(browse.items.isEmpty())
            assertEquals(media, success(client.open(media)).ref)

            val conversion =
                AssetConversion(
                    media,
                    target,
                    "preview",
                    sandbox.resolve("preview.png").toUri(),
                    grant(target, "asset.convert"),
                )
            assertEquals("sdk.unsupported", failure(terminal(client.convert(conversion))))
            val boardRun = if (view.sdkIdentity == null) "sdk.unsupported" else "storyboard.action-required"
            assertEquals(boardRun, failure(terminal(client.runBoard(view.board, grant(target, "storyboard.run")))))
            val render = MediaRequest(target, media, null, 1, 2, null, grant(target, "media.render"))
            assertEquals("sdk.unsupported", failure(terminal(client.render(render))))
            assertEquals("sdk.unsupported", failure(client.renderOptions(render)))
            assertEquals("sdk.unsupported", failure(client.mediaHandoff(MediaHandoffSelection(media))))
            assertEquals("sdk.unsupported", failure(client.openNative(media, grant(target, "asset.open-native"))))
            assertEquals("sdk.unsupported", failure(client.openNative(media, grant(target, "media.open-native"))))
            assertEquals("creative.unapproved", failure(client.openNative(media, grant(target, "asset.convert"))))
            assertTrue(Files.notExists(Path.of(conversion.destination)))
        }

    @Test
    fun `preserves the reviewed pipeline registration and rejects an unapproved run`() {
        val root = sandbox.toRealPath()
        val real = Path.of(System.getenv("SARGA_LOTUSRING_PROJECT")).toRealPath().resolve("lotus-ring")
        val declarations =
            listOf("sarga.project.json", "sarga.build.json", "sarga.run.json", "blender-package.local.properties")
        declarations.forEach { name -> Files.copy(real.resolve(name), root.resolve(name)) }
        Files.walk(real.resolve("src")).use { files ->
            files.forEach { path -> Files.copy(path, root.resolve(real.relativize(path))) }
        }
        val target = target(root, ":", "main")
        withClient(target) { client, selected ->
            val discovery = PipelineQuery(selected, "lotus-m1-studio-assets", null, grant(selected, "pipeline.discover"))
            val registration = success(client.discoverPipelines(discovery)).items.single()
            val request = PipelineRequest(selected, checkNotNull(registration.ref), null, emptyList(), null,
                grant(selected, "pipeline.inspect"), registration)
            assertEquals(registration.ref, success(client.pipeline(request)).pipeline)
            assertEquals("pipeline.unapproved", failure(terminal(client.runPipeline(request))))
        }
    }

    private fun withClient(run: (CreativeClient, TargetRef) -> Unit) {
        val root = Path.of(System.getenv("SARGA_LOTUSRING_PROJECT")).toRealPath()
        withClient(target(root, ":lotus-ring-production", "storyboards"), run)
    }

    private fun withClient(target: TargetRef, run: (CreativeClient, TargetRef) -> Unit) {
        SargaSdkAdapter().use { sdk ->
            val providers = success(sdk.bind(target))
            val boards = StoryboardService(providers.storyboards)
            val media = MediaService(providers.media)
            val client = CreativeClient(ArtefactService(providers.artefacts), PipelineService(providers.pipelines),
                AssetService(providers.assets), boards, media, ShotPreviewFlow(boards, media))
            run(client, target)
        }
    }

    private fun target(root: Path, module: String, name: String) =
        TargetRef(WorkspaceRef("creative-review", root.toUri(), 1), module, name,
            System.getenv("SARGA_SDK_EXECUTABLE"), "reviewed-production", SourceDialect.KOTLIN)

    private fun grant(target: TargetRef, action: String) =
        ActionGrant(target.workspace, action, true, target.graphFingerprint, "approved")

    private fun <T> terminal(operation: Operation<T>) = operation.events().use { checkNotNull(it.toList().last().terminal) }

    private fun failure(result: Result<*>) = (result as Result.Failure).diagnostics.single().code

    private fun <T> success(result: Result<T>): T = when (result) {
        is Result.Success -> result.value
        is Result.Failure -> error(result.diagnostics.joinToString { it.message })
    }
}
