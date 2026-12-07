package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationExportEncoding
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationExportReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationExportSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationPlaybackCommand
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationPlaybackRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationStoryboardAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationTimelineQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationViewSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardReceiptOwner
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardTickRange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import javax.imageio.ImageIO

class StandalonePresentationIntegrationTest {
    @TempDir
    lateinit var temp: Path

    @Test
    fun opensTheAuthoredBoardAndInvalidatesItsPlaybackAfterClosingTheHost() {
        val project = workshop()
        SargaSdkAdapter().use { adapter ->
            val route = adapter.presentationStoryboards
            val summary = boards(route, project)
            val opened = route.open(summary).verified()
            val board = checkNotNull(opened.presentationBoard)
            val timing = checkNotNull(opened.presentationTiming)
            val timeline = route.resolveTimeline(PresentationTimelineQuery(timing)).verified()
            assertEquals(240L, timeline.clock.ticksPerSecond)
            assertEquals(18L, timeline.range.endExclusive)
            assertEquals(listOf("wide"), opened.shots.map { it.id })
            assertEquals(
                StoryboardTickRange(6, 12),
                route.resolveTimeline(PresentationTimelineQuery(timing, StoryboardTickRange(6, 12))).verified().window,
            )

            val panel = route.open(board.copy(entryId = "wide")).verified()
            assertNotNull(route.openView(PresentationViewSelection(checkNotNull(panel.presentationBoard))).verified().viewUri)
            val binding = route.nativeBindings(checkNotNull(panel.presentationBoard)).verified().getValue("unreal.game.animatic")
            assertEquals("src/main/storyboards/arrival/storyboard.yaml", binding.document.path)
            assertEquals(panel.presentationBoard?.entryRevision, binding.entries.single().entryRevision)

            val view = route.openView(PresentationViewSelection(board, timing, timeline.timelineDigest)).verified()
            val snapshot = checkNotNull(view.playback)
            val sought = route.controlPlayback(PresentationPlaybackRequest(
                snapshot.ref, PresentationPlaybackCommand.Seek(9), snapshot.stateRevision,
            )).verified()
            assertEquals(9L, sought.tick)
            assertNotEquals(snapshot.stateRevision, sought.stateRevision)
            assertEquals(
                "PLAYBACK_STATE_STALE",
                route.controlPlayback(
                    PresentationPlaybackRequest(snapshot.ref, PresentationPlaybackCommand.Seek(8), snapshot.stateRevision),
                ).failureCode(),
            )
            val loop = StoryboardTickRange(0, 15)
            val looping = route.controlPlayback(
                PresentationPlaybackRequest(snapshot.ref, PresentationPlaybackCommand.SetLoop(loop), sought.stateRevision),
            ).verified()
            assertEquals(loop, looping.loop)
            val cleared = route.controlPlayback(
                PresentationPlaybackRequest(snapshot.ref, PresentationPlaybackCommand.ClearLoop, looping.stateRevision),
            ).verified()
            assertEquals(null, cleared.loop)
            val current = route.controlPlayback(
                PresentationPlaybackRequest(snapshot.ref, PresentationPlaybackCommand.Snapshot),
            ).verified()
            assertEquals(cleared.stateRevision, current.stateRevision)
            adapter.close(project)
            val stale = route.controlPlayback(PresentationPlaybackRequest(snapshot.ref, PresentationPlaybackCommand.Snapshot))
            assertEquals("OWNER_EXPIRED", assertInstanceOf(Result.Failure::class.java, stale).diagnostics.single().code)
        }
    }

