package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildOutput
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.net.URI
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path

/** Replays an installed SDK Course plan build against its original, byte-exact archives. */
class SdkBuildObservationsTest {
    @TempDir
    lateinit var root: Path

    private lateinit var connection: SdkConnection
    private lateinit var request: BuildRequest
    private lateinit var recorded: List<JsonNode>

    @BeforeEach
    fun loadObservedBuild() {
        val project = root.toRealPath()
        val workspace = WorkspaceRef("course-observation", project.toUri(), 1)
        val target = TargetRef(workspace, ":", "course", "recorded-sarga", "course-plan", SourceDialect.KOTLIN)
        connection = SdkConnection(project.resolve("sarga"), workspace, "recorded-sarga", emptySet(), emptySet())
        val grant = ActionGrant(workspace, "plan-archive", true, target.graphFingerprint, "approved")
        request = BuildRequest(target, "jvm", "main", "macos", "aarch64", "local-jvm", "plan-archive", grant)
        for (file in listOf("classes.jar", "plan.jar")) {
            resource(file).use { Files.copy(it, project.resolve(file)) }
        }
        val events = resource("events.json").use { sdkIdeJson.readTree(it) }
        events.findParents("uri").forEach { parent ->
            val name = Path.of(URI(sdkIdeText(parent, "uri"))).fileName
            (parent as ObjectNode).put("uri", project.resolve(name).toUri().toASCIIString())
        }
        recorded = events.toList()
    }

    @AfterEach
    fun closeConnection() {
        connection.close()
    }

    @Test
    fun keepsTheOriginalStageOutputsAndPrimaryLaunchArchive() {
        val build =
            SdkOperation(request.action) {
                val receipts = receipts(id)
                val progress = SdkBuildProgress(this, receipts, request.action)
                recorded.dropLast(1).forEach(progress::publish)
                val terminal = recorded.last()
                receipts.record(terminal)
                val summary = terminal.required("result")
                progress.reconcile(summary)
                val result = Result.success(receipts.result(summary, emptyList()))
                finishNative(OperationPhase.COMPLETED, result, receipts.outputs, emptyList())
                result
            }
        val events = build.events().use { it.toList() }
        val output = (events.last().terminal as Result.Success).value
        val completedStages = events.dropLast(1).filter { it.phase == OperationPhase.COMPLETED }
        assertEquals(listOf("compile", "package"), completedStages.map { it.stage })
        assertEquals(output.produced, completedStages.flatMap { it.outputs })
        assertEquals(listOf("jvm-class-archive", "sarga-plan-archive"), output.produced.map { it.format })
        assertEquals(output.produced.last(), output.primary)
        assertEquals(listOf(":course-play"), output.primary?.launch?.entries)
        assertEquals(events.last().outputs, output.produced)
        assertTrue(output.produced.all { it.producer == build.id && it.nativeOperationId == nativeId() })
    }

    @Test
    fun rejectsTheEntireReceiptBatchWhenThePackagedArchiveDiffers() {
        val receipts = receipts("course-build")
        val terminal = recorded.last().deepCopy<ObjectNode>()
        val packageRow = terminal.items("receipts").last() as ObjectNode
        val wrongDigest = "0".repeat(64)
        packageRow.put("digest", wrongDigest)
        (packageRow.required("launch") as ObjectNode).put("digest", wrongDigest)

        val failure = assertThrows(IllegalArgumentException::class.java) { receipts.record(terminal) }
        assertEquals("The build output differs from its SDK receipt.", failure.message)
        assertTrue(receipts.outputs.isEmpty())
        assertEquals("ide-session:0", (connection.artefacts.browse(query()) as Result.Success).value.revision)
        assertEquals(2, receipts.record(recorded.last()).size)
    }

