package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestination
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestinationQuery
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

@EnabledOnOs(OS.LINUX, OS.MAC)
class SdkRunPlanningTest {
    @TempDir
    lateinit var root: Path

    private lateinit var replay: SdkRequestReplay
    private lateinit var planning: SdkRunPlanning
    private lateinit var opened: ObjectNode
    private lateinit var course: ObjectNode
    private lateinit var destinations: ObjectNode
    private lateinit var build: ArtefactRef
    private lateinit var request: LaunchRequest

    @BeforeEach
    fun loadTheCurrentCourseLaunchReceiptAndItsReview() {
        replay = SdkRequestReplay(root, "course")
        replay.announceSession("recorded-run-review")
        Files.writeString(
            replay.scope.root.resolve("sarga.project.json"),
            """{"targets":[{"id":":course"}]}""",
        )
        planning = SdkRunPlanning(replay.channel)
        opened = sdkObservationFixture("course-launch-receipt.json") as ObjectNode
        course = sdkObservationFixture("course-run-plan.json") as ObjectNode
        destinations = sdkObservationFixture("course-destinations.json") as ObjectNode
        val saved = opened.required("receipt")
        build =
            ArtefactRef(
                URI(sdkIdeText(saved, "uri")),
                sdkIdeText(saved, "format"),
                sdkIdeText(saved, "digest"),
                replay.target,
                null,
                null,
                sdkIdeText(saved, "receiptId"),
            )
        val target = replay.target
        request =
            LaunchRequest(
                target,
                build,
                "local-desktop",
                "jvm",
                null,
                null,
                emptyList(),
                emptyList(),
                false,
                ActionGrant(target.workspace, "run.review", true, build.identity, "reviewed-course"),
            )
    }

    @AfterEach
    fun stopTheReplayedHost() = replay.close()

    @Test
    fun reviewsTheExactCourseEntryRoleAndProfileWithoutStartingTheGame() {
        val selected = reviewed()
        assertEquals(":course-play", selected.entry)
        assertEquals("main", selected.role)
        assertEquals("local-desktop", selected.plan.destination.id)
        assertEquals(build, selected.plan.resolvedBuild)
        assertFalse(selected.plan.installRequired)
        val native = course.required("launchReceipt")
        assertEquals(sdkIdeText(native, "buildFingerprint"), selected.review.buildFingerprint)
        assertEquals(course.required("selection"), replay.payload(1))
        assertEquals(build.receiptId, sdkIdeText(replay.payload(0), "receiptId"))
        assertEquals(build.identity, sdkIdeText(replay.payload(0), "expectedDigest"))
        assertEquals(2L, replay.requestCount())
    }

