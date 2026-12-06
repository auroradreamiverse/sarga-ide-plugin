package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugCommand
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugLaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSessionAdoption
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSessionRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class SdkDebugRouteTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun rejectsControlsForARetainedRunWithoutItsOwningTarget() {
        val target = target()
        SargaSdkAdapter().use { sdk -> verifyRunControls(sdk, run(null), target.workspace, "sdk.run-unknown") }
    }

    @Test
    fun reportsTheMissingPinnedSdkForLaunchAndForTheRetainedRunsOwningTarget() {
        val target = target()
        val grant = approve(target.workspace, "debug.launch")
        val run = run(target)
        val launch =
            LaunchRequest(
                target,
                run.build,
                run.destinationId,
                "development",
                ":course-play",
                null,
                emptyList(),
                listOf(run.role),
                true,
                grant,
            )
        SargaSdkAdapter().use { sdk ->
            assertDiagnostic("sdk.connection", sdk.checkManagedAttach(target, run.destinationId))
            assertOperation("sdk.connection", sdk.launch(DebugLaunchRequest(launch, grant)))
            verifyRunControls(sdk, run, target.workspace, "sdk.connection")
        }
    }

    private fun verifyRunControls(
        sdk: SargaSdkAdapter,
        run: RunRef,
        workspace: WorkspaceRef,
        expected: String,
    ) {
        val session = "course-editor"
        val snapshot =
            DebugSnapshot(
                run,
                "interactive",
                1,
                CapabilitySet(setOf("configurationDone"), emptyMap(), "course-stop"),
                emptyList(),
                emptyList(),
                emptyList(),
                emptyList(),
                session,
            )
        val attach = DebugRequest(run, "/Game/Course", run.build.identity, approve(workspace, "debug.attach"))
        assertOperation(expected, sdk.attach(attach))
        assertOperation(expected, sdk.adopt(DebugSessionAdoption(snapshot, approve(workspace, "debug.launch"))))
        assertOperation(expected, sdk.observe(DebugSessionRef(run, session)))
        assertDiagnostic(expected, sdk.command(DebugCommand(run, "configurationDone", null, null, null, null, session)))
        assertDiagnostic(expected, sdk.detach(run))
    }

    private fun target(): TargetRef =
        TargetRef(
            WorkspaceRef("course", root.toRealPath().toUri(), 1),
            ":",
            "course",
            root.resolve("missing-sdk/bin/sarga").toString(),
            "course-graph",
            SourceDialect.KOTLIN,
        )

    private fun run(target: TargetRef?): RunRef {
        val build =
            ArtefactRef(
                root.resolve("Course.uproject").toUri(),
                "sarga.artifact.uri",
                "course-descriptor-digest",
                target,
                null,
                null,
                "course-build",
            )
        return RunRef("retained-course-run", build, "desktop-packaged", "editor", "course-process")
    }

    private fun approve(
        workspace: WorkspaceRef,
        action: String,
    ): ActionGrant = ActionGrant(workspace, action, true, "course-graph", "reviewed course")

    private fun assertOperation(
        expected: String,
        operation: Operation<DebugSnapshot>,
    ) {
        val terminal = operation.events().use { it.toList().last() }
        assertEquals(OperationPhase.FAILED, terminal.phase)
        assertEquals(emptyList<ArtefactRef>(), terminal.outputs)
        assertDiagnostic(expected, terminal.terminal)
    }

    private fun assertDiagnostic(
        expected: String,
        result: Result<*>?,
    ) {
        val failure = assertInstanceOf(Result.Failure::class.java, result)
        assertEquals(expected, failure.diagnostics.single().code)
    }
}