    @ParameterizedTest
    @CsvSource(
        "overflowing total,Sarga returned an invalid total.",
        "negative total,Sarga returned an invalid total.",
        "missing completed,Sarga returned invalid build progress.",
        "fractional completed,Sarga returned an invalid completed.",
        "completed exceeds total,Sarga returned invalid build progress.",
    )
    fun invalidProgressKeepsOnlyOutputsFromEarlierEvents(
        reason: String,
        message: String,
    ) {
        val receipts = receipts("course-build")
        val invalid = recorded[3].deepCopy<ObjectNode>()
        val progress =
            invalid
                .putObject("progress")
                .put("unit", "stages")
                .put("completed", 1)
                .put("total", 2)
        when (reason) {
            "overflowing total" -> progress.replace("total", sdkIdeJson.readTree("18446744073709551617"))
            "negative total" -> progress.put("total", -1)
            "missing completed" -> progress.remove("completed")
            "fractional completed" -> progress.put("completed", 1.5)
            else -> progress.put("completed", 3)
        }
        val build =
            SdkOperation(request.action) {
                val progress = SdkBuildProgress(this, receipts, request.action)
                progress.publish(recorded[1])
                progress.publish(invalid)
                Result.success(emptyOutput())
            }
        val events = build.events().use { it.toList() }
        assertEquals(OperationPhase.FAILED, events.last().phase)
        assertEquals(message, (events.last().terminal as Result.Failure).diagnostics.single().message)
        assertEquals(listOf("jvm-class-archive"), receipts.outputs.map { it.format })
        assertEquals(receipts.outputs, events.flatMap { it.outputs })
    }

    @Test
    fun handlesZeroWorkAndKeepsNearCompleteProgressBelowOneHundred() {
        val updates =
            listOf(
                0L to 0L,
                1L to 3L,
                (Long.MAX_VALUE - 1) to Long.MAX_VALUE,
                Long.MAX_VALUE to Long.MAX_VALUE,
            )
        val build =
            SdkOperation(request.action) {
                val progress = SdkBuildProgress(this, receipts(id), request.action)
                for ((done, total) in updates) {
                    val stage = recorded.first().deepCopy<ObjectNode>()
                    stage
                        .putObject("progress")
                        .put("unit", "stages")
                        .put("completed", done)
                        .put("total", total)
                    progress.publish(stage)
                }
                Result.success(emptyOutput())
            }
        val events = build.events().use { it.toList() }
        assertEquals(OperationPhase.COMPLETED, events.last().phase)
        assertEquals(listOf(null, 33, 99, 100), events.filter { it.stage == "compile" }.map { it.progress })
    }

    @Test
    fun rejectsEachDimensionOfAReceiptForAnotherBuildWithoutPublishingIt() {
        val receipts = receipts("course-build")
        val dimensions =
            listOf(
                "operationId" to "foreign-build",
                "targetId" to ":other-course",
                "variantId" to "distribution",
                "profileId" to "remote-jvm",
            )
        for ((key, replacement) in dimensions) {
            val terminal = recorded.last().deepCopy<ObjectNode>()
            (terminal.items("receipts").last() as ObjectNode).put(key, replacement)
            val failure = assertThrows(IllegalArgumentException::class.java) { receipts.record(terminal) }
            assertEquals("Sarga returned a receipt for a different build selection.", failure.message)
            assertTrue(receipts.outputs.isEmpty())
        }
        assertEquals(2, receipts.record(recorded.last()).size)
    }

    @Test
    fun rejectsAnArchiveAliasAndAReceiptThatClaimsAFileIsADirectory() {
        val receipts = receipts("course-build")
        val plan = root.toRealPath().resolve("plan.jar")
        val alias = Files.createSymbolicLink(plan.resolveSibling("linked-plan.jar"), plan)
        val invalid =
            listOf<(ObjectNode) -> Unit>(
                { it.put("uri", alias.toUri().toASCIIString()) },
                { it.putObject("workflow").put("directory", true) },
                { it.put("uri", root.parent.toUri().toASCIIString()).put("directory", true) },
            )
        for (mutate in invalid) {
            val terminal = recorded.last().deepCopy<ObjectNode>()
            mutate(terminal.items("receipts").last() as ObjectNode)
            val failure = assertThrows(IllegalArgumentException::class.java) { receipts.record(terminal) }
            assertEquals("The build receipt must identify an output in its Sarga project.", failure.message)
            assertTrue(receipts.outputs.isEmpty())
        }
    }

    @Test
    fun refusesToReclassifyAnAlreadyPublishedOutputAsReused() {
        val receipts = receipts("course-build")
        val compiled = receipts.record(recorded[1]).single()
        assertEquals(listOf(compiled), receipts.record(recorded[1]))
        val reused = recorded[1].deepCopy<ObjectNode>()
        (reused.items("receipts").single() as ObjectNode).put("producedOrReused", "reused")
        val changed = assertThrows(IllegalArgumentException::class.java) { receipts.record(reused) }
        assertEquals("Sarga changed an already published build receipt.", changed.message)
        assertEquals(listOf(compiled), receipts.outputs)
    }

