package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BreakpointSpec
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BreakpointUpdate
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugCommand
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkRunReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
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
import java.nio.file.Files
import java.nio.file.Path

@EnabledOnOs(OS.LINUX, OS.MAC)
class SdkDebugControlsTest {
    @TempDir
    lateinit var root: Path

    private lateinit var replay: SdkRequestReplay
    private lateinit var controls: SdkDebugControls
    private lateinit var saved: JsonNode
    private lateinit var actions: JsonNode
    private lateinit var stopped: DebugSnapshot
    private lateinit var thread: String
    private lateinit var frame: String

    @BeforeEach
    fun selectTheOriginalCourseDebuggerStop() {
        replay = SdkRequestReplay(root, "course")
        val project = replay.scope.root
        val declarations =
            Files.writeString(
                project.resolve("sarga.project.json"),
                """{"targets":[{"id":":course"}]}""",
            )
        saved = capture("course-debug.json")
        actions = capture("course-debug-actions.json")
        val stack = saved.required("stack")
        val top = stack.items("frames").first()
        val source = top.required("source")
        thread = sdkIdeText(top, "threadId")
        frame = sdkIdeText(top, "frameId")
        val digest = artefactDigest(declarations)
        val review =
            SdkRunReview(
                "vinyasa-57bae163-a8be-4e15-918e-dc8cc2c661b1",
                "recorded-sdk-host",
                "recorded-sdk",
                digest,
                "review",
                "plan",
                digest,
            )
        val build =
            ArtefactRef(
                project.resolve("Course.uproject").toUri(),
                "sarga.artifact.uri",
                digest,
                replay.target,
                null,
                null,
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
        controls = SdkDebugControls(SdkRunBinding(replay.channel, run, null))
        stopped =
            DebugSnapshot(
                run,
                "stopped",
                stack.debugLong("stopRevision"),
                controls.capabilities(actions.required("capabilities")),
                emptyList(),
                emptyList(),
                emptyList(),
                emptyList(),
                sdkIdeText(stack, "sessionId"),
                stoppedThreadId = thread,
            )
    }

    @AfterEach
    fun closeWorkspaceBinding() = replay.close()

    @Test
    fun forwardsCourseThreadStackScopeAndRegisterRequestsAtTheSelectedStop() {
        listOf(
            "threads",
            "stack",
            "scopes",
            "variables",
        ).forEach { replay.respond("debug.control", saved.required(it)) }
        val stack = apply(apply(stopped, "threads"), "stack")
        val scopes = apply(stack, "scopes")
        val values =
            success(
                controls.apply(scopes, command("variables").copy(variablesReference = "3")),
            )
        assertEquals(thread, stack.threads.first().id)
        assertEquals("mach_msg2_trap", stack.frames.first().title)
        assertEquals("Locals", scopes.scopes.first().name)
        assertEquals("x0", values.variables.first().name)
        assertEquals("0x0000000010004005", values.variables.first().display)
        assertEquals(
            thread,
            replay
                .payload(1)
                .required("arguments")
                .required("threadId")
                .textValue(),
        )
        assertEquals(
            frame,
            replay
                .payload(2)
                .required("arguments")
                .required("frameId")
                .textValue(),
        )
        assertEquals(
            "3",
            replay
                .payload(3)
                .required("arguments")
                .required("reference")
                .textValue(),
        )
        for (index in 0..3) {
            assertEquals(stopped.sessionId, sdkIdeText(replay.payload(index), "sessionId"))
            assertEquals(stopped.revision, replay.payload(index).debugLong("stopRevision"))
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["evaluate", "evaluate.hover"])
    fun preservesTheActualCourseExpressionAndSelectsTheProperEvaluationContext(action: String) {
        replay.respond("debug.control", actions.required("evaluate"))
        val snapshot = success(controls.apply(stopped, command(action).copy(expression = "1 + 6")))
        assertEquals("7", checkNotNull(snapshot.evaluation).display)
        val payload = replay.payload(0)
        assertEquals("evaluate", sdkIdeText(payload, "action"))
        assertEquals(frame, sdkIdeText(payload.required("arguments"), "frameId"))
        assertEquals("1 + 6", sdkIdeText(payload.required("arguments"), "expression"))
        val expected = if (action == "evaluate.hover") "hover" else "watch"
        assertEquals(expected, sdkIdeText(payload.required("arguments"), "context"))
    }

    @ParameterizedTest
    @ValueSource(strings = ["resume", "configuration-done"])
    fun releasesTheCourseStopOnlyAfterTheNativeResumeAcknowledgement(action: String) {
        val native = actions.required("resume")
        val session = sdkIdeText(native, "sessionId")
        val paused = stopped.copy(sessionId = session)
        replay.respond("debug.control", native)
        val resumed = apply(paused, action)
        assertEquals("running", resumed.mode)
        assertNull(resumed.stoppedThreadId)
        assertEquals("resume", sdkIdeText(replay.payload(0), "action"))
        assertEquals(thread, sdkIdeText(replay.payload(0).required("arguments"), "threadId"))
    }

    @Test
    fun acceptsPauseAndDetachWithoutSendingAStoppedRevision() {
        val pause = actions.required("pause")
        val running = stopped.copy(mode = "running", sessionId = sdkIdeText(pause, "sessionId"), stoppedThreadId = null)
        replay.respond("debug.control", pause)
        replay.respond("debug.control", actions.required("detach"))
        assertEquals(
            running,
            success(controls.apply(running, command("pause").copy(scopeRevision = null, threadId = null))),
        )
        val detached = success(controls.apply(stopped, command("detach").copy(scopeRevision = null)))
        assertEquals("terminated", detached.mode)
        assertFalse(replay.payload(0).has("stopRevision"))
        assertTrue(replay.payload(0).required("arguments").isEmpty)
        assertFalse(replay.payload(1).has("stopRevision"))
    }

    @Test
    fun preservesTheObserveOnlyCapabilityAndDenial() {
        val caps = actions.required("capabilities").deepCopy<ObjectNode>().put("configurationStop", false)
        caps.putArray("controls").add("detach")
        val current = stopped.copy(capabilities = controls.capabilities(caps))
        assertEquals(setOf("detach", "debug.observe"), current.capabilities.available)
        assertEquals("sdk.debug-observation-only", failure(controls.apply(current, command("variables"))))
        assertEquals(0L, replay.requestCount())
    }

    @ParameterizedTest
    @ValueSource(strings = ["stale", "unselected", "running", "unknown", "unadvertised"])
    fun declinesUnsupportedAndStaleControlsWithoutContactingTheNativeDebugger(dimension: String) {
        val active = if (dimension == "running") stopped.copy(stoppedThreadId = null) else stopped
        val requested =
            when (dimension) {
                "stale" -> command("stack").copy(scopeRevision = stopped.revision + 1)
                "unselected" -> command("stack").copy(scopeRevision = null)
                "unknown" -> command("configuration.custom")
                else -> command("stack")
            }
        val available =
            if (dimension == "unadvertised") {
                val partial = actions.required("capabilities").deepCopy<ObjectNode>()
                partial.putArray("controls").add("resume")
                active.copy(capabilities = controls.capabilities(partial))
            } else {
                active
            }
        val expected =
            if (dimension in
                setOf("unknown", "unadvertised")
            ) {
                "sdk.debug-control"
            } else {
                "sdk.debug-stale-stop"
            }
        assertEquals(expected, failure(controls.apply(available, requested)))
        assertEquals(0L, replay.requestCount())
    }

    @ParameterizedTest
    @ValueSource(strings = ["stack", "scopes", "variables", "evaluate", "resume", "step-in"])
    fun refusesIncompleteOrUnsupportedControlArguments(action: String) {
        val requested =
            when (action) {
                "stack" -> command(action).copy(threadId = null)
                "scopes" -> command(action).copy(frameId = null)
                "resume" -> command(action).copy(singleThread = true)
                "step-in" -> command(action).copy(steppingGranularity = "instruction")
                else -> command(action)
            }
        assertThrows(IllegalArgumentException::class.java) { controls.apply(stopped, requested) }
        assertEquals(0L, replay.requestCount())
    }

    @ParameterizedTest
    @ValueSource(strings = ["action", "sessionId", "stopRevision", "overflow"])
    fun rejectsADebuggerReplyForAnotherActionOrStop(dimension: String) {
        val reply = saved.required("stack").deepCopy<ObjectNode>()
        when (dimension) {
            "action" -> {
                reply.put("action", "threads")
            }

            "sessionId" -> {
                reply.put("sessionId", "another-session")
            }

            "overflow" -> {
                reply.put(
                    "stopRevision",
                    java.math.BigInteger.ONE
                        .shiftLeft(64)
                        .add(java.math.BigInteger.ONE),
                )
            }

            else -> {
                reply.put("stopRevision", stopped.revision + 1)
            }
        }
        replay.respond("debug.control", reply)
        assertThrows(IllegalArgumentException::class.java) { controls.apply(stopped, command("stack")) }
        assertEquals(1L, replay.requestCount())
    }

    @Test
    fun retainsTheOriginalSdkFailureWhenTheStopExpiresDuringTheRequest() {
        replay.fail("debug.control", "DEBUG_STALE_STOP")
        assertEquals("DEBUG_STALE_STOP", failure(controls.apply(stopped, command("stack"))))
    }

    @Test
    fun pinsBreakpointOptionsAndKeepsBindingsInEditorOrder() {
        val update = breakpointUpdate()
        val reply = breakpointReply()
        val rows = reply.withArray("bindings")
        rows
            .addObject()
            .put("breakpointId", "1")
            .put("state", "unsupported")
            .put("reason", "Unsupported exception filter.")
        rows
            .addObject()
            .put("breakpointId", "0")
            .put("state", "pending")
            .putNull("nativeLocation")
        replay.respond("debug.control", reply)
        val replace = command("breakpoints.replace").copy(scopeRevision = null, breakpointUpdate = update)

        val bindings = success(controls.apply(stopped, replace)).bindings

        assertEquals(update.breakpoints, bindings.map { it.spec })
        assertEquals(listOf("pending", "unsupported"), bindings.map { it.state })
        assertEquals("Unsupported exception filter.", bindings.last().diagnostic?.message)
        assertNull(bindings.first().native)
        val payload = replay.payload(0)
        assertFalse(payload.has("stopRevision"))
        val args = payload.required("arguments")
        assertEquals(update.source.toASCIIString(), sdkIdeText(args, "sourceUri"))
        assertEquals(update.sourceFingerprint, sdkIdeText(args, "sourceDigest"))
        val sent = args.items("breakpoints").toList()
        assertEquals(listOf("0", "1"), sent.map { sdkIdeText(it, "breakpointId") })
        assertEquals("metres > 0", sdkIdeText(sent.first(), "condition"))
        assertEquals("2", sdkIdeText(sent.first(), "hitCount"))
        assertEquals("Length {metres}", sdkIdeText(sent.first(), "logText"))
        assertEquals("cpp_throw", sdkIdeText(sent.last(), "exceptionFilter"))
    }

    @ParameterizedTest
    @ValueSource(strings = ["current", "changed generated file", "unrelated build"])
    fun showsAMappedBreakpointOnlyForTheCurrentGeneratedFileAndBuild(scenario: String) {
        val update = breakpointUpdate()
        val native =
            Files.writeString(
                replay.scope.root.resolve("GeneratedDistance.cpp"),
                "double Metres = 0.0;\n",
            )
        val source = update.breakpoints.first().location
        val authored = SdkEditorDocument.readSaved(replay.scope.root, update.source, update.sourceFingerprint)
        val evidence =
            saved
                .required("stack")
                .items("frames")
                .first()
                .required("source")
                .deepCopy<ObjectNode>()
        evidence.put("buildFingerprint", stopped.run.sdkReview?.buildFingerprint)
        evidence.put("generatedDigest", artefactDigest(native))
        evidence
            .putObject("nativeLocation")
            .put("file", native.toString())
            .put("line", 1)
            .put("column", 1)
        evidence.set<JsonNode>("authoredRange", sdkIdeJson.valueToTree(authored.wireRange(source.range)))
        when (scenario) {
            "changed generated file" -> Files.writeString(native, "double Metres = 1.0;\n")
            "unrelated build" -> evidence.put("buildFingerprint", "other-build")
        }
        val reply = breakpointReply()
        val rows = reply.putArray("bindings")
        rows
            .addObject()
            .put("breakpointId", "0")
            .put("state", "bound")
            .set<JsonNode>("nativeLocation", evidence)
        rows.addObject().put("breakpointId", "1").put("state", "pending")
        replay.respond("debug.control", reply)
        val replace = command("breakpoints.replace").copy(scopeRevision = null, breakpointUpdate = update)

        val binding = success(controls.apply(stopped, replace)).bindings.first()
        assertEquals("bound", binding.state)
        assertEquals(sdkIdeText(evidence, "unitId"), binding.sourceEvidence?.unitId)
        val matching = scenario == "current"
        assertEquals(native.toUri().takeIf { matching }, binding.native?.uri)
        assertEquals(
            stopped.run.build.identity
                .takeIf { matching },
            binding.mapping?.buildIdentity,
        )
        assertEquals(update.source.takeUnless { scenario == "unrelated build" }, binding.authored?.uri)
    }

    @ParameterizedTest
    @ValueSource(strings = ["missing", "duplicate", "foreign id", "unknown status"])
    fun rejectsAmbiguousBreakpointRepliesForTheSavedSource(dimension: String) {
        val reply = breakpointReply()
        val rows = reply.withArray("bindings")
        rows.addObject().put("breakpointId", "0").put("state", "bound")
        when (dimension) {
            "duplicate" -> {
                rows.addObject().put("breakpointId", "1").put("state", "pending")
                rows.add(rows.first().deepCopy<JsonNode>())
            }

            "foreign id" -> {
                rows.addObject().put("breakpointId", "2").put("state", "pending")
            }

            "unknown status" -> {
                rows.addObject().put("breakpointId", "1").put("state", "other")
            }
        }
        replay.respond("debug.control", reply)
        val replace = command("breakpoints.replace").copy(scopeRevision = null, breakpointUpdate = breakpointUpdate())

        val rejected = assertThrows(IllegalArgumentException::class.java) { controls.apply(stopped, replace) }

        val message =
            if (dimension == "unknown status") {
                "Sarga returned an invalid breakpoint status."
            } else {
                "Sarga returned a different breakpoint selection."
            }
        assertEquals(message, rejected.message)
        assertEquals(1L, replay.requestCount())
    }

    @ParameterizedTest
    @ValueSource(strings = ["edited file", "different source", "wrong saved digest"])
    fun refusesBreakpointEditsOutsideTheExactSavedRevision(dimension: String) {
        val approved = breakpointUpdate()
        val first = approved.breakpoints.first()
        val path = Path.of(approved.source)
        val changed =
            when (dimension) {
                "edited file" -> {
                    Files.writeString(path, Files.readString(path) + "\n")
                    approved
                }

                "different source" -> {
                    val other = path.resolveSibling("another.sarga").toUri()
                    approved.copy(breakpoints = listOf(first.copy(location = first.location.copy(uri = other))))
                }

                else -> {
                    val wrong = first.copy(location = first.location.copy(contentDigest = "0".repeat(64)))
                    approved.copy(breakpoints = listOf(wrong))
                }
            }
        val replace = command("breakpoints.replace").copy(scopeRevision = null, breakpointUpdate = changed)
        assertThrows(IllegalArgumentException::class.java) { controls.apply(stopped, replace) }
        assertEquals(0L, replay.requestCount())
    }

    private fun breakpointUpdate(): BreakpointUpdate {
        val path = replay.scope.root.resolve("distance-assertions.sarga")
        checkNotNull(javaClass.getResourceAsStream("/sdk-test-matrices/distance-assertions.sarga"))
            .use { Files.copy(it, path) }
        val source = Files.readString(path)
        val offset = source.indexOf("val passed")
        require(offset >= 0)
        val digest = artefactDigest(path)
        val span = SourceSpan(path.toUri(), null, Range(offset, offset), digest)
        val conditional = BreakpointSpec(span, "metres > 0", 2, "Length {metres}", null)
        val exception = BreakpointSpec(span, null, null, null, "cpp_throw")
        return BreakpointUpdate(path.toUri(), digest, listOf(conditional, exception))
    }

    private fun breakpointReply(): ObjectNode =
        sdkIdeJson
            .createObjectNode()
            .put("sessionId", stopped.sessionId)
            .put("action", "replaceBreakpoints")

    private fun apply(
        before: DebugSnapshot,
        action: String,
    ): DebugSnapshot = success(controls.apply(before, command(action)))

    private fun command(action: String): DebugCommand =
        DebugCommand(stopped.run, action, frame, null, null, stopped.revision, stopped.sessionId, threadId = thread)

    private fun success(result: Result<DebugSnapshot>): DebugSnapshot = (result as Result.Success).value

    private fun failure(result: Result<DebugSnapshot>): String = (result as Result.Failure).diagnostics.single().code

    private fun capture(name: String): JsonNode =
        checkNotNull(javaClass.getResourceAsStream("/sdk-runtime-replies/$name")).use { sdkIdeJson.readTree(it) }
}
