package aurora.dreamiverse.sarga.ide.integration.gradle

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

class GradleAdapterTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun readsTheProjectDialectAndReportsInvalidSettings() {
        GradleAdapter().use { adapter ->
            assertEquals(Result.Success(SourceDialect.KOTLIN), adapter.dialect(directory.toUri()))
            val properties = Files.writeString(directory.resolve("gradle.properties"), "sarga.dialect= java \n")
            assertEquals(Result.Success(SourceDialect.JAVA), adapter.dialect(directory.toUri()))

            Files.writeString(properties, "sarga.dialect=mixed\n")
            val failure = assertInstanceOf(Result.Failure::class.java, adapter.dialect(directory.toUri()))
            assertEquals("gradle.dialect", failure.diagnostics.single().code)
        }
    }

    @Test
    fun readsThePublishedDialectForAReviewedEmptyProject() {
        val manifest = directory.resolve("sarga.project.json")
        val project = """{"schemaVersion":1,"projects":[{"projectPath":":","directory":""}],"targets":[]}"""
        Files.writeString(manifest, project.replaceFirst("{", """{"dialect":"java","""))
        GradleAdapter().use { adapter ->
            assertEquals(Result.Success(SourceDialect.JAVA), adapter.dialect(directory.toUri()))

            Files.writeString(directory.resolve("gradle.properties"), "sarga.dialect=kotlin\n")
            assertEquals(Result.Success(SourceDialect.JAVA), adapter.dialect(directory.toUri()))

            Files.writeString(manifest, project)
            assertEquals(Result.Success(SourceDialect.KOTLIN), adapter.dialect(directory.toUri()))

            Files.writeString(manifest, """{"dialect":false}""")
            val failure = assertInstanceOf(Result.Failure::class.java, adapter.dialect(directory.toUri()))
            assertEquals("gradle.dialect", failure.diagnostics.single().code)

            Files.writeString(manifest, "{")
            assertEquals(Result.Success(SourceDialect.KOTLIN), adapter.dialect(directory.toUri()))
        }
    }

    @Test
    fun derivesTheDialectFromLegacyPublishedSourceRoots() {
        val manifest = directory.resolve("sarga.project.json")
        val project =
            """
            {
              "schemaVersion": 1,
              "projects": [{"projectPath": ":", "directory": ""}],
              "targets": [
                {"id": ":components:prop:main",
                 "sourceRoots": [{"id": "main", "sargaRoot": "src/main/sarga", "dialect": "java"}]},
                {"id": ":assemblies:course:main",
                 "sourceRoots": [{"id": "main", "sargaRoot": "src/main/sarga", "dialect": "java"}]}
              ]
            }
            """.trimIndent()
        Files.writeString(manifest, project)
        GradleAdapter().use { adapter ->
            assertEquals(Result.Success(SourceDialect.JAVA), adapter.dialect(directory.toUri()))

            Files.writeString(manifest, project.replaceFirst("java", "kotlin"))
            val failure = assertInstanceOf(Result.Failure::class.java, adapter.dialect(directory.toUri()))
            assertEquals(
                "Sarga project source roots must declare a single dialect.",
                failure.diagnostics.single().message,
            )

            Files.writeString(manifest, project.replaceFirst("\"java\"", "false"))
            val invalid = assertInstanceOf(Result.Failure::class.java, adapter.dialect(directory.toUri()))
            assertEquals(
                "Sarga project declaration dialect must be kotlin or java.",
                invalid.diagnostics.single().message,
            )
        }
    }

    @Test
    fun rejectsAnArchiveUriAsAWorkspace() {
        val archive = URI.create("jar:" + directory.resolve("gallery.jar").toUri() + "!/")
        val workspace = WorkspaceRef("review", archive, 1L)
        val grant = ActionGrant(workspace, "gradle.import", true, "", "approved")
        GradleAdapter().use { adapter ->
            val dialect = assertInstanceOf(Result.Failure::class.java, adapter.dialect(archive))
            assertEquals("gradle.dialect", dialect.diagnostics.single().code)
            assertEquals("FileSystemNotFoundException", dialect.diagnostics.single().message)

            val operation = adapter.readModel(workspace, grant)
            val terminal = operation.events().use { it.toList().last().terminal }
            val failure = assertInstanceOf(Result.Failure::class.java, terminal)
            assertEquals("gradle.connection", failure.diagnostics.single().code)
            assertEquals("FileSystemNotFoundException", failure.diagnostics.single().message)
        }
    }

    @Test
    fun `rejects an untrusted import without acquiring a connection`() {
        val workspace = WorkspaceRef("review", directory.toUri(), 1L)
        GradleAdapter().use { adapter ->
            val operation = adapter.readModel(workspace, ActionGrant(workspace, "gradle.import", false, "", ""))
            val events = operation.events().use { it.toList() }
            val failure = assertInstanceOf(Result.Failure::class.java, events.last().terminal)

            assertEquals(listOf(OperationPhase.QUEUED, OperationPhase.RUNNING, OperationPhase.FAILED), events.map { it.phase })
            assertEquals("gradle.unapproved", failure.diagnostics.single().code)
        }
    }

    @Test
    fun `reports an unavailable project directory for an approved import`() {
        val workspace = WorkspaceRef("review", directory.resolve("removed").toUri(), 1L)
        GradleAdapter().use { adapter ->
            val operation = adapter.readModel(workspace, ActionGrant(workspace, "gradle.import", true, "", "approved"))
            val terminal = operation.events().use { it.toList().last() }.terminal
            val failure = assertInstanceOf(Result.Failure::class.java, terminal)

            assertEquals("gradle.connection", failure.diagnostics.single().code)
        }
    }
}
