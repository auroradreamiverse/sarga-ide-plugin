package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class ProjectViewCursorTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun keepsTheCurrentTargetUntilItsProviderFinishesPaging() {
        val firstReceipt = Result.success(Page(listOf("course-descriptor"), "course-import-page", "course-receipts"))
        val continued = (ProjectViewPosition().advance(firstReceipt) as Result.Success).value
        assertEquals(
            ProjectViewPosition(0, "course-import-page", "course-receipts", setOf("course-import-page")),
            continued,
        )

        val lastReceipt = Result.success(Page(listOf("course-blender-import"), null, "course-receipts"))
        assertEquals(Result.Success(ProjectViewPosition(targetIndex = 1)), continued.advance(lastReceipt))
    }

    @Test
    fun rejectsExpiredRepeatedAndBlankProviderContinuations() {
        val firstReceipt = Result.success(Page(listOf("course-descriptor"), "course-import-page", "course-receipts"))
        val continued = (ProjectViewPosition().advance(firstReceipt) as Result.Success).value

        val replay = Result.success(Page(listOf("course-blender-import"), "course-import-page", "course-receipts"))
        val blank = Result.success(Page(listOf("course-blender-import"), " ", "course-receipts"))
        val moved = Result.success(Page(listOf("course-blender-import"), null, "new-course-receipts"))
        for (page in listOf(replay, blank, moved)) {
            val rejected = continued.advance(page) as Result.Failure
            assertEquals("project.view-cursor", rejected.diagnostics.single().code)
        }
    }

    @Test
    fun keepsExpiredProviderEvidenceAndSkipsUnrelatedTargetFailures() {
        val firstReceipt = Result.success(Page(listOf("course-descriptor"), "course-import-page", "course-receipts"))
        val continued = (ProjectViewPosition().advance(firstReceipt) as Result.Success).value
        val expired = workspaceFailure("artefact.cursor", "The Course Results cursor has expired.")
        val unavailable = workspaceFailure("sdk.unsupported", "The library has no Results provider.")

        assertEquals(expired, continued.advance(expired))
        assertEquals(Result.Success(ProjectViewPosition(targetIndex = 1)), continued.advance(unavailable))
        assertEquals(Result.Success(ProjectViewPosition(targetIndex = 1)), ProjectViewPosition().advance(expired))
    }

    @Test
    fun refusesToAdvanceAnotherViewsTokenAndKeepsItForTheOriginalView() {
        val pages = ProjectViewContinuations()
        val exact = selection()
        val position = ProjectViewPosition(targetIndex = 1)
        val (token, revision) = publish(pages, exact, position)
        val differences =
            listOf(
                exact.copy(kind = ProjectViewKind.STORYBOARDS),
                exact.copy(sourceFingerprint = "different-source"),
                exact.copy(query = exact.query.copy(workspace = exact.query.workspace.copy(revision = 8))),
            )
        for (different in differences) {
            assertNull(pages.position(token, different))
            val refused = pages.publish(token, different, null, ::Pair) as Result.Failure
            assertEquals("project.view-cursor", refused.diagnostics.single().code)
            assertEquals(position, pages.position(token, exact))
        }

        val finished = pages.publish(token, exact, null, ::Pair)
        assertEquals(Result.success(null to revision), finished)
        assertNull(pages.position(token, exact))
        assertEquals(
            "project.view-cursor",
            (pages.publish(token, exact, null, ::Pair) as Result.Failure).diagnostics.single().code,
        )
    }

    @Test
    fun replacesTheConsumedContinuationAndPreservesTheProjectViewRevision() {
        val pages = ProjectViewContinuations()
        val exact = selection()
        val before = ProjectViewPosition(targetIndex = 1, providerCursor = "descriptor-page")
        val after = ProjectViewPosition(targetIndex = 1, providerCursor = "scene-page")
        val (token, revision) = publish(pages, exact, before)
        val continued = pages.publish(token, exact, after, ::Pair) as Result.Success
        val (next, followingRevision) = continued.value
        assertEquals(revision, followingRevision)
        val replacement = checkNotNull(next)
        assertNotEquals(token, replacement)
        assertNull(pages.position(token, exact))
        assertEquals(after, pages.position(replacement, exact))
    }

    @Test
    fun expiresTheOldestAbandonedViewAndKeepsTheNewestContinuation() {
        val pages = ProjectViewContinuations()
        val exact = selection()
        val position = ProjectViewPosition(targetIndex = 1)
        val issued = List(129) { publish(pages, exact, position) }
        val (oldest, _) = issued.first()
        val (newest, revision) = issued.last()
        assertNull(pages.position(oldest, exact))
        assertNotNull(pages.position(issued[1].first, exact))
        assertEquals(position, pages.position(newest, exact))
        val expired = pages.publish(oldest, exact, null, ::Pair) as Result.Failure
        assertEquals("project.view-cursor", expired.diagnostics.single().code)
        assertEquals(Result.success(null to revision), pages.publish(newest, exact, null, ::Pair))
    }

    private fun selection(): ProjectViewSelection {
        val workspace = WorkspaceRef("course-review", root.toRealPath().toUri(), 7)
        return ProjectViewSelection(
            ProjectViewKind.RESULTS,
            ProjectViewQuery(workspace),
            null,
            emptyList(),
            emptyList(),
        )
    }

    private fun publish(
        pages: ProjectViewContinuations,
        selection: ProjectViewSelection,
        position: ProjectViewPosition,
    ): Pair<String, String> {
        val (token, revision) = (pages.publish(null, selection, position, ::Pair) as Result.Success).value
        return checkNotNull(token) to revision
    }
}
