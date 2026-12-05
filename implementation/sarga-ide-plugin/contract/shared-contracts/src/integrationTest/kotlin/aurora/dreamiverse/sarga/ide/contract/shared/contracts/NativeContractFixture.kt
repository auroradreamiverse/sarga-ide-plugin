package aurora.dreamiverse.sarga.ide.contract.shared.contracts

import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

internal fun approve(
    target: TargetRef,
    action: String,
    fingerprint: String = target.graphFingerprint,
): ActionGrant = ActionGrant(target.workspace, action, true, fingerprint, "reviewed $action")

internal fun <T> requireSuccess(result: Result<T>): T =
    when (result) {
        is Result.Success -> result.value
        is Result.Failure -> error(result.diagnostics.joinToString { "${it.code}: ${it.message}" })
    }

internal fun projectTarget(
    root: Path,
    target: String,
    sdk: String = checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE")),
): TargetRef {
    val declarations = Files.readAllBytes(root.resolve("sarga.project.json"))
    val revision = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(declarations))
    return TargetRef(
        WorkspaceRef(root.fileName.toString(), root.toUri(), 1),
        ":",
        target,
        sdk,
        revision,
        SourceDialect.KOTLIN,
    )
}

internal fun copyProjectInputs(
    sandbox: Path,
    source: Path,
    include: List<String>,
): Path {
    val destination = Files.createDirectory(sandbox.resolve(source.fileName)).toRealPath()
    for (name in include) {
        val original = source.resolve(name)
        Files.walk(original).use { paths ->
            paths.filter { !it.fileName.toString().endsWith(".starter") }.forEach { path ->
                Files.copy(path, destination.resolve(source.relativize(path)))
            }
        }
    }
    return destination
}

internal fun <T> terminalResult(operation: Operation<T>): Result<T> =
    operation.events().use { checkNotNull(it.toList().last().terminal) }
