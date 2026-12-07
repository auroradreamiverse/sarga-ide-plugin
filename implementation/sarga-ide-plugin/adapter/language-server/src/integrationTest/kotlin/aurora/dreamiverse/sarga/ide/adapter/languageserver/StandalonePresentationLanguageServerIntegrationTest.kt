package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationBoardRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationExportEncoding
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationExportPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationExportReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationExportSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationPlaybackRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationPlaybackState
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationReceiptRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationSessionRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationTimelineQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationTimingSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardClock
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardReceiptOwner
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardReceiptQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardTickRange
import com.google.gson.Gson
import org.eclipse.lsp4j.InitializedParams
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class StandalonePresentationLanguageServerIntegrationTest {
    @TempDir
    lateinit var temp: Path

    @Test
    fun opensTheCanonicalCatalogueFromAnEditorAliasAndRejectsRootsWithoutAWorkspace() {
        val project = review(Files.createDirectory(temp.resolve("studio")).toRealPath())
        val alias = Files.createSymbolicLink(temp.resolve("studio-alias"), project)
        val catalogue = project.resolve("src/main/storyboards/library.yaml")
        session { server, _ ->
            server.initialize(initialize(project)).get(20, TimeUnit.SECONDS)
            server.initialized(InitializedParams())
            for (root in listOf(URI.create("vscode-remote://studio/catalogue"), temp.resolve("missing").toUri())) {
                assertDiagnostic("workspace.root", server.openPresentationProject(OpenProject(root)))
            }

            val real = value(server.openPresentationProject(OpenProject(project.toUri())))
            val linked = value(server.openPresentationProject(OpenProject(alias.toUri())))
            assertEquals(real, linked)
            assertEquals(project.toUri(), linked.workspace.root)
            assertEquals(catalogue.toUri(), linked.catalogue)
            val subject = ActionContextSubject(resource = alias.resolve(project.relativize(catalogue)).toUri())
            val context = value(server.actionContext(ActionContextSelection(subject, linked.workspace)))
            assertEquals(linked.workspace, context.scope.workspace)
            assertEquals(catalogue.toUri(), context.scope.resource)
            val gallery =
                context.actions
                    .single { it.id == "storyboard.gallery" }
                    .candidates
                    .single()
            assertEquals(linked.workspace, gallery.workflow?.presentationWorkspace)
        }
    }

    @Test
    fun keepsTheWorkspaceAndTheMissingPresentationPinVisibleWithoutASargaTarget() {
        val project = review()
        val lock = Files.createDirectories(project.resolve("gradle")).resolve("presentation.lock.json")
        val digest = "f".repeat(64)
        Files.writeString(
            lock,
            """{"schemaVersion":1,"pluginId":"aurora.dreamiverse.sarga.presentation",
            "version":"99.2.0","manifestSha256":"$digest"}""",
        )
        session { server, _ ->
            server.initialize(initialize(project)).get(20, TimeUnit.SECONDS)
            server.initialized(InitializedParams())
            val opened = value(server.openPresentationProject(OpenProject(project.toUri())))
            assertEquals(project.toUri(), opened.workspace.root)
            assertFalse(checkNotNull(opened.installation).available)
            val gallery = server.projectStoryboards(ProjectViewQuery(opened.workspace)).get(20, TimeUnit.SECONDS)
            assertEquals("PRESENTATION_PIN_NOT_INSTALLED", gallery.diagnostics.single().code)
            val resource = ActionContextSubject(resource = project.toUri())
            val unscoped = value(server.actionContext(ActionContextSelection(resource)))
            assertEquals(opened.workspace, unscoped.scope.workspace)
            val menu =
                value(
                    server.actionContext(
                        ActionContextSelection(resource, opened.workspace),
                    ),
                )
            assertNull(menu.scope.preferredTarget)
            val action = menu.actions.single { it.id == "storyboard.gallery" }
            assertEquals(
                opened.workspace,
                action.candidates
                    .single()
                    .workflow
                    ?.presentationWorkspace,
            )
            assertEquals("PRESENTATION_PIN_NOT_INSTALLED", action.diagnostic?.code)

            val unknownCursor = server.projectStoryboards(ProjectViewQuery(opened.workspace, cursor = "old-session"))
            assertDiagnostic("project.view-cursor", unknownCursor)
            val span = SourceSpan(checkNotNull(opened.catalogue), null, Range(0, 0))
            val sourceFiltered = server.projectStoryboards(ProjectViewQuery(opened.workspace, source = span))
            assertDiagnostic("project.view-filter", sourceFiltered)
            val session = PresentationSessionRef(opened.workspace, "99.2.0", digest, "expired")
            val selected = PresentationBoardRef(session, "atelier/lights/ring/1.0", "previous", digest, digest)
            val playback = PresentationPlaybackRef(selected, digest, "ring-review")
            for (request in listOf(
                PresentationPlaybackWire(playback, "unsupported"),
                PresentationPlaybackWire(playback, "seek", "1:paused"),
                PresentationPlaybackWire(playback, "step", "1:paused"),
                PresentationPlaybackWire(playback, "setLoop", "1:paused"),
                PresentationPlaybackWire(playback, "play"),
                PresentationPlaybackWire(playback, "seek", tick = 0),
                PresentationPlaybackWire(playback, "step", next = false),
                PresentationPlaybackWire(playback, "setLoop", range = StoryboardTickRange(120, 240)),
                PresentationPlaybackWire(playback, "pause", " "),
                PresentationPlaybackWire(playback, "snapshot", " "),
            )) {
                assertDiagnostic("storyboard.playback-selection", server.presentationPlayback(request))
            }
            val validControls =
                listOf(
                    PresentationPlaybackWire(playback, "snapshot"),
                    PresentationPlaybackWire(playback, "play", "1:paused"),
                    PresentationPlaybackWire(playback, "pause", "2:playing"),
                    PresentationPlaybackWire(playback, "seek", "1:paused", tick = 0),
                    PresentationPlaybackWire(playback, "step", "1:paused", next = false),
                    PresentationPlaybackWire(playback, "step", "1:paused", next = true),
                    PresentationPlaybackWire(playback, "setLoop", "1:paused", range = StoryboardTickRange(120, 240)),
                    PresentationPlaybackWire(playback, "clearLoop", "1:paused"),
                    PresentationPlaybackWire(playback, "close", "1:paused"),
                )
            for (request in validControls) {
                assertDiagnostic("PRESENTATION_PIN_NOT_INSTALLED", server.presentationPlayback(request))
            }
            assertDiagnostic("PRESENTATION_PIN_NOT_INSTALLED", server.presentationBoard(selected))
            assertDiagnostic(
                "PRESENTATION_PIN_NOT_INSTALLED",
                server.presentationView(PresentationBoardViewQuery(selected)),
            )
            assertDiagnostic(
                "PRESENTATION_PIN_NOT_INSTALLED",
                server.presentationView(PresentationBoardViewQuery(selected, entryId = "turntable", playback = true)),
            )
            val timing = PresentationTimingSelection(selected, digest)
            val timeline = PresentationTimelineQuery(timing, StoryboardTickRange(120, 240))
            val destination = "build/presentation/ring-review.mp4"
            val encoding = PresentationExportEncoding("mp4", "av1", 1920, 1080, 24, 1, null, null)
            val export =
                PresentationExportSelection(timing, digest, StoryboardTickRange(120, 240), encoding, destination)
            val saved =
                PresentationReceiptRef(
                    StoryboardReceiptOwner.PRESENTATION,
                    project.toUri(),
                    "ring-review-animatic",
                    digest,
                )
            val receipt = StoryboardReceiptQuery(opened.workspace, saved)
            assertDiagnostic("PRESENTATION_PIN_NOT_INSTALLED", server.presentationTimeline(timeline))
            assertDiagnostic("PRESENTATION_PIN_NOT_INSTALLED", server.presentationExportPlan(export))
            assertDiagnostic("PRESENTATION_PIN_NOT_INSTALLED", server.storyboardReceipt(receipt))
            val reviewed = assertExportReview(server, export)
            assertFalse(Files.exists(project.resolve(destination)))

            val catalogue = Path.of(checkNotNull(opened.catalogue))
            Files.writeString(catalogue, Files.readString(catalogue).replace("Ring lighting review", "Ring review"))
            val changed = value(server.openPresentationProject(OpenProject(project.toUri())))
            assertNotEquals(opened.workspace.revision, changed.workspace.revision)
            assertDiagnostic("workspace.revision", server.projectStoryboards(ProjectViewQuery(opened.workspace)))
            assertDiagnostic(
                "workspace.revision",
                server.presentationPlayback(PresentationPlaybackWire(playback, "snapshot")),
            )
            assertDiagnostic("workspace.revision", server.presentationTimeline(timeline))
            assertDiagnostic("workspace.revision", server.presentationExportPlan(export))
            assertDiagnostic("workspace.revision", server.storyboardReceipt(receipt))
            assertDiagnostic("workspace.revision", server.presentationExport(WorkflowRequest(reviewed)))
            assertFalse(Files.exists(project.resolve(destination)))
        }
    }

    private fun assertExportReview(
        server: TestServer,
        selection: PresentationExportSelection,
    ): PresentationExportReview {
        val plan =
            PresentationExportPlan(
                selection,
                "ring-review-animatic",
                "ring-export-plan",
                selection.timelineDigest,
                selection.destination,
                null,
                StoryboardClock(240, 0),
            )
        val owner = selection.timing.board.session.workspace
        val grant = ActionGrant(owner, "export-animatic", true, plan.planRevision, "Review ring animatic")
        val reviewed = PresentationExportReview(plan, grant)
        val gson = Gson()
        val wire = gson.toJsonTree(reviewed).asJsonObject
        val formerWorkspace = owner.copy(revision = owner.revision - 1)
        wire.getAsJsonObject("grant").add("workspace", gson.toJsonTree(formerWorkspace))
        val wrongOwner = gson.fromJson(wire, PresentationExportReview::class.java)
        assertDiagnostic("storyboard.export-scope", server.presentationExport(WorkflowRequest(wrongOwner)))
        val oldPlan = reviewed.copy(grant = grant.copy(selectionFingerprint = "previous-plan"))
        for (request in listOf(reviewed.copy(grant = grant.copy(trusted = false)), oldPlan)) {
            assertDiagnostic("storyboard.unapproved", server.presentationExport(WorkflowRequest(request)))
        }
        assertDiagnostic("PRESENTATION_PIN_NOT_INSTALLED", server.presentationExport(WorkflowRequest(reviewed)))
        return reviewed
    }

    @Test
    fun opensOneWorkspaceGalleryAndAHeadlessPlaybackViewThroughTheEditorWire() {
        val project = review()
        session { server, _ ->
            server.initialize(initialize(project)).get(20, TimeUnit.SECONDS)
            server.initialized(InitializedParams())
            val opened = value(server.openPresentationProject(OpenProject(project.toUri())))
            assumeTrue(
                opened.installation?.available == true,
                "The local standalone Presentation application is required.",
            )
            val query = ProjectViewQuery(opened.workspace)
            val page = value(server.projectStoryboards(query))
            val ref = checkNotNull(page.items.single().presentationBoard)
            assertEquals("atelier/lights/ring/1.0", ref.boardId)
            assertNull(
                page.items
                    .single()
                    .board.target,
            )
            val board = value(server.presentationBoard(ref))
            assertEquals(listOf("hero", "turntable"), board.shots.map { it.id })
            val playback = value(server.presentationView(PresentationBoardViewQuery(ref, "turntable", playback = true)))
            val snapshot = checkNotNull(playback.playback)
            assertEquals(120L, snapshot.tick)
            assertEquals(PresentationPlaybackState.PAUSED, snapshot.state)
            val moved =
                value(
                    server.presentationPlayback(
                        PresentationPlaybackWire(snapshot.ref, "seek", snapshot.stateRevision, 160),
                    ),
                )
            assertEquals(160L, moved.tick)
            val stale =
                server
                    .presentationPlayback(PresentationPlaybackWire(snapshot.ref, "pause", snapshot.stateRevision))
                    .get(20, TimeUnit.SECONDS)
            assertEquals("PLAYBACK_STATE_STALE", stale.diagnostics.single().code)
            value(server.presentationPlayback(PresentationPlaybackWire(snapshot.ref, "close", moved.stateRevision)))

            val catalogue = checkNotNull(opened.catalogue)
            val file = Path.of(catalogue)
            Files.writeString(file, Files.readString(file).replace("Ring lighting review", "Ring review"))
            val current = value(server.openPresentationProject(OpenProject(project.toUri())))
            assertNotEquals(opened.workspace.revision, current.workspace.revision)
            val oldPage = server.projectStoryboards(query).get(20, TimeUnit.SECONDS)
            assertEquals("workspace.revision", oldPage.diagnostics.single().code)
        }
    }

    private fun review(workspace: Path = temp.toRealPath()): Path {
        val path = Files.createDirectories(workspace.resolve("src/main/storyboards/lighting"))
        Files.writeString(
            path.parent.resolve("library.yaml"),
            """
            schemaVersion: 2
            library: {id: atelier, title: Atelier}
            modules:
              - {id: lights, title: Lighting}
            boards:
              - moduleId: lights
                id: ring
                version: "1.0"
                title: Ring lighting review
                subject: {namespace: atelier, id: ring, version: "1.0"}
                type: technical-design
                aspect: design
                document: lighting/board.yaml
            """.trimIndent(),
        )
        Files.writeString(
            path.resolve("board.yaml"),
            """
            schemaVersion: 3
            metadata: {id: ring}
            panels: [{id: hero}, {id: turntable}]
            timing:
              mode: timed
              ticksPerSecond: 240
              holds:
                - {panel: hero, seconds: "1/2"}
                - {panel: turntable, seconds: "1/2"}
            """.trimIndent(),
        )
        return workspace
    }

    private fun <T> value(future: CompletableFuture<WorkflowReply<T>>): T =
        future.get(20, TimeUnit.SECONDS).let { reply ->
            checkNotNull(reply.value) { reply.diagnostics.joinToString { "${it.code}: ${it.message}" } }
        }

    private fun assertDiagnostic(
        code: String,
        future: CompletableFuture<out WorkflowReply<*>>,
    ) {
        val result = future.get(20, TimeUnit.SECONDS)
        assertNull(result.value)
        assertEquals(code, result.diagnostics.single().code)
    }
}
