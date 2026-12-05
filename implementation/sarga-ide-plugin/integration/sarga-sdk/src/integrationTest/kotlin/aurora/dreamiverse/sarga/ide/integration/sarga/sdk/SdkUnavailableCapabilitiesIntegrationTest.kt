package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetConversion
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryChannel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ResultComparison
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunRequest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
class SdkUnavailableCapabilitiesIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_LOTUSRING_PROJECT", matches = ".+")
    fun reportsUnsupportedCreativeActionsForTheSelectedLotusStoryboardAndFrame() {
        val project = InstalledSdkProject(root)
        val target = project.initialize()
        val storyboard = copiedArtefact(target, "sarga", LOTUS_BOARD)
        val frame = copiedArtefact(target, "png", LOTUS_FRAME)
        val thumbnail = project.root.resolve("review-thumbnail.webp")
        val media = MediaRequest(target, frame, null, null, null, null, grant(target, "media.render"))
        SargaSdkAdapter().use { adapter ->
            val providers = value(adapter.bind(target))
            val assets = providers.assets
            val boards = providers.storyboards
            val playback = providers.media
            val conversion =
                AssetConversion(frame, target, "WebP thumbnail", thumbnail.toUri(), grant(target, "asset.convert"))
            assertSdkUnavailable(
                assets.search(AssetQuery(target, "product hero", "image", storyboard, null)),
                "asset discovery",
            )
            assertSdkUnavailable(assets.inspect(frame), "native asset inspection")
            assertSdkUnavailable(sdkTerminal(assets.convert(conversion)), "native asset import or conversion")
            assertSdkUnavailable(
                assets.openNative(frame, grant(target, "asset.open-native")),
                "configured native editor",
            )
            assertSdkUnavailable(boards.boards(target, null), "typed storyboard catalogue")
            assertSdkUnavailable(boards.openBoard(storyboard), "resolved storyboard inspection")
            assertSdkUnavailable(sdkTerminal(boards.run(storyboard, grant(target, "storyboard.run"))), "board-scoped")
            assertSdkUnavailable(playback.preview(media), "typed media preview")
            assertSdkUnavailable(sdkTerminal(playback.render(media)), "board or asset rendering")
            assertFalse(Files.exists(thumbnail))
        }
    }

    @Test
    fun requiresDeclarationsAndReviewedReceiptsForTheGeneratedStarter() {
        val project = InstalledSdkProject(root)
        val target = project.initialize()
        val smoke = project.root.resolve("src/test/sarga/example/Smoke.sarga")
        val source = SourceSpan(smoke.toUri(), target.workspace.revision, Range(0, Files.readString(smoke).length))
        val smokeTarget = target.copy(target = "smoke")
        val testCase = TestCaseRef("smoke", "starter", smokeTarget, listOf("local"), source, ":sargaTest__smoke")
        val wrapper = verifiedArtefact(project.root.resolve("gradle/wrapper/gradle-wrapper.jar"), target, "jar")
        val destination = project.root.resolve("review-delivery")
        SargaSdkAdapter().use { adapter ->
            val providers = value(adapter.bind(target))
            val testing = providers.testing
            val available = value(providers.project.capabilities(target))
            val local = value(adapter.destinations(target)).single()
            val run = TestRunRequest(listOf(testCase), null, listOf(local), grant(smokeTarget, "test.run"))
            val discovery = testing.discover(smokeTarget) as Result.Failure
            assertEquals("PROJECT_DECLARATIONS_REQUIRED", discovery.diagnostics.single().code)
            assertSdkUnavailable(sdkTerminal(testing.run(run)), "native test cases")
            val identity = verifiedArtefact(project.root.resolve("sarga.build.json"), target, "json")
            assertSdkUnavailable(
                testing.compare(ResultComparison(identity, identity, "build identity")),
                "evidence comparison",
            )

            val delivery = providers.delivery
            val channel =
                DeliveryChannel(
                    "local",
                    "manual",
                    "Local delivery",
                    target,
                    CapabilitySet(emptySet(), emptyMap(), available.revision),
                    setOf("jar"),
                    destination.toUri(),
                )
            val request = DeliveryRequest(target, channel.id, listOf(wrapper))
            val plan = DeliveryPlan(request, channel, wrapper.identity, emptyList())
            assertSdkUnavailable(delivery.channels(target), "distribution channel discovery")
            assertSdkUnavailable(delivery.prepare(request), "platform delivery planning")
            val submission = sdkTerminal(delivery.submit(plan, grant(target, "delivery.submit"))) as Result.Failure
            assertEquals("delivery.unapproved", submission.diagnostics.single().code)
            assertFalse(Files.exists(destination))
        }
    }

    private fun copiedArtefact(
        target: TargetRef,
        format: String,
        relative: String,
    ): ArtefactRef {
        val lotus = Path.of(checkNotNull(System.getenv("SARGA_LOTUSRING_PROJECT")))
        val original = lotus.resolve(relative)
        val directory = Files.createDirectories(Path.of(target.workspace.root).resolve("review"))
        val copied = Files.copy(original, directory.resolve(original.fileName))
        return verifiedArtefact(copied, target, format)
    }

    private fun verifiedArtefact(
        file: Path,
        target: TargetRef,
        format: String,
    ): ArtefactRef {
        val identity = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file))
        return ArtefactRef(file.toUri(), format, HexFormat.of().formatHex(identity), target, null, null)
    }

    private fun grant(
        target: TargetRef,
        action: String,
    ) = ActionGrant(target.workspace, action, true, target.graphFingerprint, "approved")

    private fun <T> value(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }

    private companion object {
        const val LOTUS_BOARD =
            "storyboards/lotus-ring-production/src/main/sarga/artwork/lotus/storyboards/LotusProductionStoryboard.sarga"
        const val LOTUS_FRAME =
            "storyboards/lotus-ring-production/src/main/resources/storyboards/lotus-ring-production/1.0.0/media/product_hero_key.png"
    }
}

internal fun sdkTerminal(operation: Operation<*>): Result<*> =
    operation.events().use { checkNotNull(it.toList().last().terminal) }

internal fun assertSdkUnavailable(
    result: Result<*>,
    feature: String,
) {
    val diagnostic = (result as Result.Failure).diagnostics.single()
    assertEquals("sdk.unsupported", diagnostic.code)
    assertTrue(diagnostic.message.contains(feature), diagnostic.message)
}
