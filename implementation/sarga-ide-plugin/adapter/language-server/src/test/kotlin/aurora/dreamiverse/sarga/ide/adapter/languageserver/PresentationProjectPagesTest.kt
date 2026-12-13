package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationBoardRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationCreativeClientApi
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationInstallationRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationPlaybackCommand
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationPlaybackRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationSessionRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationWorkspaceSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardCatalogueLocation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardCatalogueModule
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardTickRange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.google.gson.Gson
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class PresentationProjectPagesTest {
    @TempDir
    lateinit var temp: Path

    @Test
    fun keepsContinuationBoundToTheSameWorkspaceHostCatalogueAndEntrySet() {
        val project = temp.toRealPath()
        val file = Files.createDirectories(project.resolve("src/main/storyboards")).resolve("library.yaml")
        Files.writeString(file, "schemaVersion: 2\nlibrary: {id: atelier, title: Atelier}\nboards: []\n")
        SargaClientComposition().use { composition ->
            SargaWorkspaceService(composition.project, changed = {}).use { workspaces ->
                val workspace = value(workspaces.openPresentation(project.toUri())).workspace
                val session = PresentationSessionRef(workspace, "0.1.0", "a".repeat(64), "editor-one")
                val location =
                    StoryboardCatalogueLocation(
                        listOf(StoryboardCatalogueModule("art", "Art"), StoryboardCatalogueModule("art/lights", "Lighting")),
                        "technical-design",
                        "1.0",
                    )
                val first = summary(session, "ring").copy(title = "Lighting Review", catalogueLocation = location)
                val second = summary(session, "turntable").copy(title = first.title, catalogueLocation = location)
                val secondPage = Page(listOf(second), null, "atelier-v2")
                var response: Result<Page<StoryboardView>> = Result.success(secondPage)
                // Pause the provider boundary at a deterministic point before the page is published.
                var afterSecondPage: () -> Unit = {}
                val provider =
                    object : PresentationCreativeClientApi by composition.presentation {
                        override fun boards(
                            workspace: WorkspaceRef,
                            cursor: String?,
                        ): Result<Page<StoryboardView>> {
                            assertEquals(session.workspace, workspace)
                            if (cursor == null) return Result.success(Page(listOf(first), "next-board", "atelier-v2"))
                            afterSecondPage()
                            return response
                        }
                    }
                val pages = PresentationProjectPages(workspaces, provider)
                val request = ProjectViewQuery(workspace)
                val initial = value(pages.read(request) {})
                val continuation = checkNotNull(initial.next)
                assertNotEquals("next-board", continuation)
                assertEquals(listOf(first), initial.items)
                val following = request.copy(cursor = continuation)
                val valid = value(pages.read(following) {})
                assertEquals(listOf(second), valid.items)
                assertNull(valid.next)
                assertFailure("project.view-cursor", pages.read(request.copy(cursor = "next-board")) {})

                val foreign = summary(session.copy(workspace = workspace.copy(revision = 8)), "turntable")
                val restarted = summary(session.copy(hostGeneration = "editor-two"), "turntable")
                val replacement = checkNotNull(second.presentationBoard).copy(catalogueRevision = "atelier-v3")
                for (stale in listOf<Page<StoryboardView>>(
                    Page(listOf(foreign), null, "atelier-v2"),
                    Page(listOf(restarted), null, "atelier-v2"),
                    Page(listOf(first, restarted), null, "atelier-v2"),
                    Page(listOf(second.copy(presentationBoard = replacement)), null, "atelier-v3"),
                    Page(listOf(second.copy(presentationBoard = null)), null, "atelier-v2"),
                    Page(listOf(second, second), null, "atelier-v2"),
                    Page(listOf(first), null, "atelier-v2"),
                    Page(emptyList(), "one-more", "atelier-v2"),
                    Page(listOf(second), "next-board", "atelier-v2"),
                )) {
                    response = Result.success(stale)
                    assertFailure("project.view-cursor", pages.read(following) {})
                }

                response = workspaceFailure("PRESENTATION_CATALOGUE_CHANGED", "Refresh the reviewed catalogue.")
                assertFailure("PRESENTATION_CATALOGUE_CHANGED", pages.read(following) {})
                response = Result.success(secondPage)
                afterSecondPage = {
                    Files.writeString(file, Files.readString(file).replace("title: Atelier", "title: Atelier review"))
                }
                assertFailure("workspace.revision", pages.read(following) {})
                val updated = value(workspaces.openPresentation(project.toUri())).workspace
                assertNotEquals(workspace, updated)
                assertFailure("workspace.revision", pages.read(following) {})
                assertFailure("project.view-cursor", pages.read(following.copy(workspace = updated)) {})
            }
        }
    }

    @Test
    fun keepsTheExactPlaybackMutationInTheWireCommand() {
        val workspace = WorkspaceRef("atelier", temp.toRealPath().toUri(), 1)
        val session = PresentationSessionRef(workspace, "0.1.0", "a".repeat(64), "editor-one")
        val board =
            PresentationBoardRef(session, "atelier/lights/ring/1.0", "atelier-v2", "b".repeat(64), "c".repeat(64))
        val playback = PresentationPlaybackRef(board, "d".repeat(64), "ring-review")
        val request = PresentationPlaybackWire(playback, "snapshot", "2:playing")
        val loop = StoryboardTickRange(120, 240)
        val commands =
            mapOf(
                request to PresentationPlaybackCommand.Snapshot,
                request.copy(kind = "play") to PresentationPlaybackCommand.Play,
                request.copy(kind = "pause") to PresentationPlaybackCommand.Pause,
                request.copy(kind = "close") to PresentationPlaybackCommand.Close,
                request.copy(kind = "clearLoop") to PresentationPlaybackCommand.ClearLoop,
                request.copy(kind = "seek", tick = 180) to PresentationPlaybackCommand.Seek(180),
                request.copy(kind = "seek", tick = 0) to PresentationPlaybackCommand.Seek(0),
                request.copy(kind = "step", next = false) to PresentationPlaybackCommand.Step(false),
                request.copy(kind = "step", next = true) to PresentationPlaybackCommand.Step(true),
                request.copy(kind = "setLoop", range = loop) to PresentationPlaybackCommand.SetLoop(loop),
            )
        for ((wire, command) in commands) assertEquals(command, wire.command())

        val incomplete =
            listOf(
                request.copy(kind = "seek"),
                request.copy(kind = "step", tick = 1),
                request.copy(kind = "setLoop", tick = 180),
                request.copy(kind = "start"),
                request.copy(kind = "Snapshot"),
                request.copy(kind = ""),
            )
        for (wire in incomplete) assertNull(wire.command(), wire.kind)
        val gson = Gson()
        val emptyLoop = gson.toJsonTree(request.copy(kind = "setLoop", range = loop)).asJsonObject
        emptyLoop.getAsJsonObject("range").addProperty("endExclusive", loop.start)
        val invalidLoop = gson.fromJson(emptyLoop, PresentationPlaybackWire::class.java)
        assertNull(invalidLoop.command())
    }

    @Test
    fun offersAnAuthoredBoardOnlyWhenTheCurrentCatalogueIdentifiesItExactlyOnce() {
        val workspace = WorkspaceRef("atelier", temp.toRealPath().toUri(), 1)
        val installation = PresentationInstallationRef("0.1.0", "a".repeat(64), true)
        val snapshot =
            PresentationWorkspaceSnapshot(
                workspace,
                workspace.root.resolve("library.yaml"),
                null,
                installation,
                emptyList(),
            )
        val session = PresentationSessionRef(workspace, installation.version, installation.manifestDigest, "editor-one")
        val first = summary(session, "ring")
        val selected = summary(session, "turntable")
        val board = selected.board.uri
        SargaClientComposition().use { composition ->
            SargaWorkspaceService(composition.project, changed = {}).use { workspaces ->
                val complete = Result.success(Page(listOf(selected), null, "atelier-v2"))
                var leading = Page(listOf(first), "next-board", "atelier-v2")
                var following: Result<Page<StoryboardView>> = complete
                val visited = mutableListOf<String?>()
                val provider =
                    object : PresentationCreativeClientApi by composition.presentation {
                        override fun boards(
                            workspace: WorkspaceRef,
                            cursor: String?,
                        ): Result<Page<StoryboardView>> {
                            assertEquals(session.workspace, workspace)
                            visited.add(cursor)
                            return if (cursor == null) Result.success(leading) else following
                        }
                    }
                val actions = WorkspaceActionCatalogue(ExecutionActionChoices(workspaces, composition), provider)
                val exact = actions.presentationViews(snapshot, board)
                assertEquals(listOf("storyboard.gallery", "storyboard.open-board"), exact.map { it.id })
                val choice =
                    exact
                        .last()
                        .candidates
                        .single()
                        .workflow
                assertEquals(selected.presentationBoard, choice?.presentationBoard)
                assertEquals(workspace, choice?.presentationWorkspace)
                assertEquals(listOf(null, "next-board"), visited)

                val changedCatalogue = selected.withCatalogue("atelier-v3")
                val moved = summary(session.copy(workspace = workspace.copy(revision = 2)), "turntable")
                val restarted = summary(session.copy(hostGeneration = "editor-two"), "turntable")
                val otherVersion = summary(session.copy(presentationRevision = "0.2.0"), "turntable")
                val otherDigest = summary(session.copy(manifestDigest = "b".repeat(64)), "turntable")
                val invalid =
                    listOf(
                        Page(listOf(selected, selected), null, "atelier-v2") to complete,
                        Page(listOf(selected), "next-board", "atelier-v2") to complete,
                        Page<StoryboardView>(emptyList(), "next-board", "atelier-v2") to complete,
                        Page(listOf(moved), null, "atelier-v2") to complete,
                        Page(listOf(otherVersion), null, "atelier-v2") to complete,
                        Page(listOf(otherDigest), null, "atelier-v2") to complete,
                        Page(listOf(changedCatalogue), null, "atelier-v2") to complete,
                        leading to Result.success(Page(listOf(changedCatalogue), null, "atelier-v3")),
                        leading to Result.success(Page(listOf(restarted), null, "atelier-v2")),
                        leading to Result.success(Page(listOf(selected), "next-board", "atelier-v2")),
                        leading to
                            Result.success(
                                Page(listOf(selected.copy(presentationBoard = null)), null, "atelier-v2"),
                            ),
                        Page(listOf(selected), "next-board", "atelier-v2") to
                            workspaceFailure("PRESENTATION_CATALOGUE_CHANGED", "The authored catalogue changed."),
                    )
                for ((firstPage, secondPage) in invalid) {
                    leading = firstPage
                    following = secondPage
                    assertEquals(listOf("storyboard.gallery"), actions.presentationViews(snapshot, board).map { it.id })
                }

                visited.clear()
                for (resource in listOf(null, snapshot.catalogue, workspace.root.resolve("turntable.png"))) {
                    assertEquals(
                        listOf("storyboard.gallery"),
                        actions.presentationViews(snapshot, resource).map { it.id },
                    )
                }
                val unavailable = actions.presentationViews(snapshot.copy(installation = null), board).single()
                assertEquals("PRESENTATION_PIN_NOT_INSTALLED", unavailable.diagnostic?.code)
                assertEquals(unavailable.diagnostic, unavailable.candidates.single().diagnostic)
                val warning = workspaceFailure("PRESENTATION_PIN_INVALID", "Review the catalogue pin.").diagnostics
                val invalidPin = actions.presentationViews(snapshot.copy(problems = warning), board).single()
                assertEquals(warning.single(), invalidPin.diagnostic)
                assertEquals(warning.single(), invalidPin.candidates.single().diagnostic)
                assertEquals(emptyList<String?>(), visited)
            }
        }
    }

    private fun StoryboardView.withCatalogue(revision: String): StoryboardView =
        copy(presentationBoard = checkNotNull(presentationBoard).copy(catalogueRevision = revision))

    private fun summary(
        session: PresentationSessionRef,
        name: String,
    ): StoryboardView {
        val ref = PresentationBoardRef(session, "atelier/lights/$name/1.0", "atelier-v2")
        val file = session.workspace.root.resolve("src/main/storyboards/$name/board.yaml")
        val board = ArtefactRef(file, "yaml", "saved-$name", null, null, null)
        return StoryboardView(board, name, "atelier-v2", emptyList(), emptyList(), presentationBoard = ref)
    }

    private fun <T> value(result: Result<T>): T = (result as Result.Success<T>).value

    private fun assertFailure(
        code: String,
        result: Result<*>,
    ) = assertEquals(code, assertInstanceOf(Result.Failure::class.java, result).diagnostics.single().code)
}
