package aurora.dreamiverse.sarga.ide.contract.shared.contracts

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.net.URI

class SharedContractsTest {
    private val workspace = WorkspaceRef("review-film", URI.create("file:///projects/review-film"), 12L)
    private val reference = TargetRef(workspace, ":animation", "review", "sarga", "graph-12", SourceDialect.KOTLIN)
    private val target = TargetModel(
        reference,
        listOf(workspace.root.resolve("review-film/animation/src/main/sarga")),
        emptyList(),
        emptyList(),
        listOf("preview"),
        CapabilitySet(setOf("authoring"), emptyMap(), "graph-12"),
    )

    @Test
    fun `a different target preserves the project syntax`() {
        val delivery = target.copy(ref = reference.copy(target = "delivery"))
        val project = ProjectSnapshot(workspace, SourceDialect.KOTLIN, listOf(target, delivery), reference, emptyList())

        assertEquals(SourceDialect.KOTLIN, project.copy(active = delivery.ref).dialect)
        assertEquals(listOf(SourceDialect.KOTLIN, SourceDialect.KOTLIN), project.targets.map { it.ref.dialect })
    }

    @Test
    fun `rejects mixed dialect targets and stale selected targets`() {
        val javaTarget = target.copy(ref = reference.copy(dialect = SourceDialect.JAVA))
        assertThrows<IllegalArgumentException> {
            ProjectSnapshot(workspace, SourceDialect.KOTLIN, listOf(target, javaTarget), reference, emptyList())
        }
        assertThrows<IllegalArgumentException> {
            ProjectSnapshot(workspace, SourceDialect.KOTLIN, listOf(target), reference.copy(target = "unloaded"), emptyList())
        }
    }

    @Test
    fun keepsAnImportedWorkspaceWithNoCurrentTargetsAndItsDiagnostic() {
        val failure = Diagnostic("missing-graph", "error", "Preview graph is unavailable.", null, null, null)
        val project = ProjectSnapshot(workspace, SourceDialect.KOTLIN, emptyList(), null, listOf(failure))

        assertNull(project.active)
        assertEquals(emptyList<TargetModel>(), project.targets)
        assertEquals(workspace, project.workspace)
        assertEquals(listOf(failure), project.problems)
    }

    @Test
    fun rejectsTargetsFromThePreviousWorkspaceRevision() {
        val previous = workspace.copy(revision = workspace.revision - 1)
        val staleTarget = target.copy(ref = reference.copy(workspace = previous))

        val failure =
            assertThrows<IllegalArgumentException> {
                ProjectSnapshot(workspace, SourceDialect.KOTLIN, listOf(staleTarget), null, emptyList())
            }

        assertEquals(
            "All targets must belong to this workspace revision and inherit its project dialect.",
            failure.message,
        )
    }

    @Test
    fun `rejects invalid half open ranges and permits insertion at a single offset`() {
        assertThrows<IllegalArgumentException> { Range(-1, 0) }
        assertThrows<IllegalArgumentException> { Range(4, 3) }
        assertEquals(4, Range(4, 4).end)
    }

    @Test
    fun `keeps file changes independent of byte array mutation`() {
        val original = "val review = true\n".toByteArray()
        val exactContent = original.copyOf()
        val change = FileChange(workspace.root.resolve("Review.sarga"), null, Bytes(original))

        original[0] = 0
        change.after.toByteArray()[0] = 0

        assertArrayEquals(exactContent, change.after.toByteArray())
        assertEquals(Bytes(exactContent), change.after)
        assertEquals(Bytes(exactContent).hashCode(), change.after.hashCode())
        assertNotEquals(Bytes("val review = false\n".toByteArray()), change.after)
        assertNotEquals(change.after, exactContent)
    }

    @Test
    fun `retains detailed diagnostics in an operation failure`() {
        val diagnostic = Diagnostic("missing-library", "error", "Scene library is unavailable.", null, null, null)
        val nativeDiagnostics = mutableListOf(diagnostic)

        val failed: Result<Nothing> = Result.failure(nativeDiagnostics)
        nativeDiagnostics.clear()

        assertEquals(Result.Failure(listOf(diagnostic)), failed)
        assertEquals(Result.Success(reference), Result.success(reference))
    }

    @Test
    fun aFrameSelectionUsesTheSameHalfOpenBoundsAsTheNativeTimeline() {
        val film = MediaTimebase("lotus-orbit-24fps", "frames", 1, 24)
        val shot = MediaRange(film.unit, 24, 72)
        val outcome =
            MediaFrameOutcome(
                shot,
                "failed",
                null,
                listOf(
                    Diagnostic("PIPELINE_START", "error", "The frame producer failed.", null, null, null),
                ),
            )

        assertEquals(2L, (outcome.range.endExclusive - outcome.range.start) * film.numerator / film.denominator)
        assertEquals("PIPELINE_START", outcome.diagnostics.single().code)
        assertNull(outcome.receipt)
        assertThrows<IllegalArgumentException> { film.copy(timelineId = "") }
        assertThrows<IllegalArgumentException> { film.copy(unit = "seconds") }
        assertThrows<IllegalArgumentException> { film.copy(numerator = 0) }
        assertThrows<IllegalArgumentException> { film.copy(denominator = 0) }
        assertThrows<IllegalArgumentException> { shot.copy(unit = "seconds") }
        val preRoll = MediaRange(film.unit, -2, 9)
        assertEquals(11L, preRoll.endExclusive - preRoll.start)
        assertThrows<IllegalArgumentException> { MediaRange("samples", -1, 9) }
        assertThrows<IllegalArgumentException> { MediaRange("ticks", -1, 9) }
        assertThrows<IllegalArgumentException> { shot.copy(endExclusive = shot.start) }
    }
}
