package aurora.dreamiverse.sarga.ide.contract.shared.contracts

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class ExecutionContractsIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun keepsBuildIdentityWhenLaunchingAReusedPreview() {
        val launch = previewLaunch()
        val target = launch.request.target
        val build =
            BuildRequest(
                target,
                "preview",
                "client",
                launch.destination.platform,
                launch.destination.architecture,
                "local",
                "build",
                ActionGrant(target.workspace, "build", true, target.graphFingerprint, "build-preview"),
            )
        val artifact = requireNotNull(launch.resolvedBuild)
        val output = BuildOutput(build, artifact, listOf(artifact), true, emptyList())
        val debug = ActionGrant(target.workspace, "debug", true, artifact.identity, "debug-preview")
        val runOnly = BuildRunRequest(output.request, launch.request)
        val combined = runOnly.copy(debugGrant = debug)
        val run = RunRef("client-1", artifact, launch.destination.id, combined.build.role, "1422")
        val log = Files.writeString(root.resolve("preview.log"), "Preview scene opened.\n")
        val session =
            RunSession(
                "preview-1",
                launch,
                listOf(run),
                OperationPhase.RUNNING,
                emptyList(),
                liveLogs = listOf(log.toUri()),
                nativeState = "ready",
            )
        val completion = reusedBuildEvent(output)

        assertTrue(output.reused)
        assertEquals(output.primary, session.roles.single().build)
        assertEquals(combined.launch.variant, combined.build.variant)
        assertEquals(artifact.identity, combined.debugGrant?.selectionFingerprint)
        assertEquals(completion.outputs.single(), session.launch.resolvedBuild)
        assertEquals(Result.Success(output), completion.terminal)
        assertNull(runOnly.debugGrant)
        assertNull(completion.snapshot)
        assertNull(completion.elapsed)
        assertEquals("client", session.roles.single().role)
        verifyReadyDestination(session)
        assertTrue(
            Files.isRegularFile(
                Path.of(
                    session.roles
                        .single()
                        .build.uri,
                ),
            ),
        )
    }

    private fun verifyReadyDestination(session: RunSession) {
        val destination = session.launch.destination
        val archive = checkNotNull(session.launch.resolvedBuild)
        assertTrue(archive.format in destination.launchFormats)
        assertTrue(
            destination.acceptsArguments &&
                session.launch.request.arguments
                    .isNotEmpty(),
        )
        assertEquals("1", destination.version)
        assertTrue(session.nativeState in destination.readiness)
        assertNull(session.installReceiptId)
        assertEquals("Preview scene opened.\n", Files.readString(Path.of(session.liveLogs.single())))
    }

    @Test
    fun retainsBreakpointRevisionsWhileMappingNativeFramesToAuthoring() {
        val launch = previewLaunch()
        val artifact = requireNotNull(launch.resolvedBuild)
        val target = launch.request.target
        val run = RunRef("client-1", artifact, launch.destination.id, "client", "1422")
        val source = Files.writeString(root.resolve("Camera.sarga"), "val camera = rig(\"orbit\")\n")
        val nativeFile = Files.writeString(root.resolve("Camera.cpp"), "auto Camera = MakeRig(\"orbit\");\n")
        val authored = spanOf(source, 5L, "rig")
        val native = spanOf(nativeFile, 2L, "MakeRig")
        val mapping = DebugSourceMapping(artifact.identity, native, authored)
        val breakpoint = BreakpointSpec(authored, "camera.isActive", 2, null, null)
        val binding = BreakpointBinding(breakpoint, "verified", native, null, mapping)
        val update = BreakpointUpdate(source.toUri(), "camera-source-v5", listOf(breakpoint))
        val thread = DebugThread("game-thread", "Game Thread")
        val session = DebugSessionRef(run, "debug-preview")
        val value = InspectionValue("camera", "Rig", "orbit", authored)
        val frame = DebugFrame(thread.id, "frame-1", "Camera setup", native, authored, listOf(value), mapping)
        val grant = ActionGrant(target.workspace, "debug", true, artifact.identity, "attach")
        val attach = DebugRequest(run, "PreviewWorld", artifact.identity, grant)
        val snapshot =
            DebugSnapshot(
                run,
                "paused",
                1L,
                launch.destination.capabilities,
                listOf(frame),
                listOf(binding),
                emptyList(),
                emptyList(),
                session.sessionId,
                attach.world,
                listOf(thread),
                value,
                thread.id,
                "breakpoint",
                allThreadsStopped = true,
            )
        val command = breakpointCommand(snapshot, update)

        assertEquals(snapshot.sessionId, command.sessionId)
        assertEquals(snapshot.stoppedThreadId, command.threadId)
        assertEquals(
            command.breakpointUpdate
                ?.breakpoints
                ?.single()
                ?.location,
            snapshot.frames.single().authored,
        )
        assertEquals(
            attach.expectedBuild,
            snapshot.bindings
                .single()
                .mapping
                ?.buildIdentity,
        )
        assertEquals("rig", textAt(requireNotNull(snapshot.frames.single().authored)))
        assertEquals("MakeRig", textAt(requireNotNull(snapshot.bindings.single().native)))
        verifyBreakpointStop(snapshot, update)
    }

    private fun verifyBreakpointStop(
        snapshot: DebugSnapshot,
        update: BreakpointUpdate,
    ) {
        val binding = snapshot.bindings.single()
        assertEquals("verified", binding.state)
        assertNull(binding.diagnostic)
        val spec = update.breakpoints.single()
        val mapping = checkNotNull(binding.mapping)
        assertEquals(update.source, mapping.authored.uri)
        assertEquals(binding.native, mapping.native)
        assertEquals("camera-source-v5", update.sourceFingerprint)
        assertEquals("camera.isActive", spec.condition)
        assertEquals(2, spec.hitCount)
        assertTrue(spec.logMessage == null && spec.exception == null)
        assertEquals("breakpoint", snapshot.stopReason)
        assertEquals(true, snapshot.allThreadsStopped)
        assertNull(snapshot.exitCode)
        assertTrue(snapshot.diagnostics.isEmpty())
        val frame = snapshot.frames.single()
        assertEquals("Camera setup", frame.title)
        assertEquals(checkNotNull(snapshot.evaluation).display, frame.values.single().display)
        assertNull(binding.sourceEvidence)
    }

    @Test
    fun associatesCaptureOutputWithTheRequestedEntityAndObservation() {
        val launch = previewLaunch()
        val target = launch.request.target
        val artifact = requireNotNull(launch.resolvedBuild)
        val run = RunRef("client-1", artifact, launch.destination.id, "client", "1422")
        val query = InspectionQuery(run, "PreviewWorld", "Camera", setOf("pose"), 7L)
        val source = Files.writeString(root.resolve("Camera.sarga"), "val camera = rig(\"orbit\")\n")
        val authored = spanOf(source, 5L, "orbit")
        val value = InspectionValue("rig", "String", textAt(authored), authored)
        val initial =
            RuntimeObservation(
                run,
                query.world,
                "live",
                7L,
                listOf(value),
                query.entity,
            )
        val observed =
            initial.copy(
                settings = mapOf("camera" to value.display),
                revision = "observation-7",
                profile = "preview",
                captureKinds = listOf("snapshot"),
            )
        val event = GameplayEvent(run, observed.sequence, "camera.changed", observed.entity, observed.values, authored)
        val grant = ActionGrant(target.workspace, "capture", true, artifact.identity, "capture-camera")
        val pending = CaptureRequest(query, "snapshot", Duration.ofSeconds(1), grant)
        assertNull(pending.reviewedObservation)
        val request = pending.copy(reviewedObservation = observed)
        val file = Files.writeString(root.resolve("camera-capture.json"), """{"camera":"orbit"}""")
        val receipt =
            RuntimeCapture(
                run,
                ArtefactRef(file.toUri(), "json", "camera-7", target, event.kind, event.source),
                "review",
                null,
                "preview",
                observed.settings,
                request.kind,
            )
        val result =
            receipt.copy(
                world = query.world,
                entity = query.entity,
                observationSequence = event.sequence,
                observationRevision = observed.revision,
            )

        assertEquals(request.query.run, result.run)
        assertEquals(request.query.observedAt, result.observationSequence)
        assertEquals(event.entity, result.entity)
        assertEquals(observed.world, result.world)
        assertTrue(initial.settings.isEmpty())
        assertNull(receipt.observationSequence)
        assertEquals(event.values.single().display, result.settings["camera"])
        assertEquals("""{"camera":"orbit"}""", Files.readString(Path.of(result.artefact.uri)))
        assertEquals("orbit", textAt(requireNotNull(result.artefact.source)))
        verifyReviewedCapture(request, result, event)
    }

    private fun verifyReviewedCapture(
        request: CaptureRequest,
        result: RuntimeCapture,
        event: GameplayEvent,
    ) {
        val observation = checkNotNull(request.reviewedObservation)
        val reading = observation.values.single()
        assertEquals(observation.run, event.run)
        assertEquals(result.run, observation.run)
        assertEquals("live", observation.mode)
        assertEquals(setOf("pose"), request.query.topics)
        assertNull(request.query.recordedReceiptId)
        assertEquals("String", reading.type)
        assertEquals(reading.display, textAt(checkNotNull(reading.source)))
        assertTrue(observation.sources.isEmpty())
        assertTrue(result.kind in observation.captureKinds)
        assertEquals(request.grant.selectionFingerprint, result.run.build.identity)
        assertEquals(Duration.ofSeconds(1), request.duration)
        assertEquals(observation.revision, result.observationRevision)
        assertEquals(observation.profile, result.profile)
        assertEquals("review", result.scene)
        assertNull(result.frame)
    }

    @Test
    fun keepsAnUnboundBreakpointSeparateFromAFrameWithoutSourceMapping() {
        val source = Files.writeString(root.resolve("Camera.sarga"), "val camera = rig(\"orbit\")\n")
        val authored = spanOf(source, 5L, "rig")
        val spec = BreakpointSpec(authored, null, null, null, null)
        val binding = BreakpointBinding(spec, "pending", null, null)
        val frame = DebugFrame("game-thread", "paused-native", "Camera setup", null, null, emptyList())

        assertNull(frame.mapping)
        assertNull(binding.mapping)
        assertNull(binding.native)
        assertNull(binding.authored)
        assertEquals("rig", textAt(binding.spec.location))
    }

    private fun breakpointCommand(
        snapshot: DebugSnapshot,
        update: BreakpointUpdate,
    ): DebugCommand =
        DebugCommand(
            snapshot.run,
            "setBreakpoints",
            snapshot.frames.single().frameId,
            update.breakpoints.single(),
            null,
            snapshot.revision,
            snapshot.sessionId,
            snapshot.stoppedThreadId,
            null,
            update,
        )

    private fun previewLaunch(): LaunchPlan {
        val workspace = WorkspaceRef("review", root.toUri(), 1L)
        val target = TargetRef(workspace, ":preview", "review", "sarga", "graph-1", SourceDialect.KOTLIN)
        val path = Files.writeString(root.resolve("preview-build.json"), """{"variant":"preview","role":"client"}""")
        val build = ArtefactRef(path.toUri(), "json", "preview-build-1", target, "build", null)
        val capabilities = CapabilitySet(setOf("run", "debug", "inspect"), emptyMap(), target.graphFingerprint)
        val destination =
            RunDestination(
                "desktop",
                "macos",
                "local",
                "1",
                "arm64",
                capabilities,
                launchFormats = listOf("json"),
                readiness = listOf("ready"),
                acceptsArguments = true,
            )
        val grant = ActionGrant(workspace, "run", true, build.identity, "launch-preview")
        val request =
            LaunchRequest(
                target,
                build,
                destination.id,
                "preview",
                "Game",
                "Preview",
                listOf("--review"),
                listOf("client"),
                true,
                grant,
            )
        return LaunchPlan(request, destination, build, emptyList())
    }

    private fun spanOf(
        file: Path,
        revision: Long,
        token: String,
    ): SourceSpan {
        val start = Files.readString(file).indexOf(token)
        return SourceSpan(file.toUri(), revision, Range(start, start + token.length))
    }

    private fun textAt(span: SourceSpan): String =
        Files.readString(Path.of(span.uri)).substring(span.range.start, span.range.end)
}

private fun reusedBuildEvent(output: BuildOutput): OperationEvent<BuildOutput> =
    OperationEvent(
        "build-preview",
        2L,
        "build",
        OperationPhase.REUSED,
        null,
        output.produced,
        output.diagnostics,
        Result.success(output),
    )
