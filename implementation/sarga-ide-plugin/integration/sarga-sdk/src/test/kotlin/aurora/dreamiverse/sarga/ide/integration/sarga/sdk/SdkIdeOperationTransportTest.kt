package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.nio.file.Files
import java.nio.file.Path

/** Exercises protocol failures the real SDK's Course build cannot be instructed to emit. */
@EnabledOnOs(OS.LINUX, OS.MAC)
class SdkIdeOperationTransportTest {
    @TempDir
    lateinit var root: Path

    private lateinit var replay: SdkRequestReplay
    private lateinit var records: List<ObjectNode>
    private lateinit var reference: ObjectNode

    @BeforeEach
    fun loadTheNativeCourseBuildExchange() {
        replay = SdkRequestReplay(root, "course")
        records =
            checkNotNull(javaClass.getResourceAsStream("/sdk-build-observations/events.json"))
                .use { sdkIdeJson.readTree(it).map { record -> record as ObjectNode } }
        reference =
            sdkIdeJson
                .createObjectNode()
                .put("operationId", sdkIdeText(records.last(), "operationId"))
                .put("hostGeneration", replay.requests.exportScope.first)
                .put("admittedRevision", replay.target.graphFingerprint)
    }

    @AfterEach
    fun closeWorkspaceBinding() = replay.close()

    @ParameterizedTest
    @CsvSource(
        "foreign generation,Sarga admitted the operation in a different host generation.",
        "foreign ID,Sarga returned inconsistent operation identities.",
        "wrong exit,Sarga returned success with a nonzero IDE request exit status.",
        "empty response,The Sarga IDE request exited with code 1 without a response.",
    )
    fun refusesUncorrelatedBuildAdmission(
        scenario: String,
        message: String,
    ) {
        val acceptance = accepted()
        when (scenario) {
            "foreign generation" -> reference.put("hostGeneration", "other-host")
            "foreign ID" -> acceptance.put("operationId", "other-operation")
        }
        replay.records(
            "build.start",
            if (scenario == "empty response") emptyList() else listOf(acceptance),
            if (scenario == "wrong exit" || scenario == "empty response") 1 else 0,
        )
        val failure =
            assertThrows(IllegalArgumentException::class.java) {
                replay.requests.start("build.start", selection())
            }
        assertEquals(message, failure.message)
    }

    @ParameterizedTest
    @CsvSource(
        "foreign event,Sarga returned an unrelated operation event.",
        "fractional sequence,Sarga returned an out-of-order operation event.",
        "sequence gap,Sarga returned an out-of-order operation event.",
        "after terminal,Sarga returned an IDE record after the terminal response.",
        "foreign terminal,Sarga ended a different operation.",
        "missing identity,Sarga ended a different operation.",
        "success exit,Sarga returned an inconsistent operation exit status.",
        "missing terminal,The Sarga IDE request exited with code 1 without a response.",
    )
    fun refusesAnUncorrelatedOrIncompleteBuildStream(
        scenario: String,
        message: String,
    ) {
        val operation = admit()
        val terminal = records.last()
        when (scenario) {
            "foreign event" -> records.first().put("operationId", "other-operation")
            "fractional sequence" -> records.first().put("sequence", 1.5)
            "sequence gap" -> records[1].put("sequence", 3)
            "foreign terminal" -> terminal.put("operationId", "other-operation")
            "missing identity" -> terminal.remove("operationId")
        }
        val stream =
            when (scenario) {
                "after terminal" -> records + listOf(records.first())
                "missing terminal" -> records.dropLast(1)
                else -> records
            }
        val exit = if (scenario == "success exit" || scenario == "missing terminal") 1 else 0
        replay.records("operation.observe", stream, exit)
        val delivered = mutableListOf<Long>()
        val failure =
            assertThrows(IllegalArgumentException::class.java) {
                operation.observe { delivered.add(it.path("sequence").longValue()) }
            }
        assertEquals(message, failure.message)
        when (scenario) {
            "foreign event", "fractional sequence" -> assertEquals(emptyList<Long>(), delivered)
            "sequence gap" -> assertEquals(listOf(1L), delivered)
            else -> assertEquals(listOf(1L, 2L, 3L, 4L), delivered)
        }
    }

