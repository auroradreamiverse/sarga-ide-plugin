package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactProjectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import java.security.MessageDigest
import java.util.HexFormat
import java.util.jar.JarFile

class SdkPlanArchiveIndexTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun reconstructsTheRealCourseDeclarationAndVerifiesItsArchiveMember() {
        val view = archivedCourse()
        val query = ArtefactProjectionQuery(view.ref, "planDeclarations")
        val result = SdkPlanArchiveIndex.project(query, view) as Result.Success
        val projection = checkNotNull(result.value.projection)
        val plan = projection.items.single()
        assertTrue(result.value.reconstructed)
        assertEquals(":course-play", plan.id)
        assertEquals("reconstructed", plan.provenance)
        assertEquals("example.CoursePlan", plan.attributes["providerClass"])
        assertEquals(view.sources.single(), plan.authored.single().uri)
        assertNull(projection.nextCursor)
        JarFile(Path.of(view.ref.uri).toFile()).use { archive ->
            val stored = archive.getJarEntry(checkNotNull(plan.relativeLocator))
            val expected = archive.getInputStream(stored).use { it.readAllBytes() }
            val digest = MessageDigest.getInstance("SHA-256").digest(expected)
            assertEquals(plan.digest, HexFormat.of().formatHex(digest))
        }
    }

    @Test
    fun refusesApprovalForAnotherArchiveOrPageSize() {
        val view = archivedCourse()
        val query = ArtefactProjectionQuery(view.ref, "planDeclarations", limit = 2)
        val prefix = "archive-index-v1.${view.ref.identity}"
        for (cursor in listOf("$prefix.1.1", "$prefix.2.1", "$prefix.2.-2", "$prefix.2.over", "other.2.2")) {
            val selection = query.copy(cursor = cursor)
            assertEquals(cursor.startsWith("archive-index-v1."), SdkPlanArchiveIndex.continues(selection))
            val failure = SdkPlanArchiveIndex.project(selection, view) as Result.Failure
            assertEquals("artefact.projection-cursor", failure.diagnostics.single().code)
        }
        assertFalse(SdkPlanArchiveIndex.continues(query))
        assertFalse(SdkPlanArchiveIndex.continues(query.copy(kind = "jvmApi", cursor = "$prefix.2.2")))
        val pastEnd =
            assertThrows(IllegalArgumentException::class.java) {
                SdkPlanArchiveIndex.project(query.copy(cursor = "$prefix.2.2"), view)
            }
        assertEquals("The saved archive continuation is past the end of the index.", pastEnd.message)
    }

    @Test
    fun refusesAnOutOfRangeRequestAndAChangedArchive() {
        val view = archivedCourse()
        val query = ArtefactProjectionQuery(view.ref, "planDeclarations")
        for (invalid in listOf(query.copy(version = 2), query.copy(limit = 0), query.copy(limit = 101))) {
            val failure =
                assertThrows(IllegalArgumentException::class.java) { SdkPlanArchiveIndex.project(invalid, view) }
            assertEquals("Select a supported archive projection and page size.", failure.message)
        }
        Files.writeString(Path.of(view.ref.uri), "changed after review", APPEND)
        val failure = SdkPlanArchiveIndex.project(query, view) as Result.Failure
        assertEquals("artefact.modified", failure.diagnostics.single().code)
    }

    private fun archivedCourse(): ArtefactView {
        val course = root.resolve("course.jar")
        checkNotNull(javaClass.getResourceAsStream("/sdk-build-observations/plan.jar")).use { Files.copy(it, course) }
        val ref = ArtefactRef(course.toUri(), "sarga-plan-archive", artefactDigest(course), null, null, null)
        return ArtefactView(
            ref,
            emptyMap(),
            emptyList(),
            emptyList(),
            null,
            false,
            emptyList(),
            sources = listOf(URI("file:///course/src/main/sarga/example/Course.sarga")),
        )
    }
}
