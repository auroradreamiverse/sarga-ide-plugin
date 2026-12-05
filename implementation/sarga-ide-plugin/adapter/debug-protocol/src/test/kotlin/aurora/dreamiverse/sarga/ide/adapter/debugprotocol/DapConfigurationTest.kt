package aurora.dreamiverse.sarga.ide.adapter.debugprotocol

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.google.gson.Gson
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class DapConfigurationTest {
    @TempDir
    lateinit var workspace: Path

    @Test
    fun keepsTheProjectDialectAcrossEditorArgumentsAndTheSelectedRun() {
        for (dialect in SourceDialect.entries) {
            val target = target(dialect)
            val arguments = gson.toJsonTree(target).asJsonObject.apply { addProperty("dialect", dialect.id) }
            val configuration = DapConfiguration.fromArgs(arrayOf("--target", arguments.toString()))
            assertEquals(target, configuration.target)
            val receipt =
                ArtefactRef(
                    workspace.resolve("course.plan").toUri(),
                    "plan-archive",
                    "reviewed-course",
                    target,
                    null,
                    null,
                )
            val run = RunRef("course-serving", receipt, "local-desktop", "server", "1919")
            val reviewed = DebugRequest(run, null, receipt.identity, grant(target, "debug.attach"))
            assertRejected("exact running build") {
                configuration.attach(mapOf("sarga" to reviewed.copy(expectedBuild = "prior-course")))
            }
            val attachment = gson.toJsonTree(reviewed).asJsonObject
            val selected = attachment.getAsJsonObject("run").getAsJsonObject("build").getAsJsonObject("target")
            for (wireDialect in listOf(
                JsonPrimitive(dialect.id),
                JsonPrimitive(dialect.name),
                JsonPrimitive(dialect.ordinal),
            )) {
                selected.add("dialect", wireDialect)
                assertEquals(reviewed, configuration.attach(mapOf("sarga" to attachment)))
            }
            selected.add("dialect", JsonPrimitive(dialect.ordinal + 0.5))
            val invalid =
                assertThrows(IllegalArgumentException::class.java) {
                    configuration.attach(mapOf("sarga" to attachment))
                }
            assertTrue(invalid.message.orEmpty().contains("Unknown Sarga project dialect"))
        }
    }

    @Test
    fun requiresAnImportedTargetAndAnExactBuildBeforeLaunching() {
        val target = target(SourceDialect.KOTLIN)
        val configuration = DapConfiguration(target)
        val current = selection(target)
        assertEquals(current, configuration.launch(mapOf("sarga" to current)))
        assertRejected("requires a Sarga selection") { configuration.launch(emptyMap()) }
        assertRejected("requires a Sarga selection") { configuration.launch(mapOf("sarga" to JsonNull.INSTANCE)) }
        assertRejected("runtime role") { configuration.launch(mapOf("sarga" to current.copy(role = " "))) }
        val prior = current.request.launch.copy(target = target.copy(graphFingerprint = "previous-graph"))
        assertRejected("selected project target and revision") {
            configuration.launch(mapOf("sarga" to current.copy(request = current.request.copy(launch = prior))))
        }
        assertRejected("selected project target and revision") {
            configuration.launch(mapOf("sarga" to selection(target.copy(target = "preview"))))
        }
        assertRejected("Use --target") { DapConfiguration.fromArgs(emptyArray()) }
        assertRejected("Use --target") { DapConfiguration.fromArgs(arrayOf("--args", gson.toJson(target))) }
    }

    @Test
    fun rejectsMissingWorkspaceAndMalformedProjectDialectAtProcessStartup() {
        val target = target(SourceDialect.JAVA)
        val missing = target.copy(workspace = target.workspace.copy(root = workspace.resolve("deleted-course").toUri()))
        val invalidTargets =
            listOf(
                missing,
                target.copy(graphFingerprint = " "),
                target.copy(sdk = ""),
                target.copy(target = ""),
                target.copy(module = "course"),
                target.copy(workspace = target.workspace.copy(revision = -1)),
                target.copy(workspace = target.workspace.copy(id = " ")),
            )
        for (invalid in invalidTargets) {
            assertRejected("imported Sarga project, target and SDK revision") {
                DapConfiguration.fromArgs(arrayOf("--target", gson.toJson(invalid)))
            }
        }
        val json = gson.toJsonTree(target).asJsonObject
        json.remove("dialect")
        assertRejected("authoring dialect") { DapConfiguration.fromArgs(arrayOf("--target", json.toString())) }
        json.add("dialect", JsonObject())
        val invalid =
            assertThrows(RuntimeException::class.java) {
                DapConfiguration.fromArgs(arrayOf("--target", json.toString()))
            }
        assertTrue(invalid.message.orEmpty().contains("Unknown Sarga project dialect"))
    }

    private fun target(dialect: SourceDialect): TargetRef {
        val uri = workspace.toRealPath().toUri()
        Files.writeString(workspace.resolve("gradle.properties"), "sarga.dialect=${dialect.id}\n")
        return TargetRef(
            WorkspaceRef("reviewed-course", uri, 3),
            ":",
            "course",
            "reviewed-sdk",
            "course-graph",
            dialect,
        )
    }

    private fun selection(target: TargetRef): DapLaunchSelection {
        val build =
            BuildRequest(
                target,
                "dev",
                "server",
                "macos",
                "aarch64",
                null,
                "plan-archive",
                grant(target, "plan-archive"),
            )
        val launch =
            LaunchRequest(
                target,
                null,
                "local-desktop",
                "dev",
                null,
                "PracticeCourse",
                emptyList(),
                listOf("server"),
                true,
                grant(target, "run"),
            )
        return DapLaunchSelection(BuildRunRequest(build, launch, grant(target, "debug.attach")), "server")
    }

    private fun assertRejected(
        message: String,
        operation: () -> Any,
    ) {
        val failure = assertThrows(IllegalArgumentException::class.java) { operation() }
        assertTrue(failure.message.orEmpty().contains(message), failure.message)
    }

    private fun grant(
        target: TargetRef,
        action: String,
    ): ActionGrant =
        ActionGrant(target.workspace, action, true, target.graphFingerprint, "Review Practice Course server")

    private val gson = Gson()
}
