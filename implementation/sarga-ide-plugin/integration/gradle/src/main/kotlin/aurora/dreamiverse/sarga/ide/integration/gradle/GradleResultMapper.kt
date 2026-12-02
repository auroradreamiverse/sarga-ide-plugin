package aurora.dreamiverse.sarga.ide.integration.gradle

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildOutput
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.GradleBuildModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.GradleTaskRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.gradle.tooling.model.GradleProject
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.HexFormat
import java.util.Properties

class GradleResultMapper {
    internal fun model(workspace: WorkspaceRef, root: Path, build: GradleProject): GradleBuildModel {
        val dialect = dialect(root)
        val projects = flatten(build).sortedBy(GradleProject::getPath)
        val tasks = projects.flatMap { it.tasks.map { task -> task.path } }.distinct().sorted()
        val fingerprint = sha256(
            (listOf(workspace.root.toString(), workspace.revision.toString(), dialect.id) + tasks)
                .joinToString("\u0000").toByteArray(),
        )
        val targets = projects.flatMap { project ->
            project.tasks.mapNotNull { task ->
                val target = task.name.takeIf { it.startsWith("sargaCompile__") }?.removePrefix("sargaCompile__")
                target?.takeIf(String::isNotBlank)?.let {
                    target(workspace, project, it, dialect, fingerprint)
                }
            }
        }.sortedWith(compareBy({ it.ref.module }, { it.ref.target }))
        val snapshot = ProjectSnapshot(workspace, dialect, targets, targets.singleOrNull()?.ref, emptyList())
        return GradleBuildModel(snapshot, tasks, projects.map { it.buildDirectory.toURI() }.distinct())
    }

    internal fun build(request: GradleTaskRequest, target: TargetModel, operationId: String, reused: Boolean): BuildOutput {
        val build = BuildRequest(
            request.target,
            request.target.target,
            "build",
            System.getProperty("os.name"),
            System.getProperty("os.arch"),
            null,
            request.taskPath,
            request.grant,
        )
        val compiled = if (request.taskPath.endsWith(":sargaCompile__${target.ref.target}")) {
            target.outputs.asSequence().map(Path::of).firstOrNull(Files::isRegularFile)
        } else {
            null
        }
        val artefact = compiled?.let {
            ArtefactRef(it.toUri(), "jar", fileDigest(it), request.target, operationId, null)
        }
        return BuildOutput(build, artefact, listOfNotNull(artefact), reused, emptyList())
    }

    private fun dialect(root: Path): SourceDialect {
        val properties = Properties()
        val settings = root.resolve("gradle.properties")
        if (Files.isRegularFile(settings)) Files.newBufferedReader(settings).use(properties::load)
        val configured = properties.getProperty("sarga.dialect")?.trim() ?: SourceDialect.KOTLIN.id
        return requireNotNull(SourceDialect.entries.firstOrNull { it.id == configured }) {
            "Sarga project setting sarga.dialect must be kotlin or java."
        }
    }

    private fun target(
        workspace: WorkspaceRef,
        project: GradleProject,
        name: String,
        dialect: SourceDialect,
        fingerprint: String,
    ): TargetModel {
        val sourceSet = if (project.tasks.any { it.name == "sargaTest__$name" }) "test" else "main"
        val source = project.projectDirectory.toPath().resolve("src/$sourceSet/sarga")
        val output = project.projectDirectory.toPath().resolve("build/sarga/targets/$name/compiled/code.jar")
        val ref = TargetRef(workspace, project.path, name, System.getenv("SARGA_HOME") ?: "sarga", fingerprint, dialect)
        return TargetModel(
            ref,
            listOf(source.toUri()),
            listOf(output.toUri()),
            emptyList(),
            emptyList(),
            CapabilitySet(setOf("gradle"), emptyMap(), fingerprint),
        )
    }

    private fun flatten(project: GradleProject): List<GradleProject> = listOf(project) + project.children.flatMap(::flatten)

    private fun sha256(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private fun fileDigest(file: Path): String {
        val digest = MessageDigest.getInstance("SHA-256")
        DigestInputStream(Files.newInputStream(file), digest).use { it.transferTo(OutputStream.nullOutputStream()) }
        return HexFormat.of().formatHex(digest.digest())
    }
}
