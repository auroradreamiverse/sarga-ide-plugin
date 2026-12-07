package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
class SdkConnectionTest {
    @TempDir
    lateinit var root: Path

    @Test
    @Timeout(SDK_TIMEOUT_SECONDS)
    fun refusesNewCommandsAfterTheBoundSdkConnectionCloses() {
        SdkBindings().use { bindings ->
            val channel = open(bindings)
            val selected = Path.of(checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE"))).toRealPath()
            assertEquals(selected.toString(), channel.handle)
            val version = channel.execute(listOf("--version"))
            assertEquals(0, version.exitCode)
            assertTrue(version.output.startsWith("Sarga "), version.errors)
            channel.close()
            channel.close()

            val failure =
                assertThrows(IllegalStateException::class.java) {
                    channel.execute(listOf("--version"))
                }
            assertEquals("The Sarga SDK workspace connection is closed.", failure.message)
        }
    }

    @Test
    @Timeout(SDK_TIMEOUT_SECONDS)
    fun cancelsBeforeProcessAdmissionAndReplaysTheExactTerminalHistory() {
        SdkBindings().use { bindings ->
            val channel = open(bindings)
            val permission = CountDownLatch(1)
            val startedProcess = AtomicBoolean()
            val operation =
                SdkOperation("sdk.version") {
                    permission.await()
                    val reply = execute(channel, listOf("--version")) { startedProcess.set(true) }
                    Result.success(reply.output)
                }
            val prefix =
                try {
                    val events = operation.events().use { it.limit(2).toList() }
                    assertEquals(Result.Success(Unit), operation.cancel())
                    events
                } finally {
                    permission.countDown()
                }
            val history = operation.events().use { it.toList() }
            assertFalse(startedProcess.get())
            assertEquals(prefix, history.take(prefix.size))
            assertEquals(
                listOf(OperationPhase.QUEUED, OperationPhase.RUNNING, OperationPhase.CANCELLED),
                history.map { it.phase },
            )
            assertEquals(history.indices.map(Int::toLong), history.map { it.sequence })
            assertEquals("sdk.cancelled", (history.last().terminal as Result.Failure).diagnostics.single().code)
            operation.publish("late", OperationPhase.RUNNING)
            assertEquals(history, operation.events().use { it.toList() })
        }
    }

    @Test
    @Timeout(SDK_TIMEOUT_SECONDS)
    fun keepsDiscoveryWorkspaceScopedUntilCurrentProjectDeclarationsArePublished() {
        SdkBindings().use { bindings ->
            val channel = open(bindings)
            val session = channel.ide
            val target = target()
            val graph = root.resolve("sarga.project.json")
            val unscoped = session.discoveryRequests(target, includeTarget = false).exportScope.second
            assertEquals(channel.workspace.root.toASCIIString(), unscoped["workspaceUri"])
            assertFalse(unscoped.containsKey("targetId"))
            assertFalse(unscoped.containsKey("graphRevision"))
            val missing = assertThrows(IllegalArgumentException::class.java) { session.projectRequests(target) }
            assertEquals("Native operations require sarga.project.json.", missing.message)
            val unregistered = session.capabilities(target, setOf("editor.analyze"), requireTarget = true) as Result.Failure
            assertEquals("sdk.capability-target", unregistered.diagnostics.single().code)

            Files.writeString(graph, DECLARED_MAIN)
            val declared = session.projectRequests(target).exportScope.second
            assertEquals(":main", declared["targetId"])
            assertEquals(artefactDigest(graph), declared["graphRevision"])
            val module = session.projectRequests(target, includeTarget = false).exportScope.second
            assertEquals(":", module["moduleId"])
            assertFalse(module.containsKey("targetId"))
            assertEquals(declared["graphRevision"], module["graphRevision"])

            val newer = target.copy(workspace = target.workspace.copy(revision = target.workspace.revision + 1))
            val rejected =
                session.editor<Unit>(newer, "editor.analyze") { error("The stale workspace must never be queried.") }
            assertEquals("sdk.workspace", (rejected as Result.Failure).diagnostics.single().code)
            assertThrows(IllegalArgumentException::class.java) { session.projectRequests(newer) }
            assertThrows(IllegalArgumentException::class.java) { session.discoveryRequests(newer) }
        }
    }

    @Test
    @Timeout(SDK_TIMEOUT_SECONDS)
    fun discardsTheSdkReplyWhenTheEditorReplacesItsDeclaredProject() {
        val graph = Files.writeString(root.resolve("sarga.project.json"), DECLARED_MAIN)
        val reviewed = artefactDigest(graph)
        SdkBindings().use { bindings ->
            val channel = open(bindings)
            val reply = channel.ide.editor(target(), "capabilities.list") { host ->
                assertEquals(reviewed, host.exportScope.second["graphRevision"])
                val old = host.query("capabilities.list", mapOf("operationIds" to listOf("editor.analyze")))
                assertTrue(old is Result.Success, old.toString())
                Files.move(graph, root.resolve("previous-project.json"))
                old
            }
            assertEquals("sdk.ide-stale", (reply as Result.Failure).diagnostics.single().code)
            assertFalse(channel.ide.workspaceRequests(SourceDialect.KOTLIN).exportScope.second.containsKey("graphRevision"))
        }
    }

    @Test
    @Timeout(SDK_TIMEOUT_SECONDS)
    @EnabledOnOs(OS.LINUX, OS.MAC)
    fun refusesToResolveEditorRequestsThroughAnAliasedProjectDeclaration() {
        val real = Files.writeString(root.resolve("previous-project.json"), DECLARED_MAIN)
        val declaration = root.resolve("sarga.project.json")
        Files.createSymbolicLink(declaration, real.fileName)
        SdkBindings().use { bindings ->
            val channel = open(bindings)
            val session = channel.ide
            val selected = target()
            val rejected =
                session.editor<Unit>(selected, "editor.analyze") {
                    error("The aliased declaration must never be queried.")
                }
            val diagnostic = (rejected as Result.Failure).diagnostics.single()
            assertEquals("sdk.ide-request", diagnostic.code)
            assertEquals(
                "The active Sarga project declarations must be a regular file in the workspace.",
                diagnostic.message,
            )
            assertThrows(IllegalArgumentException::class.java) { session.projectRequests(selected) }

            Files.delete(declaration)
            Files.move(real, declaration)
            val recovered = session.projectRequests(selected).exportScope.second
            assertEquals(artefactDigest(declaration), recovered["graphRevision"])
        }
    }

    private fun open(bindings: SdkBindings): SdkConnection =
        when (val result = bindings.open(target())) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }

    private fun target(): TargetRef {
        val workspace = WorkspaceRef("review", root.toRealPath().toUri(), 1L)
        val sdk = checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE"))
        return TargetRef(workspace, ":", "main", sdk, "review-graph", SourceDialect.KOTLIN)
    }

    private companion object {
        const val SDK_TIMEOUT_SECONDS = 30L
        const val DECLARED_MAIN = """
            {"schemaVersion":1,"projects":[{"projectPath":":","directory":""}],
             "targets":[{"id":":main","kind":"MODEL","providerClass":"example.MainModel"}]}
        """
    }
}
