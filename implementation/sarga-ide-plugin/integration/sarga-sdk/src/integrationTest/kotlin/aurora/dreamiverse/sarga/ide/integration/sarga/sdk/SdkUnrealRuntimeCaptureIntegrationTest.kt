package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CaptureRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.InspectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_UNREAL_COURSE_PROJECT", matches = ".+")
@EnabledOnOs(OS.MAC, architectures = ["aarch64"])
@Timeout(COURSE_DEBUG_TIMEOUT)
class SdkUnrealRuntimeCaptureIntegrationTest {
    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_UNREAL_TRACE_PROJECT", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "SARGA_UNREAL_INSIGHTS_RECEIPT", matches = ".+")
    fun opensTheOriginalSavedInsightsTraceInANewSdkHost() {
        val fixture = SdkCourseDebugFixture("SARGA_UNREAL_TRACE_PROJECT")
        val captureRoot = Path.of(fixture.target.workspace.root).resolve(".sarga-local/runtime-captures")
        val existing = traceTools(captureRoot).map(ProcessHandle::pid).toSet()
        try {
            SargaSdkAdapter().use { reopened ->
                val exact = savedInsights(reopened, fixture)
                val grant = fixture.grant("inspection.open-native").copy(selectionFingerprint = exact.identity)
                val locator = Path.of(courseValue(reopened.openSavedInsights(exact, grant)))
                assertTrue(locator.startsWith(captureRoot))
                assertTrue(locator != Path.of(exact.uri))
                assertTrue(Files.isRegularFile(locator))
                assertEquals(exact.identity, sdkFixtureDigest(locator))
            }
        } finally {
            closeTestTraceTools(captureRoot, existing)
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_UNREAL_TRACE_PROJECT", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "SARGA_UNREAL_INSIGHTS_RECEIPT", matches = ".+")
    fun refusesChangedInsightsReceiptSelectionsBeforeNativeHandoff() {
        val fixture = SdkCourseDebugFixture("SARGA_UNREAL_TRACE_PROJECT")
        val captureRoot = Path.of(fixture.target.workspace.root).resolve(".sarga-local/runtime-captures")
        val existing = traceTools(captureRoot).map(ProcessHandle::pid).toSet()
        try {
            SargaSdkAdapter().use { reopened ->
                val receipt = savedInsights(reopened, fixture)
                val artefacts = courseValue(reopened.bind(fixture.target)).artefacts
                val archive =
                    courseValue(artefacts.browse(ArtefactQuery(fixture.target, "jvm-class-archive", null, null)))
                        .items
                        .single()
                        .ref
                val grant = fixture.grant("inspection.open-native").copy(selectionFingerprint = receipt.identity)
                val declined = reopened.openSavedInsights(receipt, grant.copy(trusted = false))
                assertEquals(
                    "sdk.unapproved",
                    assertInstanceOf(Result.Failure::class.java, declined).diagnostics.single().code,
                )

                val invalid =
                    listOf(
                        receipt.copy(receiptId = "missing-insights") to "RECEIPT_NOT_FOUND",
                        receipt.copy(identity = archive.identity) to "RECEIPT_DIGEST_MISMATCH",
                        receipt.copy(uri = archive.uri) to "sdk.runtime-insights",
                        receipt.copy(format = archive.format) to "sdk.runtime-insights",
                    )
                for ((selection, code) in invalid) {
                    val result =
                        reopened.openSavedInsights(
                            selection,
                            grant.copy(selectionFingerprint = selection.identity),
                        )
                    val failure = assertInstanceOf(Result.Failure::class.java, result)
                    assertEquals(code, failure.diagnostics.single().code)
                }
                assertTrue(traceTools(captureRoot).all { it.pid() in existing })
            }
        } finally {
            closeTestTraceTools(captureRoot, existing)
        }
    }

    private fun savedInsights(
        adapter: SargaSdkAdapter,
        fixture: SdkCourseDebugFixture,
    ): ArtefactRef {
        val id = checkNotNull(System.getenv("SARGA_UNREAL_INSIGHTS_RECEIPT"))
        val artefacts = courseValue(adapter.bind(fixture.target)).artefacts
        val query = ArtefactQuery(fixture.target, "sarga-unreal-insights", null, null)
        return courseValue(artefacts.browse(query)).items.single { it.ref.receiptId == id }.ref
    }

    private fun traceTools(captureRoot: Path): List<ProcessHandle> =
        ProcessHandle.allProcesses().use { processes ->
            processes
                .filter { process ->
                    process
                        .info()
                        .command()
                        .orElse("")
                        .endsWith("/UnrealInsights") &&
                        process.info().arguments().orElse(emptyArray()).any {
                            it.startsWith("-OpenTraceFile=$captureRoot/")
                        }
                }.toList()
        }

    private fun closeTestTraceTools(
        captureRoot: Path,
        existing: Set<Long>,
    ) {
        traceTools(captureRoot).filterNot { it.pid() in existing }.forEach { process ->
            process.destroy()
            try {
                process.onExit().get(TRACE_CLOSE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            } catch (_: TimeoutException) {
                process.destroyForcibly()
                process.onExit().get(TRACE_CLOSE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            }
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_UNREAL_MEDIA_PROJECT", matches = ".+")
    fun reopensTheExactOrderedGameFactsInAFreshSdkSession() {
        val fixture = SdkCourseDebugFixture("SARGA_UNREAL_MEDIA_PROJECT")
        val topics = setOf("world", "gameplay", "replication", "source")
        SargaSdkAdapter().use { runner ->
            val launch = fixture.launch(fixture.archive(runner)).copy(destinationId = "desktop-standalone")
            fixture.inspectRun(runner, launch) { run ->
                val query = InspectionQuery(run, null, null, topics, null)
                val live = courseValue(runner.inspect(query))
                assertTrue(live.availableTopics.containsAll(setOf("world", "gameplay", "replication")))
                assertTrue(live.gameRecords.zipWithNext().all { (left, right) -> left.ordinal < right.ordinal })
                assertTrue(
                    live.gameRecords.any { it.topic == "gameplay" && it.values.getValue("message").isNotBlank() },
                )
                assertTrue(live.gameRecords.any { it.topic == "replication" && it.source != null })
                val exact = query.copy(observedAt = live.sequence)
                val capture = CaptureRequest(exact, "trace", null, fixture.grant("inspection.capture"), live)
                val saved = courseValue(courseTerminal(runner.capture(capture)))
                SargaSdkAdapter().use { reopened ->
                    val reviewed =
                        exact.copy(
                            recordedReceiptId = saved.artefact.receiptId,
                            recordedReceiptDigest = saved.artefact.identity,
                        )
                    val changed = reviewed.copy(recordedReceiptDigest = "0".repeat(64))
                    val rejected = assertInstanceOf(Result.Failure::class.java, reopened.inspect(changed))
                    assertEquals("RECEIPT_DIGEST_MISMATCH", rejected.diagnostics.single().code)
                    val retained = courseValue(reopened.inspect(reviewed))
                    assertEquals("saved", retained.availability)
                    assertEquals("recorded", retained.mode)
                    assertEquals(live.gameRecords, retained.gameRecords)
                    assertEquals(live.run, retained.run)
                }
            }
        }
    }

    @Test
    fun savesAndReopensTheEngineLogFromTheLiveCourseWorld() {
        val fixture = SdkCourseDebugFixture("SARGA_UNREAL_COURSE_PROJECT")
        SargaSdkAdapter().use { adapter ->
            val archive = fixture.archive(adapter)
            fixture.inspectRun(adapter, fixture.launch(archive)) { run ->
                val query =
                    InspectionQuery(run, null, null, setOf("boundary", "process", "source", "world", "entity"), null)
                val live = courseValue(adapter.inspect(query))
                assertEquals("/Game/Course", live.world)
                assertTrue("world" in live.availableTopics)
                assertEquals(live.world, live.gameRecords.single { it.topic == "world" }.values["world"])
                val wrongEntity =
                    query.copy(
                        entity = "/Game/Course/AnEntityAbsentFromThisCheckpoint",
                        observedAt = live.sequence,
                    )
                val unavailable =
                    assertInstanceOf(
                        Result.Failure::class.java,
                        adapter.inspect(wrongEntity),
                    ).diagnostics.single()
                assertEquals("UNREAL_ENTITY_OBSERVATION_UNAVAILABLE", unavailable.code)
                assertTrue("unreal-log" in live.captureKinds)
                val approved =
                    CaptureRequest(
                        query.copy(observedAt = live.sequence),
                        "unreal-log",
                        null,
                        fixture.grant("inspection.capture"),
                        live,
                    )
                val unsupported = adapter.capture(approved.copy(kind = "unsupported-capture"))
                assertTrue(courseTerminal(unsupported) is Result.Failure)
                val captured = courseValue(courseTerminal(adapter.capture(approved)))
                assertEquals(live.revision, captured.observationRevision)
                assertEquals(live.world, captured.world)
                assertEquals("sarga-unreal-log", captured.artefact.format)
                assertEquals(sdkFixtureDigest(Path.of(captured.artefact.uri)), captured.artefact.identity)

                val artifacts = courseValue(adapter.bind(fixture.target)).artefacts
                val queryByFormat = ArtefactQuery(fixture.target, "sarga-unreal-log", null, null)
                val stored =
                    courseValue(artifacts.browse(queryByFormat))
                        .items
                        .single { it.ref.receiptId == captured.artefact.receiptId }
                val reopened = courseValue(artifacts.open(stored.ref))
                assertEquals(captured.artefact.identity, reopened.ref.identity)
                assertNotNull(reopened.representation)
                assertTrue(reopened.representation.orEmpty().contains("Log"))
            }
        }
    }

    private companion object {
        const val TRACE_CLOSE_TIMEOUT_SECONDS = 5L
    }
}
