package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactProjectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import java.security.MessageDigest
import java.util.HexFormat
import java.util.jar.JarFile
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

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
    fun pagesTwoDeclarationsOfTheSameVerifiedCoursePlanWithoutChangingItsIdentity() {
        val original = archivedCourse()
        val modifiedIndex = index(original)
        val entries = modifiedIndex.withArray("entries")
        val review = (entries[0] as ObjectNode).deepCopy().put("target", ":course-review")
        entries.add(review)
        val archive = rewriteIndex(original, sdkIdeJson.writeValueAsBytes(modifiedIndex))
        val query = ArtefactProjectionQuery(archive.ref, "planDeclarations", limit = 1)

        val first = (SdkPlanArchiveIndex.project(query, archive) as Result.Success).value.projection
        val firstPage = checkNotNull(first)
        val continued = query.copy(cursor = checkNotNull(firstPage.nextCursor))
        assertTrue(SdkPlanArchiveIndex.continues(continued))
        val second = (SdkPlanArchiveIndex.project(continued, archive) as Result.Success).value.projection
        val secondPage = checkNotNull(second)
        val play = firstPage.items.single()
        val preview = secondPage.items.single()
        assertEquals(":course-play", play.id)
        assertEquals(":course-review", preview.id)
        assertEquals(play.relativeLocator, preview.relativeLocator)
        assertEquals(play.digest, preview.digest)
        assertEquals(firstPage.revision, secondPage.revision)
        assertNull(secondPage.nextCursor)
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

    @ParameterizedTest
    @ValueSource(strings = ["0", "3", "1.5", "\"1\"", "true", "4294967297", "null"])
    fun requiresAnExactSupportedIndexVersion(version: String) {
        val retained = archivedCourse()
        val index = index(retained)
        index.set<ObjectNode>("version", sdkIdeJson.readTree(version))
        val changed = rewriteIndex(retained, sdkIdeJson.writeValueAsBytes(index))

        val problem =
            assertThrows(IllegalArgumentException::class.java) {
                SdkPlanArchiveIndex.project(ArtefactProjectionQuery(changed.ref, "planDeclarations"), changed)
            }

        assertEquals("The saved archive uses an unsupported declaration index.", problem.message)
    }

    @ParameterizedTest
    @CsvSource(
        "different member,Invalid archived plan member.",
        "wrong member type,Invalid archived plan member.",
        "escaped member,Invalid archived plan member.",
        "malformed digest,Invalid archived plan digest.",
    )
    fun refusesInvalidDeclarationMetadataFromAPackagedCourse(
        indexProblem: String,
        message: String,
    ) {
        val retained = archivedCourse()
        val index = index(retained)
        val declaration = index.items("entries").single() as ObjectNode
        when (indexProblem) {
            "different member" -> declaration.put("path", "META-INF/sarga/other/course.splan")
            "wrong member type" -> declaration.put("path", "META-INF/sarga/plans/course.json")
            "escaped member" -> declaration.put("path", "META-INF/sarga/plans/../course.splan")
            else -> declaration.put("sha256", "course")
        }
        val changed = rewriteIndex(retained, sdkIdeJson.writeValueAsBytes(index))

        val problem =
            assertThrows(IllegalArgumentException::class.java) {
                SdkPlanArchiveIndex.project(ArtefactProjectionQuery(changed.ref, "planDeclarations"), changed)
            }

        assertEquals(message, problem.message)
    }

    @Test
    fun rejectsAnArchiveWithoutItsDeclarationIndex() {
        val changed = rewriteIndex(archivedCourse(), null)
        val problem =
            assertThrows(IllegalStateException::class.java) {
                SdkPlanArchiveIndex.project(ArtefactProjectionQuery(changed.ref, "planDeclarations"), changed)
            }
        assertEquals("The saved archive has no declaration index.", problem.message)
    }

    @ParameterizedTest
    @ValueSource(ints = [0, OVERSIZED_INDEX_BYTES])
    fun rejectsAnEmptyOrOversizedDeclarationIndex(bytes: Int) {
        val changed = rewriteIndex(archivedCourse(), ByteArray(bytes))
        val problem =
            assertThrows(IllegalArgumentException::class.java) {
                SdkPlanArchiveIndex.project(ArtefactProjectionQuery(changed.ref, "planDeclarations"), changed)
            }
        assertEquals("Invalid plan archive index size.", problem.message)
    }

    @Test
    fun supportsTheVersionTwoDeclarationIndexWhenRebuildMetadataIsAbsent() {
        val archive = archivedCourse()
        val authored = index(archive).put("version", 2)
        (authored.items("entries").single() as ObjectNode).remove("rebuild")
        val versionTwo = rewriteIndex(archive, sdkIdeJson.writeValueAsBytes(authored))
        val query = ArtefactProjectionQuery(versionTwo.ref, "planDeclarations")

        val result = SdkPlanArchiveIndex.project(query, versionTwo) as Result.Success
        val declaration = checkNotNull(result.value.projection).items.single()

        assertEquals(":course-play", declaration.id)
        assertTrue(declaration.attributes.isEmpty())
        assertEquals(versionTwo.sources.single(), declaration.authored.single().uri)
        assertFalse(SdkPlanArchiveIndex.continues(query.copy(ref = query.ref.copy(format = "jvm-class-archive"))))
    }

    private fun index(view: ArtefactView): ObjectNode =
        JarFile(Path.of(view.ref.uri).toFile()).use { archive ->
            archive.getInputStream(archive.getJarEntry(INDEX)).use { sdkIdeJson.readTree(it) as ObjectNode }
        }

    private fun rewriteIndex(
        view: ArtefactView,
        contents: ByteArray?,
    ): ArtefactView {
        val changed = root.resolve("course-with-index-edit.jar")
        JarFile(Path.of(view.ref.uri).toFile()).use { original ->
            ZipOutputStream(Files.newOutputStream(changed)).use { archive ->
                for (member in original.entries()) {
                    if (member.name == INDEX) continue
                    archive.putNextEntry(ZipEntry(member.name))
                    original.getInputStream(member).use { it.copyTo(archive) }
                    archive.closeEntry()
                }
                if (contents != null) {
                    archive.putNextEntry(ZipEntry(INDEX))
                    archive.write(contents)
                    archive.closeEntry()
                }
            }
        }
        return view.copy(ref = view.ref.copy(uri = changed.toUri(), identity = artefactDigest(changed)))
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

    private companion object {
        const val INDEX = "META-INF/sarga/plans/index.json"
        const val OVERSIZED_INDEX_BYTES = 4_194_305
    }
}
