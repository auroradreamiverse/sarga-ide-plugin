package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.net.URI
import java.nio.file.Path

/** Replays the installed SDK's one-row Course pages at the build-action protocol boundary. */
class SdkBuildCatalogueTest {
    private val captured =
        checkNotNull(javaClass.getResourceAsStream("/sdk-build-catalogues/course-pages.json")).use {
            sdkIdeJson.readTree(it)
        }
    private val target =
        TargetRef(
            WorkspaceRef("course", URI("file:///course/"), 1),
            ":",
            "course",
            "recorded-sarga",
            "course-build-review",
            SourceDialect.KOTLIN,
        )

    @Test
    fun keepsTheRealBuildActionsAndTheirReviewIdentitiesAcrossPages() {
        val all = collect(captured.items("all").toList())
        val development = collect(captured.items("development").toList(), "development")
        assertEquals(listOf("compile", "unreal-generate-course", "unreal-package-course"), all.map { it.id })
        assertEquals(all.filter { it.variant == "development" }, development)
        val packageCourse = development.last()
        assertEquals(listOf("compile", "cook", "stage", "package"), packageCourse.stages)
        assertEquals(listOf("project"), checkNotNull(packageCourse.native).inputIds)
        assertEquals(listOf(":course-play"), checkNotNull(packageCourse.native).entryIds)
        assertEquals(listOf("editor"), packageCourse.roles)
    }

    @Test
    fun providesDestinationBoundIdentitiesOnEveryPage() {
        val pages = captured.items("development").toList()
        val desktop = collect(pages, "development", "desktop-packaged")
        val tablet = collect(pages, "development", "android:emulator:sarga-tablet")

        assertEquals(desktop.map { it.id }, tablet.map { it.id })
        assertTrue(desktop.zip(tablet).all { (left, right) -> left.selectionFingerprint != right.selectionFingerprint })
    }

    @Test
    fun rejectsLaterActionsFromADifferentCatalogueRevision() {
        val pages = captured.items("all").toList()
        val filteredRevision =
            captured
                .items("development")
                .first()
                .required("revision")
                .textValue()
        (pages[1] as ObjectNode).put("revision", filteredRevision)
        val failure = assertThrows(IllegalArgumentException::class.java) { collect(pages) }
        assertEquals("Sarga changed the build action catalogue while paging.", failure.message)
    }

    @ParameterizedTest
    @ValueSource(strings = ["null", "0", "false", "{}", "[]", "\"\""])
    fun rejectsAMalformedContinuationInsteadOfReturningAPartialCatalogue(cursor: String) {
        val page = captured.items("all").first() as ObjectNode
        page.replace("nextCursor", sdkIdeJson.readTree(cursor))
        val failure = assertThrows(IllegalArgumentException::class.java) { collect(listOf(page)) }
        assertEquals("Sarga did not return nextCursor.", failure.message)
    }

    @Test
    fun rejectsARepeatedCursor() {
        val pages = captured.items("all").toList()
        (pages[1] as ObjectNode).replace("nextCursor", pages.first().required("nextCursor"))
        val failure = assertThrows(IllegalArgumentException::class.java) { collect(pages.take(2)) }
        assertEquals("Sarga repeated a build action cursor.", failure.message)
    }

    @Test
    fun rejectsAnActionOutsideTheRequestedVariant() {
        val pages = captured.items("development").toList()
        (pages.last() as ObjectNode).replace("items", captured.items("all").first().items("items"))
        val failure = assertThrows(IllegalArgumentException::class.java) { collect(pages, "development") }
        assertEquals("Sarga returned a build action for another variant.", failure.message)
    }

    @Test
    fun rejectsDuplicateApprovedActionsAcrossPages() {
        val pages = captured.items("all").toList()
        (pages.last() as ObjectNode).replace("items", pages.first().items("items"))
        val failure = assertThrows(IllegalArgumentException::class.java) { collect(pages) }
        assertEquals("Sarga repeated a build action.", failure.message)
    }

    @ParameterizedTest
    @ValueSource(strings = ["empty", "blank", "missing action revision"])
    fun refusesBuildActionsWithoutAReviewableRoleAndIdentity(reason: String) {
        val first = captured.items("all").first() as ObjectNode
        val row = first.items("items").single() as ObjectNode
        when (reason) {
            "empty" -> row.putArray("roleIds")
            "blank" -> row.putArray("roleIds").add(" ")
            else -> row.put("inputRevision", "")
        }

        assertThrows(IllegalArgumentException::class.java) { collect(listOf(first)) }
    }

    @Test
    fun refusesToConvertAnIntegerIntoACourseBuildRole() {
        val first = captured.items("all").first() as ObjectNode
        (first.items("items").single() as ObjectNode).putArray("roleIds").add(42)

        val rejected = assertThrows(IllegalStateException::class.java) { collect(listOf(first)) }

        assertEquals("Sarga returned a non-text value in roleIds.", rejected.message)
    }

    @Test
    fun preservesTheNativeDenialWhenAReviewedBuildCatalogueExpiresDuringPaging() {
        val initial = captured.items("development").first()
        val diagnostics = listOf(sdkDiagnostic("STALE_SELECTION", "The Course build catalogue changed."))
        val requests = mutableListOf<Map<String, Any>>()
        val failed =
            SdkBuildCatalogue().list({ _, payload ->
                requests.add(payload)
                if (requests.size == 1) Result.success(initial) else Result.failure(diagnostics)
            }, target, Path.of(target.workspace.root), "development") as Result.Failure

        assertEquals(diagnostics, failed.diagnostics)
        assertEquals(2, requests.size)
        assertEquals(sdkIdeText(initial, "nextCursor"), requests.last()["cursor"])
    }

    private fun collect(
        pages: List<JsonNode>,
        variant: String? = null,
        destinationId: String? = null,
    ): List<BuildAction> {
        val remaining = ArrayDeque(pages)
        var cursor: String? = null
        val catalogue =
            SdkBuildCatalogue().list({ operation, payload ->
                assertEquals("build.actions.list", operation)
                val selection =
                    listOfNotNull(
                        variant?.let { "variantId" to it },
                        cursor?.let { "cursor" to it },
                        destinationId?.let { "destinationId" to it },
                    ).toMap()
                assertEquals(selection, payload)
                val page = remaining.removeFirst()
                cursor = page.path("nextCursor").textValue()
                Result.success(page)
            }, target, Path.of(target.workspace.root), variant, destinationId)
        assertEquals(0, remaining.size)
        return (catalogue as Result.Success).value
    }
}
