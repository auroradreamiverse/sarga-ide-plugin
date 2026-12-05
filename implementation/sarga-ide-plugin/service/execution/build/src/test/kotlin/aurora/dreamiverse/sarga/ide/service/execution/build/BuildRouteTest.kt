package aurora.dreamiverse.sarga.ide.service.execution.build

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildOutput
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Path

class BuildRouteTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `routes only the selected module task with the original build metadata`() {
        val route = BuildRoute()
        val build = request(":art:sargaPackage__main")
        val task = (route.gradleRequest(build) as Result.Success).value
        assertEquals(build, task?.build)
        assertEquals(build.action, task?.taskPath)
        assertEquals("build.unapproved", failure(route.gradleRequest(build.copy(grant = build.grant.copy(action = "compile")))))
        assertEquals("build.action", failure(route.gradleRequest(request(":game:sargaPackage__main"))))
        assertEquals(Result.Success(null), route.gradleRequest(request("compile")))
    }

    @Test
    fun `rejects an artefact from another operation or a different selection`() {
        val route = BuildRoute()
        val request = request(":art:sargaCompile__main")
        val file = ArtefactRef(root.resolve("main.jar").toUri(), "jar", "sha256", request.target, "review", null)
        val output = BuildOutput(request, file, listOf(file), false, emptyList())
        assertEquals(Result.Success(output), route.validateOutput(request, "review", output))
        assertEquals("build.output-mismatch", failure(route.validateOutput(request, "different", output)))
        assertEquals("build.output-mismatch", failure(route.validateOutput(request, "review", output.copy(produced = emptyList()))))
        assertEquals("build.output-mismatch", failure(route.validateOutput(request, "review", output.copy(request = request.copy(variant = "preview")))))
    }

    @Test
    fun requiresEveryApprovalFieldAndRejectsAnIncompleteOrForeignBuildSelection() {
        val route = BuildRoute()
        val build = request(":art:sargaPackage__main")
        val grant = build.grant
        val declined =
            listOf(
                grant.copy(trusted = false),
                grant.copy(workspace = grant.workspace.copy(revision = grant.workspace.revision + 1)),
                grant.copy(confirmation = ""),
                grant.copy(selectionFingerprint = ""),
                grant.copy(selectionFingerprint = "old-graph"),
            )
        for (invalid in declined) {
            assertEquals("build.unapproved", failure(route.gradleRequest(build.copy(grant = invalid))))
        }
        val incomplete =
            listOf(
                build.copy(target = build.target.copy(target = "")),
                build.copy(variant = ""),
                build.copy(role = ""),
                build.copy(platform = ""),
                build.copy(architecture = ""),
                build.copy(profile = ""),
            )
        for (invalid in incomplete) {
            assertEquals("build.selection", failure(route.gradleRequest(invalid)))
        }
        for (action in listOf("sargaPackage__main", ":art::sargaPackage__main", ":art:")) {
            assertEquals("build.action", failure(route.gradleRequest(request(action))))
        }
    }

    @Test
    fun retainsCheckDiagnosticsAndDeclinesNonOwnedArtefactsWithoutAPrimaryOutput() {
        val route = BuildRoute()
        val request = request(":art:sargaCompile__main")
        val artifact = ArtefactRef(root.resolve("main.jar").toUri(), "jar", "sha256", request.target, "review", null)
        val diagnostic = Diagnostic("STALE_INPUT", "warning", "Recovered a saved plan.", null, null, null)
        val output = BuildOutput(request, null, listOf(artifact), false, listOf(diagnostic))
        assertEquals(Result.Success(output), route.validateOutput(request, "review", output))

        val rejected =
            listOf(
                artifact.copy(target = request.target.copy(target = "preview")),
                artifact.copy(uri = URI.create("build/main.jar")),
                artifact.copy(identity = ""),
                artifact.copy(format = ""),
            )
        for (invalid in rejected) {
            val result = route.validateOutput(request, "review", output.copy(produced = listOf(invalid)))
            val failure = assertInstanceOf(Result.Failure::class.java, result)
            assertEquals(diagnostic, failure.diagnostics.first())
            assertEquals("build.output-mismatch", failure.diagnostics.last().code)
        }
    }

    private fun request(action: String): BuildRequest {
        val workspace = WorkspaceRef("review", root.toUri(), 1)
        val target = TargetRef(workspace, ":art", "main", "sarga", "graph", SourceDialect.KOTLIN)
        return BuildRequest(target, "main", "asset", "jvm", "any", null, action,
            ActionGrant(workspace, action, true, "graph", "approved"))
    }

    private fun failure(result: Result<*>): String =
        assertInstanceOf(Result.Failure::class.java, result).diagnostics.single().code
}
