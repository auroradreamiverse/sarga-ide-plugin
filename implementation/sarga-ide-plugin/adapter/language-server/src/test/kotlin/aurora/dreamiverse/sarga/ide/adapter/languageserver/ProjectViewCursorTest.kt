package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class ProjectViewCursorTest {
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
}
