package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import java.nio.file.Path

/** Opens a writable Course fixture and uses its published SDK receipt and launch entries. */
internal class SdkCourseDebugFixture(
    val root: Path,
) {
    constructor(environment: String) : this(Path.of(checkNotNull(System.getenv(environment))).toRealPath())

    val target =
        TargetRef(
            WorkspaceRef("course-debug", root.toUri(), 1),
            ":",
            "course",
            checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE")),
            sdkFixtureDigest(root.resolve("sarga.project.json")),
            SourceDialect.KOTLIN,
        )

    fun archive(sdk: SargaSdkAdapter): ArtefactRef {
        val build =
            BuildRequest(target, "jvm", "main", "macos", "aarch64", "local-jvm", "plan-archive", grant("plan-archive"))
        return checkNotNull(courseValue(courseTerminal(sdk.build(build))).primary)
    }

    fun launch(
        archive: ArtefactRef,
        entry: String? = null,
    ): LaunchRequest {
        val launch = checkNotNull(archive.launch)
        return LaunchRequest(
            target,
            archive,
            "local-desktop",
            launch.variant,
            entry ?: launch.entries.single(),
            null,
            emptyList(),
            launch.roles,
            false,
            grant("run"),
        )
    }

    fun grant(action: String): ActionGrant =
        ActionGrant(target.workspace, action, true, target.graphFingerprint, "approved")

    fun inspectRun(
        runner: SargaSdkAdapter,
        request: LaunchRequest,
        inspect: (RunRef) -> Unit,
    ) {
        val run = runner.launch(courseValue(runner.resolve(request)), request.grant)
        try {
            val event =
                run.events().use { stream ->
                    stream
                        .filter { it.snapshot?.readiness == "ready" || it.terminal != null }
                        .findFirst()
                        .orElseThrow { IllegalStateException("The Course run ended without a readiness event.") }
                }
            event.terminal?.let(::courseValue)
            val ready =
                checkNotNull(event.snapshot?.takeIf { it.readiness == "ready" }) {
                    "The Course run completed before its readiness event."
                }
            inspect(ready.roles.single())
        } finally {
            run.cancel()
            courseTerminal(run)
        }
    }
}

internal fun <T> courseTerminal(operation: Operation<T>): Result<T> =
    checkNotNull(operation.events().use { it.toList().last() }.terminal)

internal fun <T> courseValue(result: Result<T>): T =
    when (result) {
        is Result.Success -> result.value
        is Result.Failure -> error(result.diagnostics.joinToString { it.message })
    }

internal const val COURSE_DEBUG_TIMEOUT = 180L