    @Test
    fun reopensTheReviewedAnimaticInAFreshStandaloneHost() {
        val project = workshop()
        SargaSdkAdapter().use { adapter ->
            val route = adapter.presentationStoryboards
            val board = route.open(boards(route, project)).verified()
            val timing = checkNotNull(board.presentationTiming)
            val timeline = route.resolveTimeline(PresentationTimelineQuery(timing)).verified()
            val selection = PresentationExportSelection(
                timing, timeline.timelineDigest, timeline.range,
                PresentationExportEncoding("mp4", "av1", 64, 64, 24, 1, null, null),
                "build/presentation/animatics/arrival.mp4",
            )
            val plan = route.exportPlan(selection).verified()
            val review = PresentationExportReview(
                plan, ActionGrant(project, "export-animatic", true, plan.planRevision, "Export Arrival"),
            )
            val untrusted = review.copy(grant = review.grant.copy(trusted = false))
            val rejected = route.export(untrusted).events().use { records -> records.toList().last().terminal }
            assertEquals("PRESENTATION_RESPONSE_INVALID", checkNotNull(rejected).failureCode())
            assertTrue(Files.notExists(Path.of(project.root).resolve(plan.destination)))
            val terminal = route.export(review).events().use { records ->
                records.toList().last().terminal
            }
            val receipt = checkNotNull(terminal).verified()
            assertEquals(StoryboardReceiptOwner.PRESENTATION, receipt.ownerKind)
            assertTrueFile(project, plan.destination)
            val output = Path.of(project.root).resolve(plan.destination)
            val digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(output))
            assertEquals(HexFormat.of().formatHex(digest), receipt.digest)
            adapter.close(project)
            val reopened = route.openReceipt(project, receipt).verified()
            assertEquals(receipt, reopened.receipt)
            assertEquals("current", reopened.availability)
            assertNotNull(reopened.viewUri)
            val scopedTarget = TargetRef(project, ":", "main", "unselected", "arrival-graph", SourceDialect.KOTLIN)
            assertEquals("PRESENTATION_RESPONSE_INVALID", adapter.openStoryboardSdkReceipt(scopedTarget, receipt).failureCode())
            assertEquals(
                "PRESENTATION_RESPONSE_INVALID",
                route.openReceipt(project, receipt.copy(ownerKind = StoryboardReceiptOwner.SDK)).failureCode(),
            )
            val other = project.copy(root = Files.createDirectory(temp.resolve("other")).toUri())
            assertEquals("PRESENTATION_RESPONSE_INVALID", route.openReceipt(other, receipt).failureCode())
        }
    }

    @Test
    fun refusesToSubstituteAnActiveHostForAnUninstalledWorkspaceLock() {
        val project = workshop()
        val lock = Files.createDirectories(temp.resolve("gradle")).resolve("presentation.lock.json")
        val missing = "a".repeat(64)
        Files.writeString(lock, """
            {"schemaVersion":1,"pluginId":"aurora.dreamiverse.sarga.presentation",
             "version":"99.0.0-missing","manifestSha256":"$missing"}
        """.trimIndent())

        SargaSdkAdapter().use { adapter ->
            val facts = adapter.presentationInstallation(project).verified()
            assertEquals("99.0.0-missing", facts.version)
            assertEquals(missing, facts.manifestDigest)
            assertEquals(false, facts.available)
            assertEquals("PRESENTATION_PIN_NOT_INSTALLED", adapter.presentationStoryboards.boards(project, null).failureCode())
            Files.writeString(lock, Files.readString(lock).replace(missing, "malformed"))
            assertEquals("PRESENTATION_PIN_INVALID", adapter.presentationInstallation(project).failureCode())
            assertEquals("PRESENTATION_PIN_INVALID", adapter.presentationStoryboards.boards(project, null).failureCode())
        }
    }

    @Test
    fun keepsCatalogueBoardSelectionAndHostRevisionTogether() {
        val project = workshop()
        SargaSdkAdapter().use { adapter ->
            val route = adapter.presentationStoryboards
            val selection = boards(route, project)
            val facts = adapter.presentationInstallation(project).verified()
            assertEquals(selection.session.presentationRevision, facts.version)
            assertEquals(selection.session.manifestDigest, facts.manifestDigest)
            assertTrue(facts.available)
            assertEquals("STORYBOARD_NOT_FOUND", route.open(selection.copy(boardId = "workshop/design/missing/1.0")).failureCode())
            adapter.close(project)
            val fresh = boards(route, project)
            assertNotEquals(selection.session.hostGeneration, fresh.session.hostGeneration)
            assertEquals(selection.boardId, fresh.boardId)
            assertEquals("OWNER_EXPIRED", route.open(selection).failureCode())
            assertEquals("Arrival", route.open(fresh).verified().title)
        }
    }

    private fun boards(route: PresentationStoryboardAccess, project: WorkspaceRef) =
        route.boards(project, null).let { result ->
            assumeTrue(result !is Result.Failure || result.diagnostics.none { it.code == "PRESENTATION_PIN_NOT_INSTALLED" },
                "The local standalone Presentation application is required for this integration test.")
            checkNotNull(result.verified().items.single().presentationBoard)
        }

    private fun <T> Result<T>.verified(): T = when (this) {
        is Result.Success -> value
        is Result.Failure -> error(diagnostics.joinToString { "${it.code}: ${it.message}" })
    }

    private fun Result<*>.failureCode(): String =
        assertInstanceOf(Result.Failure::class.java, this).diagnostics.single().code

    private fun assertTrueFile(project: WorkspaceRef, relative: String) {
        org.junit.jupiter.api.Assertions.assertTrue(Files.size(Path.of(project.root).resolve(relative)) > 0)
    }

    private fun workshop(): WorkspaceRef {
        val root = temp.toRealPath()
        val board = Files.createDirectories(root.resolve("src/main/storyboards/arrival"))
        Files.writeString(board.parent.resolve("library.yaml"), """
            schemaVersion: 2
            library: {id: workshop, title: Workshop}
            modules:
              - {id: design, title: Design}
            boards:
              - moduleId: design
                id: arrival
                version: "1.0"
                title: Arrival
                subject: {namespace: workshop, id: arrival, version: "1.0"}
                type: technical-design
                aspect: design
                document: arrival/storyboard.yaml
                cover: media/arrival.png
        """.trimIndent())
        Files.writeString(board.resolve("storyboard.yaml"), """
            schemaVersion: 3
            metadata: {id: arrival}
            panels:
              - {id: wide, image: media/arrival.png}
            nativeActions:
              - {actionId: unreal.game.animatic, entryIds: [wide]}
            timing:
              mode: timed
              ticksPerSecond: 240
              holds:
                - {panel: wide, seconds: "3/40"}
        """.trimIndent())
        val media = Files.createDirectories(board.resolve("media"))
        val image = BufferedImage(64, 64, BufferedImage.TYPE_INT_RGB)
        for (x in 0 until image.width) {
            for (y in 0 until image.height) image.setRGB(x, y, if (y < x) 0x387da4 else 0xe9bb6f)
        }
        check(ImageIO.write(image, "png", media.resolve("arrival.png").toFile()))
        return WorkspaceRef("arrival", root.toUri(), 1)
    }
}