    @Test
    fun pagesThroughDistinctReportedDestinationsAndKeepsTheExactBuildAndRole() {
        val rows = destinations.items("items")
        val first = page(rows.first()).put("nextCursor", "after-local")
        val second = page(rows.last())
        replay.respond("receipts.open", opened)
        replay.respond("run.destinations.list", first)
        replay.respond("run.destinations.list", second)
        val query = RunDestinationQuery(replay.target, build, entry = ":course-play", role = "main")
        val result = successes(planning.destinations(query))
        assertEquals(listOf("local-desktop", "desktop-standalone"), result.map { it.id })
        assertEquals("main", sdkIdeText(replay.payload(1), "roleId"))
        assertEquals(build.receiptId, sdkIdeText(replay.payload(1), "buildReceiptId"))
        assertFalse(replay.payload(1).has("cursor"))
        assertEquals("after-local", sdkIdeText(replay.payload(2), "cursor"))
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "cursor type",
            "blank cursor",
            "repeated cursor",
            "revision",
            "duplicate destination",
            "argument policy",
        ],
    )
    fun refusesIncompleteOrInconsistentDestinationPages(dimension: String) {
        val rows = destinations.items("items")
        val first = page(rows.first()).put("nextCursor", "after-local")
        val second = page(rows.last())
        when (dimension) {
            "cursor type" -> first.put("nextCursor", 7)
            "blank cursor" -> first.put("nextCursor", " ")
            "repeated cursor" -> second.put("nextCursor", "after-local")
            "revision" -> second.put("revision", "changed")
            "duplicate destination" -> second.putArray("items").add(rows.first())
            "argument policy" -> (second.items("items").single() as ObjectNode).put("acceptsArguments", "true")
        }
        replay.respond("run.destinations.list", first)
        replay.respond("run.destinations.list", second)
        assertThrows(IllegalArgumentException::class.java) {
            planning.destinations(RunDestinationQuery(replay.target))
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["omitted archive launch", "null archive launch", "entry not present"])
    fun omitsDestinationsOnlyWhenTheCurrentArchiveDoesNotOfferThatLaunch(dimension: String) {
        val record = opened.required("receipt") as ObjectNode
        when (dimension) {
            "omitted archive launch" -> record.remove("launch")
            "null archive launch" -> record.putNull("launch")
        }
        val wanted = if (dimension == "entry not present") ":foreign" else null
        replay.respond("receipts.open", opened)
        val result = planning.destinations(RunDestinationQuery(replay.target, build, entry = wanted))
        assertTrue(successes(result).isEmpty())
        assertEquals(1L, replay.requestCount())
    }

    @ParameterizedTest
    @ValueSource(strings = ["availability", "digest", "receiptId", "format", "uri", "targetId"])
    fun refusesToReviewAChangedOrForeignCourseArchive(field: String) {
        val record = opened.required("receipt") as ObjectNode
        when (field) {
            "availability" -> opened.put("availability", "missing")
            "uri" -> record.put("uri", "file:///recorded/another-plan.jar")
            else -> record.put(field, "different")
        }
        replay.respond("receipts.open", opened)
        assertThrows(IllegalArgumentException::class.java) { planning.preview(request) }
        assertEquals(1L, replay.requestCount())
    }

    @ParameterizedTest
    @ValueSource(strings = ["entry", "role", "variant", "requires entry", "requires role", "no launch"])
    fun refusesInvalidSelectionsBeforeRequestingAPlan(dimension: String) {
        val record = opened.required("receipt") as ObjectNode
        val launch = record.required("launch") as ObjectNode
        val selected =
            when (dimension) {
                "entry" -> {
                    request.copy(entry = ":other")
                }

                "role" -> {
                    request.copy(roles = listOf("server"))
                }

                "variant" -> {
                    request.copy(variant = "other")
                }

                "requires entry" -> {
                    launch.putArray("entryIds").add(":course-play").add(":other")
                    request
                }

                "requires role" -> {
                    launch.putArray("roleIds").add("main").add("server")
                    request
                }

                else -> {
                    record.putNull("launch")
                    request
                }
            }
        replay.respond("receipts.open", opened)
        assertThrows(IllegalArgumentException::class.java) { planning.preview(selected) }
        assertEquals(1L, replay.requestCount())
    }

    @ParameterizedTest
    @ValueSource(strings = ["destination", "selection", "receiptId", "digest", "installRequired"])
    fun declinesAnSdkPlanThatDidNotReviewTheSelectedCourseLaunch(field: String) {
        when (field) {
            "destination" -> (course.required("destination") as ObjectNode).put("destinationId", "another")
            "selection" -> (course.required("selection") as ObjectNode).put("entryId", ":other")
            "installRequired" -> course.put(field, "true")
            else -> (course.required("launchReceipt") as ObjectNode).put(field, "another")
        }
        replay.respond("receipts.open", opened)
        replay.respond("run.plan", course)
        assertThrows(IllegalArgumentException::class.java) { planning.preview(request) }
        assertEquals(2L, replay.requestCount())
    }

    @ParameterizedTest
    @ValueSource(strings = ["receipt", "plan", "destinations"])
    fun preservesTheNativeFailureAtTheRequestedStage(stage: String) {
        val result =
            when (stage) {
                "receipt" -> {
                    replay.fail("receipts.open", "RECEIPT_NOT_FOUND")
                    planning.preview(request) to "RECEIPT_NOT_FOUND"
                }

                "plan" -> {
                    replay.respond("receipts.open", opened)
                    replay.fail("run.plan", "RUN_PLAN_UNAVAILABLE")
                    planning.preview(request) to "RUN_PLAN_UNAVAILABLE"
                }

                else -> {
                    replay.fail("run.destinations.list", "RUN_ROLE_UNAVAILABLE")
                    planning.destinations(RunDestinationQuery(replay.target)) to "RUN_ROLE_UNAVAILABLE"
                }
            }
        assertEquals(result.second, failure(result.first))
    }

    @ParameterizedTest
    @ValueSource(strings = ["same", "changed", "missing", "failure"])
    fun rechecksTheApprovedDestinationWithoutSelectingAFallback(dimension: String) {
        val selected = reviewed()
        replay.respond("receipts.open", opened)
        val match = course.required("destination").deepCopy<ObjectNode>()
        val other = destinations.items("items").last()
        when (dimension) {
            "changed" -> replay.respond("run.destinations.list", page(match.put("abi", "x86_64")))
            "missing" -> replay.respond("run.destinations.list", page(other))
            "failure" -> replay.fail("run.destinations.list", "RUN_DESTINATION_MISSING")
            else -> replay.respond("run.destinations.list", page(match))
        }
        val result = planning.recheckDestination(selected)
        when (dimension) {
            "same" -> assertTrue(result is Result.Success)
            "failure" -> assertEquals("RUN_DESTINATION_MISSING", failure(result))
            else -> assertEquals("sdk.run-destination-stale", failure(result))
        }
    }

    private fun reviewed(): SdkReviewedRun {
        replay.respond("receipts.open", opened)
        replay.respond("run.plan", course)
        return (planning.preview(request) as Result.Success).value
    }

    private fun page(row: JsonNode): ObjectNode =
        sdkIdeJson.createObjectNode().put("revision", sdkIdeText(destinations, "revision")).apply {
            putArray("items").add(row.deepCopy<JsonNode>())
        }

    private fun successes(result: Result<List<RunDestination>>): List<RunDestination> = (result as Result.Success).value

    private fun failure(result: Result<*>): String = (result as Result.Failure).diagnostics.single().code
}
