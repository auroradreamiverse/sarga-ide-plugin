package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugCommand
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugFrame
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkRunReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files
import java.nio.file.Path

class SdkDebugRepliesTest {
    @TempDir
    lateinit var root: Path

    private lateinit var channel: SdkConnection
    private lateinit var replies: SdkDebugReplies
    private lateinit var observed: ObjectNode
    private lateinit var current: DebugSnapshot
    private lateinit var command: DebugCommand

    @BeforeEach
    fun selectTheRecordedCourseStop() {
        val project = root.toRealPath()
        val sdk = project.resolve("sarga")
        val workspace = WorkspaceRef("course", project.toUri(), 1)
        val declarations =
            Files.writeString(
                project.resolve("sarga.project.json"),
                """{"targets":[{"id":":course"}]}""",
            )
        val graph = artefactDigest(declarations)
        val target = TargetRef(workspace, ":", "course", sdk.toString(), graph, SourceDialect.KOTLIN)
        observed =
            checkNotNull(javaClass.getResourceAsStream("/sdk-runtime-replies/course-debug.json"))
                .use { sdkIdeJson.readTree(it) as ObjectNode }
        val stack = response("stack")
        val top = stack.items("frames").first()
        val source = top.required("source")
        val session = sdkIdeText(stack, "sessionId")
        val thread = sdkIdeText(top, "threadId")
        val revision = stack.debugLong("stopRevision")
        val build =
            ArtefactRef(project.resolve("Course.uproject").toUri(), "sarga.artifact.uri", graph, target, null, null)
        val review =
            SdkRunReview(
                "vinyasa-57bae163-a8be-4e15-918e-dc8cc2c661b1",
                session,
                "course-sdk",
                graph,
                "review",
                "plan",
                graph,
            )
        val run =
            RunRef(
                "course",
                build,
                "desktop-standalone",
                "client",
                sdkIdeText(source, "nativeInputId"),
                nativeRunId = sdkIdeText(source, "unitId"),
                sdkReview = review,
            )
        channel = SdkConnection(sdk, workspace, "course-sdk", emptySet(), emptySet())
        replies = SdkDebugReplies(SdkRunBinding(channel, run, null))
        current =
            DebugSnapshot(
                run,
                "stopped",
                revision,
                CapabilitySet(emptySet(), emptyMap(), "course-sdk"),
                emptyList(),
                emptyList(),
                emptyList(),
                emptyList(),
                session,
                stoppedThreadId = thread,
            )
        command =
            DebugCommand(run, "stack", sdkIdeText(top, "frameId"), null, null, revision, session, threadId = thread)
    }

    @AfterEach
    fun closeWorkspaceBinding() = channel.close()

    @Test
    fun keepsRecordedThreadsFramesAndRegistersAtTheSameStop() {
        val threads = replies.decode(current, command, "threads", response("threads"))
        val unrelated = DebugFrame("other-thread", "other-frame", "another thread", null, null, emptyList())
        val stack = replies.decode(threads.copy(frames = listOf(unrelated)), command, "stack", response("stack"))
        val scopes = replies.decode(stack, command, "scopes", response("scopes"))
        val values = replies.decode(scopes, command, "variables", response("variables"))
        assertEquals(unrelated, values.frames.first())
        assertEquals("mach_msg2_trap", values.frames[1].title)
        assertNull(values.frames[1].native)
        assertEquals("Locals", values.scopes.first().name)
        assertEquals("1", values.scopes.first().reference)
        assertEquals("x0", values.variables.first().name)
        assertEquals("0x0000000010004005", values.variables.first().display)
        assertEquals(current.revision, values.revision)
        assertEquals(current.sessionId, values.sessionId)
    }

    @Test
    fun keepsTheNativeFrameWhenTheSdkHasNoSourceLocation() {
        val stack = response("stack")
        val top = stack.items("frames").first() as ObjectNode
        top.putNull("source")

        val frame = replies.decode(current, command, "stack", stack).frames.first()

        assertEquals(sdkIdeText(top, "frameId"), frame.frameId)
        assertEquals(sdkIdeText(top, "label"), frame.title)
        assertNull(frame.native)
        assertNull(frame.authored)
    }

