package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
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
import java.time.Duration

@EnabledOnOs(OS.LINUX, OS.MAC)
class SdkIdeSessionLifecycleTest {
    @TempDir
    lateinit var root: Path

    private lateinit var replay: SdkRequestReplay
    private lateinit var project: Path

    @BeforeEach
    fun useAnIsolatedSdkWorkspace() {
        replay = SdkRequestReplay(root, "course")
        project = replay.scope.root
    }

    @AfterEach
    fun closeWorkspaceBinding() = replay.close()

    @Test
    fun refusesAnOldWorkspaceRevisionBeforeRequestingCapabilities() {
        val newer = replay.target.workspace.copy(revision = replay.target.workspace.revision + 1)
        val stale = replay.target.copy(workspace = newer)
        val set = replay.channel.ide.capabilities(stale, setOf("editor.edits.preview"), true) as Result.Failure
        val editor = replay.channel.editorRequest(stale, "editor.edits.preview", emptyMap()) as Result.Failure
        assertEquals("sdk.workspace", set.diagnostics.single().code)
        assertEquals(set.diagnostics, editor.diagnostics)
        assertEquals(0L, replay.requestCount())
    }

    @Test
    fun resolvesProjectWideDiscoveryWithoutLeakingAnUnreviewedTarget() {
        val declarations = writeDeclarations()
        replay.announceSession("recorded-sdk-host")
        val session = replay.channel.ide
        val target = session.projectRequests(replay.target).exportScope.second
        val module = session.projectRequests(replay.target, includeTarget = false).exportScope.second
        val discovery = session.discoveryRequests(replay.target, includeTarget = false).exportScope.second
        val workspace = session.workspaceRequests(replay.target.dialect).exportScope.second
        assertEquals(":course", target["targetId"])
        assertEquals(target - "targetId", module)
        assertEquals(module, discovery)
        assertEquals(module - "moduleId", workspace)
        assertEquals(artefactDigest(declarations), workspace["graphRevision"])
    }

    @Test
    fun doesNotPublishAReplyAfterTheProjectDeclarationsChange() {
        val declarations = writeDeclarations()
        replay.announceSession("recorded-sdk-host")
        val first =
            replay.channel.ide
                .projectRequests(replay.target)
                .exportScope.second
                .getValue("graphRevision")
        replay.respond("editor.edits.preview", sdkIdeJson.createObjectNode().put("revision", first))
        val answer =
            replay.channel.ide.editor(replay.target, "editor.edits.preview") { requests ->
                val accepted = requests.query("editor.edits.preview", emptyMap())
                assertEquals(first, requests.exportScope.second["graphRevision"])
                Files.writeString(declarations, """{"targets":[{"id":":course"},{"id":":review"}]}""")
                accepted
            } as Result.Failure
        assertEquals("sdk.ide-stale", answer.diagnostics.single().code)
        val fresh = replay.channel.ide.projectRequests(replay.target)
        assertEquals(artefactDigest(declarations), fresh.exportScope.second["graphRevision"])
        assertNotEquals(first, fresh.exportScope.second["graphRevision"])
    }

    @ParameterizedTest
    @ValueSource(strings = ["linked", "dangling"])
    fun refusesDeclarationAliasesIncludingBrokenLinks(kind: String) {
        val link = project.resolve("sarga.project.json")
        val input = project.resolve("alternate-declarations.json")
        if (kind == "linked") Files.writeString(input, """{"targets":[{"id":":other"}]}""")
        Files.createSymbolicLink(link, input)
        val answer = replay.channel.editorRequest(replay.target, "editor.edits.preview", emptyMap()) as Result.Failure
        assertEquals("sdk.ide-request", answer.diagnostics.single().code)
        assertEquals(
            "The active Sarga project declarations must be a regular file in the workspace.",
            answer.diagnostics.single().message,
        )
        assertEquals(0L, replay.requestCount())
    }

    @ParameterizedTest
    @ValueSource(strings = ["schema", "session", "directory", "missing readiness"])
    fun rejectsAnUnrelatedHostAndStartsAFreshOneOnTheNextRequest(scenario: String) {
        writeDeclarations()
        val readiness = project.resolve("sdk-replay/ready.json")
        if (scenario != "missing readiness") {
            replay.announceSession("wrong-host")
            val announcement = sdkIdeJson.readTree(readiness.toFile()) as ObjectNode
            when (scenario) {
                "schema" -> announcement.put("schemaVersion", 2)
                "session" -> announcement.put("session", "another-workspace")
                else -> announcement.put("workspaceUri", project.parent.toUri().toASCIIString())
            }
            Files.writeString(readiness, sdkIdeJson.writeValueAsString(announcement) + "\n")
        }
        val invalid = replay.channel.editorRequest(replay.target, "editor.edits.preview", emptyMap()) as Result.Failure
        assertEquals("sdk.ide-request", invalid.diagnostics.single().code)
        assertTrue(
            invalid.diagnostics
                .single()
                .message
                .contains("session"),
        )
        assertEquals(0L, replay.requestCount())
        replay.announceSession("fresh-correct-host")
        val fresh = replay.channel.ide.projectRequests(replay.target)
        assertEquals("fresh-correct-host", fresh.exportScope.first)
    }

    @Test
    fun closesARegisteredSdkChildAndItsOwnedSubprocessEvenIfTheyIgnoreTerminate() {
        val ready = project.resolve("owned-child.pid")
        val starter = project.resolve("sdk-child.sh")
        Files.writeString(
            starter,
            """
            #!/bin/sh
            trap '' TERM
            sleep 60 &
            printf '%s\n' "$!" > "$1"
            wait
            """.trimIndent(),
        )
        val connection =
            SdkConnection(Path.of("/bin/sh"), replay.target.workspace, "cleanup-fixture", emptySet(), emptySet())
        val process = connection.start(listOf(starter.toString(), ready.toString()))
        var child: ProcessHandle? = null
        try {
            val expires = System.nanoTime() + Duration.ofSeconds(5).toNanos()
            while (System.nanoTime() < expires && (!Files.isRegularFile(ready) || Files.size(ready) == 0L)) {
                Thread.sleep(10)
            }
            child = ProcessHandle.of(Files.readString(ready).trim().toLong()).orElseThrow()
            assertTrue(process.isAlive && child.isAlive)
            connection.close()
            assertFalse(process.isAlive)
            assertFalse(child.isAlive)
        } finally {
            child?.takeIf(ProcessHandle::isAlive)?.destroyForcibly()
            process.destroyForcibly()
            connection.close()
        }
    }

    private fun writeDeclarations(): Path =
        Files.writeString(project.resolve("sarga.project.json"), """{"targets":[{"id":":course"}]}""")
}