    @Test
    fun refusesToLaunchAnUnpublishedOrDifferentPackagedOutput() {
        val receipts = receipts("course-build")
        val result = recorded.last().required("result")
        val unpublished = assertThrows(IllegalArgumentException::class.java) { receipts.result(result, emptyList()) }
        assertEquals("Sarga selected a launch output without a build receipt.", unpublished.message)
        receipts.record(recorded.last())
        val changed = result.deepCopy<ObjectNode>()
        (changed.required("primaryLaunchReceipt") as ObjectNode).put("format", "jvm-class-archive")
        val mismatch = assertThrows(IllegalArgumentException::class.java) { receipts.result(changed, emptyList()) }
        assertEquals("The launch output does not match the published build receipt.", mismatch.message)
        assertEquals(receipts.outputs.last(), receipts.result(result, emptyList()).primary)
    }

    @Test
    fun keepsNativeStageOutcomeAndReusedMaterialsInThePublishedResult() {
        val terminal = recorded.last().deepCopy<ObjectNode>()
        terminal.items("receipts").forEach { (it as ObjectNode).put("producedOrReused", "reused") }
        val selection = terminal.required("result")
        val build =
            SdkOperation(request.action) {
                val receipts = receipts(id)
                val progress = SdkBuildProgress(this, receipts, request.action)
                val states = listOf("reused", "unexecuted", "skipped", "failed", "cancelled")
                for (state in states) {
                    val event = recorded.first().deepCopy<ObjectNode>()
                    event.put("stageId", "course-$state").put("state", state)
                    progress.publish(event)
                }
                receipts.record(terminal)
                assertTrue(receipts.result(selection, emptyList()).reused)
                Result.success(receipts.result(selection, emptyList()))
            }
        val events = build.events().use { it.toList() }
        val stageOutcomes = events.filter { it.stage.startsWith("course-") }.associate { it.stage to it.phase }
        assertEquals(
            mapOf(
                "course-reused" to OperationPhase.REUSED,
                "course-unexecuted" to OperationPhase.SKIPPED,
                "course-skipped" to OperationPhase.SKIPPED,
                "course-failed" to OperationPhase.FAILED,
                "course-cancelled" to OperationPhase.CANCELLED,
            ),
            stageOutcomes,
        )
        val output = (events.last().terminal as Result.Success).value
        assertTrue(output.reused)
        assertEquals(2, output.produced.size)
    }

    @Test
    fun rejectsForeignAndDuplicateBuildSummariesBeforeReconciliation() {
        val receipts = receipts("course-build")
        val result = recorded.last().required("result")
        val foreign = result.deepCopy<ObjectNode>().put("operationId", "another-course-build")
        val duplicate = result.deepCopy<ObjectNode>()
        duplicate.withArray("stages").add(result.items("stages").first())
        val mismatch = assertThrows(IllegalArgumentException::class.java) { receipts.stages(foreign) }
        assertEquals("Sarga returned a result for another build.", mismatch.message)
        val repeated = assertThrows(IllegalArgumentException::class.java) { receipts.stages(duplicate) }
        assertEquals("Sarga returned duplicate build stages.", repeated.message)
        assertTrue(receipts.outputs.isEmpty())
    }

    @ParameterizedTest
    @CsvSource(
        "started,Sarga changed the final outcome of build stage compile.",
        "failed,Sarga changed the final outcome of build stage compile.",
        "unknown,Sarga returned unknown build stage state unknown.",
    )
    fun retainsTheOriginalCompileOutcomeIfALaterNativeEventContradictsIt(
        state: String,
        message: String,
    ) {
        val published = receipts("course-build")
        val build =
            SdkOperation(request.action) {
                val progress = SdkBuildProgress(this, published, request.action)
                progress.publish(recorded[1])
                val contradictory = recorded.first().deepCopy<ObjectNode>().put("state", state)
                progress.publish(contradictory)
                Result.success(emptyOutput())
            }
        val events = build.events().use { it.toList() }

        assertEquals(OperationPhase.COMPLETED, events.single { it.stage == "compile" }.phase)
        assertEquals(message, (events.last().terminal as Result.Failure).diagnostics.single().message)
        assertEquals(published.outputs.single(), events.single { it.stage == "compile" }.outputs.single())
    }

    @Test
    fun keepsActionScopedBuildEventsWithoutInventingAStageOrPercentage() {
        val started =
            recorded.first().deepCopy<ObjectNode>().apply {
                remove(listOf("stageId", "progress"))
            }
        val build =
            SdkOperation(request.action) {
                val progress = SdkBuildProgress(this, receipts(id), request.action)
                progress.publish(started)
                Result.success(emptyOutput())
            }

        val events = build.events().use { it.toList() }

        val updates = events.filter { it.stage == request.action && it.phase == OperationPhase.RUNNING }
        assertEquals(2, updates.size)
        assertTrue(updates.all { it.progress == null && it.outputs.isEmpty() })
        assertEquals(OperationPhase.COMPLETED, events.last().phase)
    }

