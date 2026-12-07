package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.net.URI
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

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

    @Test
    fun rejectsADifferentCourseEntryOnTheNextBuildActionPage() {
        val actions = collect(captured.items("all").toList())
        val action = actions.single { it.id == "unreal-package-course" }
        val source = courseSource()
        val selection = SdkBuildSourceSelection(source, null, ":course", target.graphFingerprint)
        val first = sourcePage(source, action)
        val later = first.deepCopy()
        (later.required("sourceSelection").required("entry") as ObjectNode).put("roleId", "dedicated-server")

        selection.accept(first)
        selection.accept(first.deepCopy())
        val failure = assertThrows(IllegalArgumentException::class.java) { selection.accept(later) }
        assertEquals("Sarga changed the selected source while paging build actions.", failure.message)
    }

    @ParameterizedTest
    @ValueSource(strings = ["target", "sourceChanged", "ambiguous", "outsideTarget"])
    fun leavesUnsupportedCourseSourceStatesWithoutAnEntry(state: String) {
        val action = collect(captured.items("all").toList()).single { it.id == "unreal-package-course" }
        val source = courseSource()
        val selection = SdkBuildSourceSelection(source, null, ":course", target.graphFingerprint)
        val page = sourcePage(source, action)
        val record = page.required("sourceSelection") as ObjectNode
        record.put("state", state)
        record.remove("entry")

        assertNull(selection.bind(listOf(action)))
        selection.accept(page)
        assertNull(selection.bind(listOf(action)))
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "uri", "revision", "targetId", "graphRevision", "sourceSha256",
            "actionId", "variantId", "inputRevision", "entryId", "roleId",
        ],
    )
    fun refusesToRebindTheCourseEntryWhenItsIdentityChanges(field: String) {
        val action = collect(captured.items("all").toList()).single { it.id == "unreal-package-course" }
        val source = courseSource()
        val selection = SdkBuildSourceSelection(source, Range(0, 0), ":course", target.graphFingerprint)
        val page = sourcePage(source, action)
        val record = page.required("sourceSelection") as ObjectNode
        val owner = if (record.has(field)) record else record.required("entry") as ObjectNode
        owner.put(field, if (field == "uri") "file:///course/src/main/sarga/example/Support.sarga" else "changed")
        selection.accept(page)

        assertThrows(IllegalArgumentException::class.java) { selection.bind(listOf(action)) }
    }

    @ParameterizedTest
    @ValueSource(strings = ["legacy action", "different native role"])
    fun refusesToAttachASourceEntryToAnIneligibleBuildAction(reason: String) {
        val action = collect(captured.items("all").toList()).single { it.id == "unreal-package-course" }
        val source = courseSource()
        val selection = SdkBuildSourceSelection(source, null, ":course", target.graphFingerprint)
        val foreign =
            if (reason == "legacy action") {
                action.copy(native = null)
            } else {
                action.copy(roles = action.roles + "server", native = checkNotNull(action.native).copy(role = "server"))
            }
        selection.accept(sourcePage(source, action))

        val diagnostic = assertThrows(IllegalArgumentException::class.java) { selection.bind(listOf(foreign)) }
        assertEquals("Sarga returned an entry or role the selected build does not declare.", diagnostic.message)
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun retainsTheExactCourseEntryWhenItsOptionalLocationIsAbsent(explicitNull: Boolean) {
        val action = collect(captured.items("all").toList()).single { it.id == "unreal-package-course" }
        val source = courseSource()
        val selection = SdkBuildSourceSelection(source, null, ":course", target.graphFingerprint)
        val page = sourcePage(source, action)
        if (explicitNull) (page.required("sourceSelection").required("entry") as ObjectNode).putNull("location")
        selection.accept(page)

        val entry = checkNotNull(selection.bind(listOf(action)))
        assertEquals(action, entry.build)
        assertEquals(checkNotNull(action.native).entryIds.single(), entry.entryId)
        assertEquals(action.roles.single(), entry.role)
        assertNull(entry.location)
    }

    private fun courseSource(): SourceSnapshot =
        SourceSnapshot(
            target,
            URI("file:///course/src/main/sarga/example/Course.sarga"),
            1,
            "    val calls = UnrealAuthoringCalls(InvocationRecorder { call ->",
        )

    private fun sourcePage(
        source: SourceSnapshot,
        action: BuildAction,
    ): ObjectNode {
        val digest =
            HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(source.text.encodeToByteArray()))
        val page = sdkIdeJson.createObjectNode()
        val record = page.putObject("sourceSelection")
        record.put("uri", source.uri.toASCIIString())
        record.put("revision", source.version.toString())
        record.put("state", "entry")
        record.put("targetId", ":course")
        record.put("graphRevision", target.graphFingerprint)
        record.put("sourceSha256", digest)
        record
            .putObject("entry")
            .put("actionId", action.id)
            .put("variantId", action.variant)
            .put("inputRevision", action.inputRevision)
            .put("entryId", checkNotNull(action.native).entryIds.single())
            .put("roleId", action.roles.single())
        return page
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