    @Test
    fun keepsTheOriginalAdmissionForCancellationAndObservation() {
        val operation = admit()
        replay.respond("operation.cancel", sdkIdeJson.createObjectNode().put("operationId", "other-operation"))
        replay.respond("operation.cancel", sdkIdeJson.createObjectNode().put("operationId", operation.id))
        replay.respond(
            "operation.cancel",
            sdkIdeJson.createObjectNode().put("operationId", operation.id).put("cancellationRequested", true),
        )
        val terminal = records.last().put("status", "cancelled").putNull("result")
        terminal.remove("operationId")
        replay.records("operation.observe", listOf(terminal), 130)
        repeat(2) {
            val failure = operation.cancel() as Result.Failure
            assertEquals("sdk.ide-cancel", failure.diagnostics.single().code)
        }
        assertEquals(Unit, (operation.cancel() as Result.Success).value)
        val observed = operation.observe { error("The cancelled build produced no events.") }
        assertEquals("cancelled", sdkIdeText(observed, "status"))
        for (index in 1..4) assertEquals(reference, replay.payload(index).required("operation"))
    }

    @ParameterizedTest
    @CsvSource("failed,1", "rejected,2", "cancelled,130")
    fun preservesTheNativeBuildRejectionAndItsAuthoredSourceLocation(
        status: String,
        exit: Int,
    ) {
        val denial = buildRejection(status)
        replay.records("build.start", listOf(denial), exit)

        val rejected = replay.requests.start("build.start", selection()) as Result.Failure
        val diagnostic = rejected.diagnostics.single()
        assertEquals("BUILD_SELECTION_UNAVAILABLE", diagnostic.code)
        assertEquals("src/main/sarga/example/Course.sarga", diagnostic.sourceLocation?.file)
        assertEquals(9, diagnostic.sourceLocation?.line)
        assertEquals(1L, replay.requestCount())
    }

    @ParameterizedTest
    @CsvSource(
        "rejected,1,false,Sarga returned an inconsistent IDE request exit status.",
        "failed,0,false,Sarga returned an inconsistent IDE request exit status.",
        "cancelled,2,false,Sarga returned an inconsistent IDE request exit status.",
        "rejected,2,true,Sarga returned an invalid diagnostic list.",
    )
    fun refusesARejectionThatCannotBeAttributedToTheCourseBuild(
        status: String,
        exit: Int,
        invalidDiagnostics: Boolean,
        message: String,
    ) {
        val denial = buildRejection(status)
        if (invalidDiagnostics) denial.putObject("diagnostics")
        replay.records("build.start", listOf(denial), exit)

        val failure =
            assertThrows(IllegalArgumentException::class.java) {
                replay.requests.start("build.start", selection())
            }
        assertEquals(message, failure.message)
        assertEquals(1L, replay.requestCount())
    }

    @ParameterizedTest
    @CsvSource(
        "empty diagnostics,rejected,2",
        "unrecognized status,waiting,1",
    )
    fun refusesAnAdmissionWithoutASupportedStatusOrDiagnostic(
        scenario: String,
        status: String,
        exit: Int,
    ) {
        val denial = buildRejection(status)
        if (scenario == "empty diagnostics") denial.putArray("diagnostics")
        replay.records("build.start", listOf(denial), exit)

        if (scenario == "empty diagnostics") {
            assertThrows(IllegalArgumentException::class.java) {
                replay.requests.start("build.start", selection())
            }
        } else {
            val failure =
                assertThrows(IllegalStateException::class.java) {
                    replay.requests.start("build.start", selection())
                }
            assertEquals("Sarga returned unexpected IDE status waiting.", failure.message)
        }
        assertEquals(1L, replay.requestCount())
    }