    @Test
    fun rejectsMalformedReceiptInventoryWithoutReplacingAlreadyPublishedOutputs() {
        val published = receipts("course-build")
        val classes = published.record(recorded[1]).single()
        val altered = recorded.last().deepCopy<ObjectNode>()
        altered.putObject("receipts").put("type", "sarga-plan-archive")

        val error = assertThrows(IllegalArgumentException::class.java) { published.record(altered) }

        assertEquals("Sarga returned an invalid build receipt list.", error.message)
        assertEquals(listOf(classes), published.outputs)
        assertEquals(2, published.record(recorded.last()).size)
    }

    @ParameterizedTest
    @CsvSource(
        "noncanonical digest,Sarga returned an invalid build receipt digest.",
        "invented production state,Sarga returned an invalid build receipt production state.",
        "string directory flag,Sarga returned an invalid build output directory flag.",
        "numeric workflow directory flag,Sarga returned an invalid build output directory flag.",
        "output missing,missing",
        "workspace root,The build receipt must identify an output in its Sarga project.",
        "conflicting duplicate,Sarga changed an already published build receipt.",
    )
    fun keepsThePublishedCompileArchiveWhenThePackageReceiptIsUnverifiable(
        alteration: String,
        message: String,
    ) {
        val published = receipts("course-build")
        val compiled = published.record(recorded[1]).single()
        val terminal = recorded.last().deepCopy<ObjectNode>()
        val packageRow = terminal.items("receipts").last() as ObjectNode
        when (alteration) {
            "noncanonical digest" -> {
                packageRow.put("digest", packageRow.required("digest").textValue().uppercase())
            }

            "invented production state" -> {
                packageRow.put("producedOrReused", "pending")
            }

            "string directory flag" -> {
                packageRow.put("directory", "false")
            }

            "numeric workflow directory flag" -> {
                packageRow.putObject("workflow").put("directory", 0)
            }

            "output missing" -> {
                packageRow.put(
                    "uri",
                    root
                        .toRealPath()
                        .resolve("missing-plan.jar")
                        .toUri()
                        .toString(),
                )
            }

            "workspace root" -> {
                packageRow.put("uri", root.toRealPath().toUri().toString()).put("directory", true)
            }

            "conflicting duplicate" -> {
                terminal
                    .withArray(
                        "receipts",
                    ).add(packageRow.deepCopy().put("producedOrReused", "reused"))
            }

            else -> {
                error("Unknown receipt alteration $alteration")
            }
        }

        if (alteration == "output missing") {
            assertThrows(NoSuchFileException::class.java) { published.record(terminal) }
        } else {
            assertEquals(
                message,
                assertThrows(IllegalArgumentException::class.java) { published.record(terminal) }.message,
            )
        }
        assertEquals(listOf(compiled), published.outputs)
        assertEquals("ide-session:1", (connection.artefacts.browse(query()) as Result.Success).value.revision)
        assertEquals(2, published.record(recorded.last()).size)
    }

    @Test
    fun usesTheSoleVerifiedReceiptOnlyWhenTheSdkOmitsAPrimarySelection() {
        val published = receipts("course-build")
        val archived = published.record(recorded[1]).single()
        val noPrimary =
            recorded
                .last()
                .required("result")
                .deepCopy<ObjectNode>()
                .putNull("primaryLaunchReceipt")

        assertEquals(archived, published.result(noPrimary, emptyList()).primary)
        published.record(recorded.last())
        assertEquals(null, published.result(noPrimary, emptyList()).primary)
        assertEquals(
            published.outputs.last(),
            published.result(recorded.last().required("result"), emptyList()).primary,
        )
    }

    private fun receipts(producer: String): SdkBuildReceipts =
        SdkBuildReceipts(connection, request, SdkBuildScope.resolve(request.target), producer, nativeId())

    private fun nativeId() = sdkIdeText(recorded.last(), "operationId")

    private fun query() = ArtefactQuery(request.target, null, null, null)

    private fun emptyOutput() = BuildOutput(request, null, emptyList(), false, emptyList())
}

private fun resource(name: String) =
    checkNotNull(SdkBuildObservationsTest::class.java.getResourceAsStream("/sdk-build-observations/$name"))
