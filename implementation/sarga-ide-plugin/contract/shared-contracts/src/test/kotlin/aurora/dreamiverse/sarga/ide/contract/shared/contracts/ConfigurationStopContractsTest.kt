package aurora.dreamiverse.sarga.ide.contract.shared.contracts

import com.google.gson.Gson
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

class ConfigurationStopContractsTest {
    @TempDir
    lateinit var root: Path
    private val wire = Gson()

    @Test
    fun keepsTheCourseLaunchAndConfigurationStopOnTheSameSdkOwner() {
        val sdk = "ba5f5f0c42f3452d9308bd058ae98b9fccb4d0bb"
        val declarations = Files.writeString(root.resolve("sarga.project.json"), """{"targets":[{"id":":course"}]}""")
        val graph =
            HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(declarations)),
            )
        val workspace = WorkspaceRef("Course", root.toUri(), 1)
        val target = TargetRef(workspace, ":", "course", sdk, graph, SourceDialect.KOTLIN)
        val build =
            ArtefactRef(
                root.resolve("plan.jar").toUri(),
                "sarga-plan-archive",
                "de04dff9bd0c62ac23014be06b16cf312f266fba446e7645c0dd917c7382eb05",
                target,
                "sarga.compilation.installed",
                null,
                receiptId = "0509ad4d-aa1e-403b-aa0e-b323f6edfd40.package",
            )
        val query = DestinationBuildQuery(target, "desktop-standalone")
        val launch =
            LaunchRequest(
                query.target,
                build,
                query.destinationId,
                "jvm",
                ":course-play",
                null,
                emptyList(),
                listOf("main"),
                true,
                ActionGrant(workspace, "run", true, graph, "Review Course launch"),
            )
        val request =
            DebugLaunchRequest(launch, ActionGrant(workspace, "debug.launch", true, graph, "Stop before Course starts"))
        val restored = wire.fromJson(wire.toJson(request), DebugLaunchRequest::class.java)
        val reviewed = restored.launch
        assertEquals("debug.launch", restored.grant.action)
        assertEquals("run", reviewed.grant.action)
        assertEquals(graph, reviewed.grant.selectionFingerprint)
        assertEquals(query.destinationId, reviewed.destinationId)
        assertEquals(build, reviewed.build)
        assertEquals(":course-play", reviewed.entry)
        assertEquals("jvm", reviewed.variant)
        assertEquals(listOf("main"), reviewed.roles)
        assertTrue(reviewed.debug)
        assertTrue(reviewed.arguments.isEmpty())
        assertNull(reviewed.map)
        assertNull(reviewed.restartOf)

        val adoption = wire.fromJson(wire.toJson(adoption(reviewed, restored.grant)), DebugSessionAdoption::class.java)
        val snapshot = adoption.snapshot
        val launchOwner = checkNotNull(snapshot.run.sdkReview)
        val native = checkNotNull(snapshot.run.nativeBinding)
        assertEquals("course-debug", launchOwner.hostSession)
        assertEquals("f487b70c-fd77-4ceb-ace7-8f95f7a641f6", launchOwner.hostGeneration)
        assertEquals(sdk, launchOwner.sdkRevision)
        assertEquals(adoption.grant.selectionFingerprint, launchOwner.graphRevision)
        assertEquals("3897543a-7e9b-42ba-9a6f-2adb8c02c5ff", launchOwner.planId)
        assertEquals("226de61a2173882e083c4af2f760abd17342ff78acbb79b4ab29795c90ded151", launchOwner.planRevision)
        assertNotEquals(launchOwner.buildFingerprint, native.buildFingerprint)
        assertEquals(reviewed.destinationId, native.destinationId)
        assertEquals("game", native.roleId)
        assertEquals("141", snapshot.run.processId)
        assertEquals("interactive", snapshot.mode)
        assertEquals(1L, snapshot.revision)
        assertEquals("6024652", snapshot.stoppedThreadId)
        assertEquals("exception", snapshot.stopReason)
        val continuation =
            DebugCommand(
                snapshot.run,
                "continue",
                null,
                null,
                null,
                snapshot.revision,
                snapshot.sessionId,
                threadId = snapshot.stoppedThreadId,
                singleThread = false,
            )
        val resumed = wire.fromJson(wire.toJson(continuation), DebugCommand::class.java)
        assertEquals("continue", resumed.action)
        assertEquals(snapshot.sessionId, resumed.sessionId)
        assertEquals(snapshot.revision, resumed.scopeRevision)
        assertEquals(snapshot.stoppedThreadId, resumed.threadId)
        assertEquals(snapshot.run.nativeRunId, resumed.run.nativeRunId)
        assertEquals(false, resumed.singleThread)
        assertNull(resumed.frameId)
        assertNull(resumed.breakpoint)
        assertNull(resumed.breakpointUpdate)
        assertNull(resumed.steppingGranularity)
        assertNull(resumed.variablesReference)
        assertNull(resumed.expression)
        assertTrue("configurationStop" in snapshot.capabilities.available)
    }

    private fun adoption(
        request: LaunchRequest,
        grant: ActionGrant,
    ): DebugSessionAdoption {
        val owner =
            SdkRunReview(
                "course-debug",
                "f487b70c-fd77-4ceb-ace7-8f95f7a641f6",
                request.target.sdk,
                request.target.graphFingerprint,
                "3897543a-7e9b-42ba-9a6f-2adb8c02c5ff",
                "226de61a2173882e083c4af2f760abd17342ff78acbb79b4ab29795c90ded151",
                "5646f6936e48fa38f03b7cd6329c65dbb8f158c14ff18a951d8ef2de05055ab4",
            )
        val binding =
            SdkRuntimeBinding(
                "60af02a983e632d7bc1519dba25b5e153bfbf12701225e6ea70934dd01fdac31",
                request.destinationId,
                "game",
            )
        val nativeRunId = "f3e4e773-c8cc-4489-ae4f-6e02e9453867"
        val run =
            RunRef(
                nativeRunId,
                checkNotNull(request.build),
                request.destinationId,
                request.roles.single(),
                "141",
                nativeRunId,
                "1ff7e949-0f8b-4b11-8d83-2897d8935d04",
                request.entry,
                owner,
                binding,
            )
        val snapshot =
            DebugSnapshot(
                run,
                "interactive",
                1,
                CapabilitySet(setOf("configurationStop", "resume"), emptyMap(), owner.planRevision),
                emptyList(),
                emptyList(),
                emptyList(),
                emptyList(),
                "0a812d91-0cac-47fb-9518-c6c448256ebd",
                stoppedThreadId = "6024652",
                stopReason = "exception",
            )
        return DebugSessionAdoption(snapshot, grant)
    }
}
