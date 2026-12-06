package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestination
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunSession
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkRunReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.URI

class IntellijLaunchBindingTest {
    private val root = URI("file:///course/")
    private val target =
        TargetRef(
            WorkspaceRef("course", root, 6),
            ":course",
            "editor",
            "sarga-main",
            "course-graph",
            SourceDialect.KOTLIN,
        )
    private val desktop = destination("desktop-packaged")
    private val build =
        BuildAction(
            "unreal-package-course",
            "desktop-editor",
            listOf("editor", "server"),
            "macos",
            "arm64",
            "local",
            "unreal-editor",
            "graph-input-6",
            listOf("compile", "package"),
            emptyList(),
            "course-package-6",
        )
    private val nativeReview =
        SdkRunReview("ide-course", "host-6", "sdk-6", "graph-6", "run-plan", "revision-2", "beacon")
    private val receipt =
        ArtefactRef(
            root.resolve("build/Course.app"),
            "sarga.artifact.uri",
            "beacon",
            target,
            "Course",
            null,
            "course-package-6",
        )
    private val editor = RunRef("run-editor", receipt, desktop.id, "editor", "471", sdkReview = nativeReview)
    private val server = editor.copy(id = "run-server", role = "server", processId = "472")
    private val failure =
        Diagnostic("TARGET_TOOLCHAIN_REQUIRED", "error", "Register the closed toolchain profile.", null, null, null)

    @Test
    fun `the context action contributes its exact entry role and reviewed build to the launch`() {
        val candidate = candidate()
        val entry = checkNotNull(IntellijRunEntry.from(candidate, "game.debug", null))
        assertEquals(root, entry.root)
        assertEquals(target.module, entry.module)
        assertEquals("editor", entry.target)
        assertEquals(":course-play", entry.entry)
        assertEquals("editor", entry.role)
        assertEquals(IntellijEntryFamily.GAME, entry.family)
        assertTrue(entry.debugEligible)
        assertEquals(build.id, entry.build?.id)
        assertEquals(build.variant, entry.build?.variant)
        assertEquals(build.toolchain, entry.build?.toolchain)
        assertFalse(checkNotNull(IntellijRunEntry.from(candidate, "game.run", null)).debugEligible)
    }

    @Test
    fun `unavailable ambiguous or non-launch context cannot become a native run entry`() {
        val candidate = candidate()
        assertNull(IntellijRunEntry.from(candidate.copy(target = null), "game.run", null))
        assertNull(IntellijRunEntry.from(candidate.copy(entryId = null), "game.run", null))
        assertNull(IntellijRunEntry.from(candidate.copy(diagnostic = failure), "game.run", null))
        assertNull(IntellijRunEntry.from(candidate, "game.package", null))
        val operation =
            checkNotNull(
                IntellijRunEntry.from(
                    candidate.copy(buildAction = null, role = null),
                    "source.run-declared-operation",
                    null,
                ),
            )
        assertEquals(IntellijEntryFamily.OPERATION, operation.family)
        assertFalse(operation.debugEligible)
        assertNull(operation.build)
    }

    @Test
    fun `changing only the approved destination or build requires its own new review`() {
        val initial =
            IntellijPreparedEntry(target, build, desktop, IntellijRunSelection.LaunchInputs("editor", ":course-play"))
        val before = IntellijEntryRevision.from(initial, null)
        val same = IntellijEntryRevision.from(initial.copy(), null)
        assertTrue(before.changes(same).isEmpty())
        val changedDestination = initial.copy(destination = desktop.copy(version = "15.1"))
        assertEquals(listOf("Destination"), before.changes(IntellijEntryRevision.from(changedDestination, null)))
        val changedInput = initial.copy(action = build.copy(inputRevision = "graph-input-7"))
        assertEquals(listOf("Build"), before.changes(IntellijEntryRevision.from(changedInput, null)))
        val changedSdk = initial.copy(target = target.copy(sdk = "sarga-sdk-7"))
        assertEquals(listOf("Project or SDK"), before.changes(IntellijEntryRevision.from(changedSdk, null)))
    }

    @Test
    fun `the default desktop package respects prerequisites without removing other choices`() {
        val local = destination("local-desktop")
        val tablet = destination("android:sarga-tablet")
        val unavailable = desktop.copy(prerequisites = listOf(failure.copy(severity = "ERROR")))
        val warning = desktop.copy(prerequisites = listOf(failure.copy(severity = "warning")))
        val original = listOf(local, unavailable, tablet)
        assertEquals(original, packagedDesktopFirst(original))
        assertEquals(listOf(warning, local, tablet), packagedDesktopFirst(listOf(local, warning, tablet)))
        assertEquals(listOf(local, tablet), packagedDesktopFirst(listOf(local, tablet)))
        assertFalse(local.usesNativeBuild)
        assertFalse(destination("local").usesNativeBuild)
        assertTrue(desktop.usesNativeBuild)
        assertTrue(tablet.usesNativeBuild)
    }

    @Test
    fun `attach finds only the SDK reviewed role of a running session`() {
        val ready = session(listOf(editor, server))
        assertEquals(editor, ready.debuggerRun("editor"))
        assertEquals(server, ready.debuggerRun("server"))
        assertEquals(editor, ready.copy(readiness = "unavailable").debuggerRun("editor"))
        assertNull(ready.debuggerRun("client"))
        assertNull(ready.copy(readiness = "starting").debuggerRun("editor"))
        assertNull(ready.copy(phase = OperationPhase.COMPLETED).debuggerRun("editor"))
        assertNull(session(listOf(editor.copy(sdkReview = null), server)).debuggerRun("editor"))
        assertNull(session(listOf(editor, editor.copy(id = "another-editor"), server)).debuggerRun("editor"))
    }

    @Test
    fun `reopening named debug settings preserves explicit or interactive startup`() {
        assertEquals(DebugStartup.STOP_BEFORE_START, DebugStartup.forId("debug.launch"))
        assertEquals(DebugStartup.ATTACH_AFTER_START, DebugStartup.forId("debug.attach"))
        assertNull(DebugStartup.forId(null))
        assertNull(DebugStartup.forId("debug.unavailable"))
    }

    private fun session(roles: List<RunRef>): RunSession {
        val grant = ActionGrant(target.workspace, "run.plan", true, target.graphFingerprint, "Review Course")
        val request =
            LaunchRequest(
                target,
                receipt,
                desktop.id,
                build.variant,
                ":course-play",
                null,
                emptyList(),
                listOf("editor", "server"),
                true,
                grant,
            )
        return RunSession(
            "course-session",
            LaunchPlan(request, desktop, receipt, emptyList()),
            roles,
            OperationPhase.RUNNING,
            emptyList(),
            readiness = "ready",
        )
    }

    private fun candidate() =
        IntellijActionCandidate(
            label = "Course editor · :course-play",
            target = target,
            buildAction = build,
            destination = desktop,
            entryId = ":course-play",
            sourceEntry = null,
            role = "editor",
            requiresGradlePreparation = false,
            preparationFingerprint = null,
            diagnostic = null,
            evidence = null,
            workflow = null,
            nativeEntryLocation = null,
        )

    private fun destination(id: String): RunDestination =
        RunDestination(
            id,
            "macos",
            "desktop",
            "15.0",
            "arm64",
            CapabilitySet(emptySet(), emptyMap(), "native-config-6"),
        )
}
