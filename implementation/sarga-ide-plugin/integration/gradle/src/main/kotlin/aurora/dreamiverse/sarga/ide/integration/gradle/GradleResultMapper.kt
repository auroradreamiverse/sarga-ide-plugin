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
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Uri
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.gradle.tooling.model.GradleProject
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.HexFormat
import java.util.Properties

/** Projects the selected Gradle model and task outputs into shared IDE contracts. */
class GradleResultMapper(
    private val sdkHome: String? = System.getenv("SARGA_HOME"),
) {
    internal fun model(
        workspace: WorkspaceRef,
        root: Path,
        build: GradleProject,
        inspection: GradleTargetInspection,
    ): GradleBuildModel {
        val dialect = dialect(root)
        val projects = flatten(build).sortedBy(GradleProject::getPath)
        val tasks = projects.flatMap { it.tasks.map { task -> task.path } }.distinct().sorted()
        val fingerprint = sha256(
            (listOf(workspace.root.toString(), workspace.revision.toString(), dialect.id) + tasks)
                .joinToString("\u0000").toByteArray(),
        )
        val artifacts = mutableMapOf<String, List<Uri>>()
        val targets = projects.flatMap { project ->
            val names = project.tasks.map { it.name }.toSet()
            names.mapNotNull { name ->
                when {
                    name.startsWith("sargaInspect__") -> name.removePrefix("sargaInspect__")
                    name.startsWith("sargaCompile__") -> name.removePrefix("sargaCompile__")
                    else -> null
                }?.takeIf(String::isNotBlank)
            }.distinct().map { name ->
                val inspect = project.tasks.firstOrNull { it.name == "sargaInspect__$name" }?.path
                val directory = project.projectDirectory.toPath().toAbsolutePath().normalize()
                val details = inspect?.let { inspection.read(it, directory, project.path, name) }
                val declared = declaredOutputs(project, name, details?.kind)
                artifacts.putAll(declared)
                target(workspace, project, name, dialect, fingerprint, details, declared.values.flatten().distinct())
            }
        }.sortedWith(compareBy({ it.ref.module }, { it.ref.target }))
        val snapshot = ProjectSnapshot(workspace, dialect, targets, targets.singleOrNull()?.ref, emptyList())
        return GradleBuildModel(snapshot, tasks, projects.map { it.buildDirectory.toURI() }.distinct(), artifacts.toMap())
    }

    internal fun artefacts(paths: List<Uri>, request: GradleTaskRequest, operationId: String): List<ArtefactRef> =
        paths.mapNotNull { uri ->
            val file = Path.of(uri)
            val (format, identity) = when {
                Files.isRegularFile(file, NOFOLLOW_LINKS) -> file.fileName.toString().substringAfterLast('.', "file") to fileDigest(file)
                Files.isDirectory(file, NOFOLLOW_LINKS) -> "directory" to directoryDigest(file)
                else -> return@mapNotNull null
            }
            ArtefactRef(uri, format, identity, request.target, operationId, null)
        }

    internal fun build(request: GradleTaskRequest, primary: List<ArtefactRef>, outputs: List<ArtefactRef>, reused: Boolean): BuildOutput {
        val build = request.build ?: BuildRequest(
            request.target, request.target.target, "build", System.getProperty("os.name"),
            System.getProperty("os.arch"), null, request.taskPath, request.grant,
        )
        val diagnostics = if (primary.isEmpty()) listOf(
            gradleDiagnostic("gradle.output-unreported", "Gradle completed the task without a known output receipt.").copy(severity = "warning"),
        ) else emptyList()
        return BuildOutput(build, primary.firstOrNull(), outputs, reused, diagnostics)
    }

    private fun declaredOutputs(project: GradleProject, target: String, kind: String?): Map<String, List<Uri>> {
        val outputs = mapOf(
            "sargaCompile" to listOf("compiled/code.jar"),
            "sargaValidate" to listOf(".validation"),
            "sargaStageInputs" to listOf("inputs", "resource-snapshot", ".stage-inputs"),
            "sargaPackage" to (if (kind == "LIBRARY") listOf("library/library.jar", "resources") else listOf("resources")),
        )
        val targetRoot = project.projectDirectory.toPath().resolve("build/sarga/targets/$target")
        return project.tasks.mapNotNull { task ->
            val output = outputs.entries.firstOrNull { (stage, _) -> task.name == "${stage}__$target" }?.value
            output?.let { task.path to it.map { relative -> targetRoot.resolve(relative).toUri() } }
        }.toMap()
    }

    internal fun dialect(root: Path): SourceDialect {
        val published = publishedDialect(root)
        val configured = published ?: legacyDialect(root) ?: SourceDialect.KOTLIN.id
        return requireNotNull(SourceDialect.entries.firstOrNull { it.id == configured }) {
            val setting = if (published != null) "sarga.project.json dialect" else "sarga.dialect"
            "Sarga project setting $setting must be kotlin or java."
        }
    }

    private fun target(
        workspace: WorkspaceRef,
        project: GradleProject,
        name: String,
        dialect: SourceDialect,
        fingerprint: String,
        details: GradleTargetDetails?,
        outputs: List<Uri>,
    ): TargetModel {
        val sourceSet = if (project.tasks.any { it.name == "sargaTest__$name" }) "test" else "main"
        val source = project.projectDirectory.toPath().resolve("src/$sourceSet/sarga")
        val directory =
            project.projectDirectory
                .toPath()
                .toAbsolutePath()
                .normalize()
                .toUri()
        val ref = TargetRef(workspace, project.path, name, sdkHome ?: "sarga", fingerprint, dialect, directory)
        return TargetModel(
            ref,
            details?.sources ?: listOf(source.toUri()),
            outputs,
            details?.dependencies.orEmpty(),
            details?.profileIds.orEmpty(),
            CapabilitySet(setOf("gradle"), emptyMap(), fingerprint),
            kind = details?.kind,
            resourceOnly = details?.resourceOnly,
        )
    }

    private fun flatten(project: GradleProject): List<GradleProject> = listOf(project) + project.children.flatMap(::flatten)

    private fun sha256(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private fun directoryDigest(directory: Path): String {
        val digest = MessageDigest.getInstance("SHA-256")
        Files.walk(directory).use { paths ->
            paths.sorted().forEach { path ->
                require(!Files.isSymbolicLink(path)) { "Native output contains a symbolic link: $path" }
                val name = directory.relativize(path).joinToString("/")
                digest.update(name.toByteArray(Charsets.UTF_8))
                digest.update(0)
                if (Files.isRegularFile(path, NOFOLLOW_LINKS)) {
                    digest.update(fileDigest(path).toByteArray(Charsets.UTF_8))
                }
                digest.update(0)
            }
        }
        return HexFormat.of().formatHex(digest.digest())
    }

    private fun fileDigest(file: Path): String {
        val digest = MessageDigest.getInstance("SHA-256")
        DigestInputStream(Files.newInputStream(file), digest).use { it.transferTo(OutputStream.nullOutputStream()) }
        return HexFormat.of().formatHex(digest.digest())
    }
}

private val projectDeclarationJson = ObjectMapper()

private fun publishedDialect(root: Path): String? {
    val declaration = root.resolve("sarga.project.json")
    if (!Files.isRegularFile(declaration, NOFOLLOW_LINKS)) return null
    val manifest =
        try {
            Files.newInputStream(declaration, NOFOLLOW_LINKS).use(projectDeclarationJson::readTree)
        } catch (_: JsonProcessingException) {
            // The SDK validates the complete declaration when it publishes project facts.
            null
        }
    return manifest?.get("dialect")?.let(::declaredDialect) ?: sourceRootDialect(manifest)
}

private fun sourceRootDialect(manifest: JsonNode?): String? {
    val dialects =
        manifest
            ?.path("targets")
            ?.flatMap { target -> target.path("sourceRoots").toList() }
            .orEmpty()
            .mapNotNull { sourceRoot -> sourceRoot.get("dialect") }
            .map(::declaredDialect)
            .distinct()
    require(dialects.size <= 1) { "Sarga project source roots must declare a single dialect." }
    return dialects.singleOrNull()
}

private fun declaredDialect(dialect: JsonNode): String =
    requireNotNull(dialect.textValue()) { "Sarga project declaration dialect must be kotlin or java." }

private fun legacyDialect(root: Path): String? {
    val settings = root.resolve("gradle.properties")
    if (!Files.isRegularFile(settings)) return null
    val properties = Properties()
    Files.newInputStream(settings).use(properties::load)
    return properties.getProperty("sarga.dialect")?.trim()
}