    @ParameterizedTest
    @CsvSource(
        "schema missing,Sarga returned an incompatible or unrelated IDE response.",
        "schema string,Sarga returned an incompatible or unrelated IDE response.",
        "schema version,Sarga returned an incompatible or unrelated IDE response.",
        "wrong request,Sarga returned an incompatible or unrelated IDE response.",
        "missing request,Sarga did not return requestId.",
        "empty request,Sarga did not return requestId.",
    )
    fun refusesABuildAdmissionWithoutTheSameSdkSchemaAndRequest(
        scenario: String,
        expected: String,
    ) {
        replay.records("build.start", listOf(accepted()), 0)
        val file = root.resolve("sdk-replay/reply-0.ndjson")
        val response = sdkIdeJson.readTree(file.toFile()) as ObjectNode
        when (scenario) {
            "schema missing" -> response.remove("schemaVersion")
            "schema string" -> response.put("schemaVersion", "1")
            "schema version" -> response.put("schemaVersion", 2)
            "wrong request" -> response.put("requestId", "a-different-course-build")
            "missing request" -> response.remove("requestId")
            else -> response.put("requestId", "")
        }
        Files.writeString(file, sdkIdeJson.writeValueAsString(response) + "\n")

        val problem =
            assertThrows(IllegalArgumentException::class.java) {
                replay.requests.start("build.start", selection())
            }

        assertEquals(expected, problem.message)
        assertEquals(1L, replay.requestCount())
    }

    @Test
    fun keepsTheNativePublishDeclarationsResolutionForAnUnregisteredCourseTarget() {
        replay.records("capabilities.list", listOf(missingDeclarations()), 2)

        val failure = replay.requests.capabilities(setOf("build.start")) as Result.Failure

        val diagnostic = failure.diagnostics.single()
        assertEquals("PROJECT_DECLARATIONS_REQUIRED", diagnostic.code)
        val resolution = checkNotNull(diagnostic.resolution)
        assertEquals("sarga.project-initializer", resolution.ownerId)
        assertEquals("project.declarations.publish", resolution.actionId)
        assertEquals("project.plan", resolution.sdkOperation)
        assertEquals("publishDeclarations", resolution.requiredSelection["kind"])
        assertEquals("<workspace-relative declaration file>", resolution.requiredSelection["sourcePath"])
        assertEquals("<SHA-256 of the declaration file>", resolution.requiredSelection["expectedDigest"])
        assertEquals(1L, replay.requestCount())
    }

    @ParameterizedTest
    @CsvSource(
        "fractional line,0.5",
        "oversized line,2147483648",
        "quoted column,'\"4\"'",
        "empty column,null",
    )
    fun preservesTheBuildFailureWithoutAnInvalidEditorCoordinate(
        scenario: String,
        value: String,
    ) {
        val denial = buildRejection("rejected")
        val location = denial.items("diagnostics").single().required("source") as ObjectNode
        val line = scenario.endsWith("line")
        location.set<JsonNode>(if (line) "line" else "column", sdkIdeJson.readTree(value))
        replay.records("build.start", listOf(denial), 2)

        val result = replay.requests.start("build.start", selection()) as Result.Failure

        val diagnostic = result.diagnostics.single()
        assertEquals("BUILD_SELECTION_UNAVAILABLE", diagnostic.code)
        val source = checkNotNull(diagnostic.sourceLocation)
        assertEquals("src/main/sarga/example/Course.sarga", source.file)
        assertEquals(9.takeUnless { line }, source.line)
        assertEquals(4.takeIf { line }, source.column)
    }

    private fun missingDeclarations(): ObjectNode =
        checkNotNull(javaClass.getResourceAsStream("/sdk-runtime-replies/course-missing-declarations.json"))
            .use { sdkIdeJson.readTree(it) as ObjectNode }

    private fun accepted(): ObjectNode =
        sdkIdeJson
            .createObjectNode()
            .put("status", "accepted")
            .put("operationId", sdkIdeText(reference, "operationId"))
            .set<ObjectNode>("result", reference)

    private fun admit(): SdkIdeOperation {
        replay.records("build.start", listOf(accepted()), 0)
        return (replay.requests.start("build.start", selection()) as Result.Success).value
    }

    private fun selection(): Map<String, Any> =
        mapOf(
            "actionId" to "plan-archive",
            "variantId" to "jvm",
            "profileId" to "local-jvm",
            "roleIds" to listOf("main"),
        )
}

private fun buildRejection(status: String): ObjectNode =
    sdkIdeJson.createObjectNode().put("status", status).apply {
        putArray("diagnostics")
            .addObject()
            .put("code", "BUILD_SELECTION_UNAVAILABLE")
            .put("message", "The reviewed Course build selection is unavailable.")
            .putObject("source")
            .put("file", "src/main/sarga/example/Course.sarga")
            .put("line", 9)
            .put("column", 4)
    }