    @ParameterizedTest
    @ValueSource(strings = ["sessionId", "stopRevision", "threadId"])
    fun rejectsStackEvidenceFromADifferentStopOrThread(field: String) {
        val reply = response("stack")
        val first = reply.items("frames").first() as ObjectNode
        if (field == "stopRevision") first.put(field, current.revision + 1) else first.put(field, "different")
        val failure =
            assertThrows(IllegalArgumentException::class.java) { replies.decode(current, command, "stack", reply) }
        val expected =
            if (field == "threadId") {
                "Sarga returned a frame from another thread."
            } else {
                "Sarga returned debugger data for a different session or stopped revision."
            }
        assertEquals(expected, failure.message)
    }

    @ParameterizedTest
    @ValueSource(strings = ["frameId", "threadId"])
    fun rejectsScopesForAnotherFrame(field: String) {
        val stack = replies.decode(current, command, "stack", response("stack"))
        val scopes = response("scopes")
        (scopes.items("scopes").first() as ObjectNode).put(field, "foreign")
        val error =
            assertThrows(IllegalArgumentException::class.java) { replies.decode(stack, command, "scopes", scopes) }
        assertEquals("Sarga returned a scope from another frame.", error.message)
    }

    @Test
    fun evaluatesStructuredCourseValuesWithoutLosingTheirTypesOrHandles() {
        val evaluation =
            sdkIdeJson.readTree(
                """
                {"value":{"label":"course","valueType":"CourseState","childReference":"locals:course",
                  "value":["record",{"paused":["logical",false],
                     "checkpoints":["sequence",[["text","Tee"],["number","2"]]],
                    "profile":["section","round"],"mesh":["reference",["output","course","mesh"]],"winner":["null"]}]}}
                """.trimIndent(),
            )
        val resolved = replies.decode(current, command, "evaluate", evaluation)
        val value = checkNotNull(resolved.evaluation)
        assertEquals("locals:course", value.childReference)
        assertEquals("CourseState", value.type)
        assertEquals(
            "{paused: false, checkpoints: [Tee, 2], profile: round, mesh: output:course:mesh, winner: null}",
            value.display,
        )
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "[\"logical\",\"false\"]",
            "[\"logical\"]",
            "[\"record\",[]]",
            "[\"sequence\",{}]",
            "[\"reference\",false]",
        ],
    )
    fun refusesMalformedPayloadRatherThanShowingAnInventedValue(payload: String) {
        val reply = response("variables")
        (reply.items("variables").first() as ObjectNode).set<JsonNode>("value", sdkIdeJson.readTree(payload))
        assertThrows(IllegalArgumentException::class.java) { replies.decode(current, command, "variables", reply) }
    }

    @Test
    fun releasesStoppedDataOnlyForAnAcknowledgedResumeOrDetach() {
        val stopped = replies.decode(current, command, "stack", response("stack"))

        fun state(name: String): JsonNode = sdkIdeJson.createObjectNode().put("state", name)
        assertEquals(stopped, replies.decode(stopped, command, "pause", state("pausing")))
        val running = replies.decode(stopped, command, "continue", state("continued"))
        val detached = replies.decode(stopped, command, "detach", state("detached"))
        assertEquals("running", running.mode)
        assertEquals("terminated", detached.mode)
        assertTrue(running.frames.isEmpty() && detached.frames.isEmpty())
        assertThrows(
            IllegalArgumentException::class.java,
        ) { replies.decode(stopped, command, "continue", state("pausing")) }
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "verified",
            "legacy generated location",
            "foreign build",
            "missing build pin",
            "changed generated file",
            "changed authored file",
            "no generated digest",
            "invalid native line",
        ],
    )
    fun mapsOnlySourceLocationsThatBelongToTheSavedBuild(scenario: String) {
        val project = root.toRealPath()
        val authoredPath = project.resolve("distance-assertions.sarga")
        checkNotNull(javaClass.getResourceAsStream("/sdk-test-matrices/distance-assertions.sarga"))
            .use { Files.copy(it, authoredPath) }
        val nativePath =
            Files.writeString(
                project.resolve("generated-distance.py"),
                "def check_distance(actual, expected):\n    return actual == expected\n",
            )
        val stack = response("stack")
        val evidence = stack.items("frames").first().required("source") as ObjectNode
        evidence.put("buildFingerprint", current.run.sdkReview?.buildFingerprint)
        evidence.put("generatedDigest", artefactDigest(nativePath))
        evidence
            .putObject("nativeLocation")
            .put("file", nativePath.toString())
            .put("line", 2)
            .put("column", 5)
        val document = SdkEditorDocument.readSaved(project, authoredPath.toUri(), null)
        evidence.set<JsonNode>("authoredRange", sdkIdeJson.valueToTree(document.wireRange(Range(0, 0))))
        when (scenario) {
            "legacy generated location" -> {
                evidence.putNull("nativeLocation").put("firstLine", 2)
                evidence.put("nativeInputId", nativePath.toUri().toASCIIString())
            }

            "foreign build" -> {
                evidence.put("buildFingerprint", "other-build")
            }

            "missing build pin" -> {
                evidence.remove("buildFingerprint")
            }

            "changed generated file" -> {
                Files.writeString(nativePath, "modified after the stop")
            }

            "changed authored file" -> {
                Files.writeString(authoredPath, "modified after the stop")
            }

            "no generated digest" -> {
                evidence.remove("generatedDigest")
            }

            "invalid native line" -> {
                (evidence.required("nativeLocation") as ObjectNode).put("line", 0)
            }
        }

        val frame = replies.decode(current, command, "stack", stack).frames.first()
        val linked = scenario in setOf("verified", "legacy generated location")
        val authoredOnly = scenario in setOf("changed generated file", "invalid native line")
        val nativeOnly = scenario in setOf("changed authored file", "no generated digest")
        assertEquals(nativePath.toUri().takeIf { linked || nativeOnly }, frame.native?.uri)
        assertEquals(authoredPath.toUri().takeIf { linked || authoredOnly }, frame.authored?.uri)
        if (linked) {
            assertEquals(current.run.build.identity, frame.mapping?.buildIdentity)
        } else {
            assertNull(frame.mapping)
        }
        assertEquals(sdkIdeText(evidence, "unitId"), frame.sourceEvidence?.unitId)
    }

    @ParameterizedTest
    @ValueSource(strings = ["relative file", "wrong syntax URI", "same reviewed file"])
    fun showsOnlySourceLocationsThatResolveToOwnedFilesAtTheCourseStop(reason: String) {
        val project = root.toRealPath()
        val authoredPath = project.resolve("distance-assertions.sarga")
        checkNotNull(javaClass.getResourceAsStream("/sdk-test-matrices/distance-assertions.sarga"))
            .use { Files.copy(it, authoredPath) }
        val stack = response("stack")
        val evidence = stack.items("frames").first().required("source") as ObjectNode
        evidence.put("buildFingerprint", current.run.sdkReview?.buildFingerprint)
        evidence.put("generatedDigest", artefactDigest(authoredPath))
        val locator =
            when (reason) {
                "relative file" -> authoredPath.fileName.toString()
                "wrong syntax URI" -> "https://example.invalid/saved-distance.sarga"
                else -> authoredPath.toUri().toASCIIString()
            }
        evidence.putObject("nativeLocation").put("file", locator).put("line", 1)
        val source = SdkEditorDocument.readSaved(project, authoredPath.toUri(), null)
        evidence.set<JsonNode>("authoredRange", sdkIdeJson.valueToTree(source.wireRange(Range(0, 0))))

        val frame = replies.decode(current, command, "stack", stack).frames.first()

        val same = reason == "same reviewed file"
        assertEquals(authoredPath.toUri().takeIf { same }, frame.native?.uri)
        assertEquals(authoredPath.toUri().takeUnless { same }, frame.authored?.uri)
        assertNull(frame.mapping)
        assertEquals(sdkIdeText(evidence, "unitId"), frame.sourceEvidence?.unitId)
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            """["text",null]""",
            """["number",1]""",
            """["section",{}]""",
            """["reference",["output",1]]""",
            """{"kind":"logical"}""",
            """["null",1]""",
        ],
    )
    fun keepsInvalidNestedCourseValuesOutOfTheDebuggerView(payload: String) {
        val reply = response("variables")
        val value = reply.items("variables").first() as ObjectNode
        val root = sdkIdeJson.createArrayNode().add("record")
        root.addObject().set<JsonNode>("round", sdkIdeJson.readTree(payload))
        value.set<JsonNode>("value", root)

        assertThrows(IllegalArgumentException::class.java) { replies.decode(current, command, "variables", reply) }
    }

    @Test
    fun refusesAnUnknownNativeValueKindRatherThanGuessingItsPresentation() {
        val reply = response("variables")
        val value = reply.items("variables").first() as ObjectNode
        value.putArray("value").add("unknown-engine-value").add("Course")

        val rejected =
            assertThrows(IllegalStateException::class.java) {
                replies.decode(current, command, "variables", reply)
            }

        assertEquals("Sarga returned an unknown debugger value type.", rejected.message)
    }

    private fun response(action: String): ObjectNode = observed.required(action).deepCopy<ObjectNode>()
}
