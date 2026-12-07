package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestinationQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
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
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit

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
        replay = SdkRequestReplay(root, "course", commands = setOf("ide", "run"))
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
    @ValueSource(strings = ["missing build", "foreign target", "unreviewed map", "two roles", "debug mode changed"])
    fun requiresACourseLaunchReviewForTheSameBuildAndLaunchMode(reason: String) {
        val selection =
            when (reason) {
                "missing build" -> request.copy(build = null)
                "foreign target" -> request.copy(build = build.copy(target = replay.target.copy(target = "other")))
                "unreviewed map" -> request.copy(map = "/Game/Course/Intro")
                "two roles" -> request.copy(roles = listOf("main", "server"))
                else -> request.copy(debug = true)
            }

        val error = assertThrows(IllegalArgumentException::class.java) { planning.preview(selection) }

        assertTrue(error.message.orEmpty().contains("Select"))
        assertEquals(0L, replay.requestCount())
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

    @Test
    fun showsNativeDestinationsWithoutAnArchiveButRequiresAReviewedBuildToLaunch() {
        val runs = SdkNativeRuns(replay.channel)
        replay.respond("run.destinations.list", destinations)
        val selected = request.copy(build = null)
        val plan = successes(runs.resolve(selected))
        assertEquals("local-desktop", plan.destination.id)
        assertEquals("sdk.run-build-required", plan.prerequisites.single().code)
        assertEquals("info", plan.prerequisites.single().severity)
        assertFalse(replay.payload(0).hasNonNull("buildReceiptId"))
        assertEquals("sdk.unapproved", failure(terminal(runs.launch(plan, selected.grant))))

        replay.respond("run.destinations.list", destinations)
        val unavailable = runs.resolve(selected.copy(destinationId = "phone"))
        assertEquals("sdk.unsupported", failure(unavailable))
        replay.fail("run.destinations.list", "PROFILE_REJECTED")
        assertEquals("PROFILE_REJECTED", failure(runs.resolve(selected)))
    }

    @ParameterizedTest
    @ValueSource(strings = ["run.destinations.list", "run.launch"])
    fun requiresFreshApprovalAfterTheSdkRejectsAReviewedLaunch(stage: String) {
        val runs = SdkNativeRuns(replay.channel)
        val selected = launchApprovedRequest()
        replay.respond("receipts.open", opened)
        replay.respond("run.plan", course)
        val approved = successes(runs.resolve(selected))
        assertEquals(approved, successes(runs.resolve(selected)))
        val changed = approved.request.grant.copy(confirmation = "not-approved")
        assertEquals("sdk.unapproved", failure(terminal(runs.launch(approved, changed))))
        assertEquals(2L, replay.requestCount())

        replay.respond("receipts.open", opened)
        if (stage == "run.launch") replay.respond("run.destinations.list", page(course.required("destination")))
        replay.fail(stage, "COURSE_DESTINATION_REJECTED")
        assertEquals("COURSE_DESTINATION_REJECTED", failure(terminal(runs.launch(approved, selected.grant))))
        val rejected = terminal(runs.launch(approved, selected.grant)) as Result.Failure
        assertEquals("sdk.run-review", rejected.diagnostics.single().code)
        assertEquals("Review the current SDK launch plan before applying it.", rejected.diagnostics.single().message)

        replay.respond("receipts.open", opened)
        val refreshed = course.deepCopy().put("planRevision", "course-review-renewed")
        replay.respond("run.plan", refreshed)
        val reviewedAgain = successes(runs.resolve(selected))
        assertEquals(approved.destination, reviewedAgain.destination)
        assertEquals(approved.resolvedBuild, reviewedAgain.resolvedBuild)
    }

    @Test
    fun cancelDuringDestinationRecheckPreventsTheReviewedRunFromStarting() {
        val runs = SdkNativeRuns(replay.channel)
        val selected = launchApprovedRequest()
        replay.respond("receipts.open", opened)
        replay.respond("run.plan", course)
        val plan = successes(runs.resolve(selected))
        replay.respond("receipts.open", opened)
        replay.respond("run.destinations.list", page(course.required("destination")))
        val running =
            replay.pauseReply(3).use {
                runs.launch(plan, selected.grant).also { operation ->
                    replay.awaitRequest(3)
                    assertTrue(operation.cancel() is Result.Success)
                }
            }

        assertEquals(SDK_CANCELLED_CODE, failure(terminal(running)))
        assertEquals(4L, replay.requestCount())
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "current", "cancelled", "other role", "other entry",
            "other build", "other digest", "other destination",
        ],
    )
    fun passesThroughOnlyTheExactInstallReceiptBeforeLaunchingTheReviewedRole(scenario: String) {
        val runs = SdkNativeRuns(replay.channel)
        val selected = launchApprovedRequest()
        course.put("installRequired", true)
        replay.respond("receipts.open", opened)
        replay.respond("run.plan", course)
        val plan = successes(runs.resolve(selected))
        replay.respond("receipts.open", opened)
        replay.respond("run.destinations.list", page(course.required("destination")))
        val installOperation = "course-install-operation"
        val admission = sdkIdeJson.createObjectNode().put("status", "accepted").put("operationId", installOperation)
        admission
            .putObject("result")
            .put("operationId", installOperation)
            .put("hostGeneration", "recorded-run-review")
            .put("admittedRevision", "reviewed-install")
        val selection = course.required("selection")
        val installed =
            sdkIdeJson
                .createObjectNode()
                .put("receiptId", "course-install-receipt")
                .put("buildReceiptId", build.receiptId)
                .put("inputDigest", build.identity)
                .put("entryId", sdkIdeText(selection, "entryId"))
                .put("roleId", sdkIdeText(selection, "roleId"))
                .put("destinationId", plan.destination.id)
                .put("applicationId", "example.course")
                .put("nativeDeviceId", "local-desktop")
        val changedField =
            when (scenario) {
                "other role" -> "roleId"
                "other entry" -> "entryId"
                "other build" -> "buildReceiptId"
                "other digest" -> "inputDigest"
                "other destination" -> "destinationId"
                else -> null
            }
        changedField?.let { installed.put(it, "changed-selection") }
        val complete =
            sdkIdeJson
                .createObjectNode()
                .put("type", "terminal")
                .put("status", "ok")
                .put("operationId", installOperation)
                .set<ObjectNode>("result", installed)
        replay.records("run.install", listOf(admission), 0)
        replay.records("operation.observe", listOf(complete), 0)
        val operation =
            when (scenario) {
                "cancelled" -> {
                    replay.respond(
                        "operation.cancel",
                        sdkIdeJson
                            .createObjectNode()
                            .put(
                                "operationId",
                                installOperation,
                            ).put("cancellationRequested", true),
                    )
                    replay.pauseReply(5).use {
                        runs.launch(plan, selected.grant).also { running ->
                            replay.awaitRequest(5)
                            assertTrue(running.cancel() is Result.Success)
                        }
                    }
                }

                "current" -> {
                    replay.fail("run.launch", "RUN_DESTINATION_MISSING")
                    runs.launch(plan, selected.grant)
                }

                else -> {
                    runs.launch(plan, selected.grant)
                }
            }

        val events = operation.events().use { it.toList() }
        val finished = events.last()
        val failure = (finished.terminal as Result.Failure).diagnostics.single()
        when (scenario) {
            "cancelled" -> {
                assertEquals(OperationPhase.CANCELLED, finished.phase)
                assertEquals(SDK_CANCELLED_CODE, failure.code)
                assertEquals(installOperation, sdkIdeText(replay.payload(6).required("operation"), "operationId"))
            }

            "current" -> {
                assertEquals("RUN_DESTINATION_MISSING", failure.code)
                assertEquals("course-install-receipt", sdkIdeText(replay.payload(6), "installReceiptId"))
            }

            else -> {
                assertEquals("Sarga installed a different build, entry, role or destination.", failure.message)
            }
        }
        val receipt = events.singleOrNull { it.stage == "installed" }?.snapshot?.installation
        if (changedField == null) {
            assertEquals("course-install-receipt", receipt?.receiptId)
            assertEquals(build.identity, receipt?.inputDigest)
            assertEquals(7L, replay.requestCount())
        } else {
            assertNull(receipt)
            assertEquals(6L, replay.requestCount())
        }
    }

    @Test
    fun refusesApprovalWhenTheReviewedCourseDestinationHasAnUnmetPrerequisite() {
        val runs = SdkNativeRuns(replay.channel)
        val selected = launchApprovedRequest()
        val blocked = course.deepCopy()
        blocked
            .putArray("prerequisites")
            .addObject()
            .put("code", "RUN_DESTINATION_MISSING")
            .put("severity", "error")
            .put("message", "The reviewed Course destination is no longer available.")
        replay.respond("receipts.open", opened)
        replay.respond("run.plan", blocked)

        val plan = successes(runs.resolve(selected))
        assertEquals("RUN_DESTINATION_MISSING", plan.prerequisites.single().code)
        assertEquals("sdk.run-review", failure(terminal(runs.launch(plan, selected.grant))))
        assertEquals(2L, replay.requestCount())
    }

    @Test
    fun admitsOnlyOneOfTwoConcurrentApplicationsOfTheSameCourseReview() {
        val runs = SdkNativeRuns(replay.channel)
        val selected = launchApprovedRequest()
        replay.respond("receipts.open", opened)
        replay.respond("run.plan", course)
        val plan = successes(runs.resolve(selected))
        replay.respond("receipts.open", opened)
        replay.respond("run.destinations.list", page(course.required("destination")))
        replay.fail("run.launch", "COURSE_DESTINATION_REJECTED")
        val barrier = CyclicBarrier(2)
        val attempts =
            List(2) {
                CompletableFuture.supplyAsync {
                    barrier.await(10, TimeUnit.SECONDS)
                    failure(terminal(runs.launch(plan, selected.grant)))
                }
            }

        val decisions = attempts.map { it.get(30, TimeUnit.SECONDS) }
        assertEquals(setOf("COURSE_DESTINATION_REJECTED", "sdk.run-review"), decisions.toSet())
        assertEquals(5L, replay.requestCount())
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "original review", "existing install", "changed build", "changed destination", "changed entry",
            "changed role",
        ],
    )
    fun requiresExactPreviousInputsBeforeDispatchingAnSdkRestart(reason: String) {
        val runs = SdkNativeRuns(replay.channel)
        val original = reviewed()
        val previous = recordedRun(original)
        val previousReview =
            when (reason) {
                "changed build" -> {
                    original.copy(
                        plan = original.plan.copy(resolvedBuild = build.copy(identity = "0".repeat(64))),
                    )
                }

                "changed destination" -> {
                    original.copy(
                        plan =
                            original.plan.copy(
                                destination = original.plan.destination.copy(id = "other-destination"),
                            ),
                    )
                }

                "changed entry" -> {
                    original.copy(entry = ":course-server")
                }

                "changed role" -> {
                    original.copy(role = "server")
                }

                else -> {
                    original
                }
            }
        runs.launched.record(previous, previousReview)
        val selection = launchApprovedRequest().copy(restartOf = previous)
        replay.respond("receipts.open", opened)
        if (reason == "existing install") course.put("installRequired", true)
        replay.respond("run.plan", course)
        val approved = successes(runs.resolve(selection))
        replay.respond("receipts.open", opened)
        replay.respond("run.destinations.list", page(course.required("destination")))
        if (reason == "original review" || reason == "existing install") replay.fail("run.control", "RUN_CONTROL_STALE")

        val result = terminal(runs.launch(approved, selection.grant)) as Result.Failure

        if (reason == "original review" || reason == "existing install") {
            assertEquals("RUN_CONTROL_STALE", result.diagnostics.single().code)
            assertEquals("restart", sdkIdeText(replay.payload(6), "action"))
            assertEquals(previous.nativeRunId, sdkIdeText(replay.payload(6), "runId"))
            assertEquals(previous.role, sdkIdeText(replay.payload(6), "roleId"))
        } else {
            assertEquals(
                "Restart requires the original build, destination, entry and role.",
                result.diagnostics.single().message,
            )
            assertEquals(6L, replay.requestCount())
        }
    }

    @Test
    fun restoresTheExactPreviousInputsWithoutCarryingOverApproval() {
        val original = reviewed()
        val previous = recordedRun(original)
        val runs = SdkNativeRuns(replay.channel)
        runs.launched.record(previous, original)

        val recovered = successes(runs.inputs(previous))

        assertEquals(original.plan.request.build, recovered.build)
        assertEquals(original.plan.request.roles, recovered.roles)
        assertFalse(recovered.grant.trusted)
        assertTrue(recovered.grant.confirmation.isEmpty())
        assertFalse(recovered.debug)
        assertNull(recovered.restartOf)
        runs.clear()
        assertEquals("sdk.run-review", failure(runs.inputs(previous)))
        assertEquals(2L, replay.requestCount())
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "current", "not tracked", "different role", "different process",
            "different build", "native stop denied",
        ],
    )
    fun routesStopOnlyForTheExactOwnedRun(scenario: String) {
        val original = reviewed()
        val run = recordedRun(original)
        if (scenario != "not tracked") {
            replay.channel.nativeRuns.launched
                .record(run, original)
        }
        val selected =
            when (scenario) {
                "different role" -> run.copy(role = "server")
                "different process" -> run.copy(processId = "207")
                "different build" -> run.copy(build = run.build.copy(identity = "0".repeat(64)))
                else -> run
            }
        when (scenario) {
            "current" -> {
                val stopped =
                    sdkIdeJson
                        .createObjectNode()
                        .put("runId", run.nativeRunId)
                        .put("roleId", run.role)
                        .put("processRef", run.processId)
                        .put("state", "stopped")
                replay.respond("run.control", stopped)
            }

            "native stop denied" -> {
                replay.fail("run.control", "RUN_CONTROL_STALE")
            }
        }

        val result = replay.channel.runs.stop(selected)
        if (scenario == "current") {
            assertTrue(result is Result.Success)
        } else {
            val expected = if (scenario == "native stop denied") "RUN_CONTROL_STALE" else "sdk.run-review"
            assertEquals(expected, failure(result))
        }
        if (scenario == "current" || scenario == "native stop denied") {
            val payload = replay.payload(2)
            assertEquals("stop", sdkIdeText(payload, "action"))
            assertEquals(run.nativeRunId, sdkIdeText(payload, "runId"))
            assertEquals(run.role, sdkIdeText(payload, "roleId"))
            assertEquals(3L, replay.requestCount())
        } else {
            assertEquals(2L, replay.requestCount())
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["no selected build", "exact build", "legacy only", "standalone archive", "native denial"])
    fun offersOnlyTheDestinationsAvailableForTheCurrentCourseSelection(reason: String) {
        val selected =
            when (reason) {
                "no selected build", "native denial" -> RunDestinationQuery(replay.target)
                "legacy only" -> RunDestinationQuery(replay.target, build, legacyOnly = true)
                "standalone archive" -> RunDestinationQuery(replay.target, build.copy(receiptId = null))
                else -> RunDestinationQuery(replay.target, build)
            }
        val desktop = course.required("destination")
        when (reason) {
            "no selected build" -> {
                replay.respond("run.destinations.list", page(desktop))
            }

            "native denial" -> {
                replay.fail("run.destinations.list", "RUN_DESTINATION_MISSING")
            }

            "exact build" -> {
                replay.respond("receipts.open", opened)
                replay.respond("run.destinations.list", page(desktop))
            }
        }

        val result = replay.channel.runs.destinationOptions(selected)

        when (reason) {
            "no selected build" -> {
                assertEquals(listOf("local-desktop", "local"), successes(result).map { it.id })
            }

            "native denial" -> {
                assertEquals("RUN_DESTINATION_MISSING", failure(result))
            }

            "exact build" -> {
                assertEquals(listOf("local-desktop"), successes(result).map { it.id })
            }

            else -> {
                assertEquals(listOf("local"), successes(result).map { it.id })
                assertEquals(0L, replay.requestCount())
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["foreign workspace", "foreign build"])
    fun refusesDestinationDiscoveryForARequestOwnedByADifferentSelection(reason: String) {
        val selected =
            if (reason == "foreign workspace") {
                val foreign = replay.target.workspace.copy(revision = replay.target.workspace.revision + 1)
                RunDestinationQuery(replay.target.copy(workspace = foreign))
            } else {
                RunDestinationQuery(replay.target, build.copy(target = replay.target.copy(target = "other-course")))
            }

        val result = replay.channel.runs.destinationOptions(selected)

        assertEquals("sdk.run-selection", failure(result))
        assertEquals(0L, replay.requestCount())
    }

    @Test
    fun keepsLocalRunAvailableForAnSdkThatHasNoIdeEndpoint() {
        val executable = Path.of(replay.target.sdk)
        val sdk = SdkConnection(executable, replay.target.workspace, "recorded-course-sdk", setOf("run"), emptySet())
        sdk.use { channel ->
            val options = successes(channel.runs.destinationOptions(RunDestinationQuery(replay.target)))
            assertEquals(listOf("local"), options.map { it.id })
        }
        assertEquals(0L, replay.requestCount())
    }

    @Test
    fun propagatesTheInstallDenialBeforeStartingTheApprovedCourseRole() {
        val runs = SdkNativeRuns(replay.channel)
        val selected = launchApprovedRequest()
        replay.respond("receipts.open", opened)
        replay.respond("run.plan", course.put("installRequired", true))
        val approved = successes(runs.resolve(selected))
        replay.respond("receipts.open", opened)
        replay.respond("run.destinations.list", page(course.required("destination")))
        replay.fail("run.install", "COURSE_INSTALL_DESTINATION_UNAVAILABLE")

        val result = terminal(runs.launch(approved, selected.grant))

        assertTrue(approved.installRequired)
        assertEquals("COURSE_INSTALL_DESTINATION_UNAVAILABLE", failure(result))
        assertEquals(sdkIdeText(course, "planId"), sdkIdeText(replay.payload(4).required("review"), "planId"))
        assertEquals(5L, replay.requestCount())
    }

    private fun recordedRun(original: SdkReviewedRun): RunRef {
        val row = sdkObservationFixture("course-run-events.json").last().required("result")
        return RunRef(
            "course-launch",
            build,
            original.plan.destination.id,
            original.role,
            sdkIdeText(row, "processRef"),
            sdkIdeText(row, "runId"),
            sdkIdeText(row.required("operation"), "operationId"),
            original.entry,
            original.review,
        )
    }

    private fun launchApprovedRequest(): LaunchRequest =
        request.copy(grant = request.grant.copy(action = "run", selectionFingerprint = request.target.graphFingerprint))

    private fun reviewed(): SdkReviewedRun {
        replay.respond("receipts.open", opened)
        replay.respond("run.plan", course)
        return (planning.preview(request) as Result.Success).value
    }

    private fun page(row: JsonNode): ObjectNode =
        sdkIdeJson.createObjectNode().put("revision", sdkIdeText(destinations, "revision")).apply {
            putArray("items").add(row.deepCopy<JsonNode>())
        }
}

private fun terminal(operation: Operation<*>): Result<*> =
    operation.events().use { checkNotNull(it.toList().last().terminal) }

private fun <T> successes(result: Result<T>): T = (result as Result.Success).value

private fun failure(result: Result<*>): String = (result as Result.Failure).diagnostics.single().code
