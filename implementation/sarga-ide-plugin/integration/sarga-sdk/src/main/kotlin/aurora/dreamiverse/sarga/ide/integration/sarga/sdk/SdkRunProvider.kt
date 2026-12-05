package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestination
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestinationQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunSession
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkRunAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import java.io.OutputStream
import java.nio.channels.Channels
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.ConcurrentHashMap

internal class SdkRunProvider(
    private val channel: SdkConnection,
) : SdkRunAccess {
    private val active = ConcurrentHashMap<RunRef, SdkOperation<RunSession>>()
    private val inputs = ConcurrentHashMap<RunRef, LaunchRequest>()
    private val mapper = SdkResultMapper()
    private val native = channel.nativeRuns

    override fun destinationOptions(query: RunDestinationQuery): Result<List<RunDestination>> {
        val build = query.build
        return when {
            query.target.workspace != channel.workspace || (build != null && build.target != query.target) -> {
                sdkFailure("sdk.run-selection", "Select an SDK destination for the exact workspace and build.")
            }

            query.legacyOnly || "ide" !in channel.commands || (build != null && build.receiptId == null) -> {
                destinations(query.target)
            }

            else -> {
                when (val options = native.destinations(query)) {
                    is Result.Failure -> {
                        options
                    }

                    is Result.Success -> {
                        if (build == null &&
                            "run" in channel.commands
                        ) {
                            Result.success(options.value + local())
                        } else {
                            options
                        }
                    }
                }
            }
        }
    }

    override fun destinations(target: TargetRef): Result<List<RunDestination>> =
        if (target.workspace == channel.workspace && "run" in channel.commands) {
            Result.success(listOf(local()))
        } else {
            channel.unsupported("run destinations")
        }

    override fun resolve(request: LaunchRequest): Result<LaunchPlan> {
        val target = request.target
        return when {
            target.workspace == channel.workspace && "ide" in channel.commands && request.debug -> {
                sdkFailure("sdk.unsupported", "Choose the reviewed debugger launch for this destination.")
            }

            target.workspace == channel.workspace && request.destinationId != "local" && "ide" in channel.commands -> {
                native.resolve(request)
            }

            else -> {
                localRunRejection(channel, request) ?: resolveLocal(request, local())
            }
        }
    }

    override fun launch(
        plan: LaunchPlan,
        grant: ActionGrant,
    ): Operation<RunSession> =
        if (plan.destination.id == "local") launchCommand(plan, grant) else native.launch(plan, grant)

    private fun launchCommand(
        plan: LaunchPlan,
        grant: ActionGrant,
    ): Operation<RunSession> =
        SdkOperation("run") {
            val selection = plan.request
            val target = selection.target
            if (grant != selection.grant || !grant.approvesSdkAction(target, "run")) {
                return@SdkOperation sdkFailure("sdk.unapproved", "Approve the exact Sarga run selection.")
            }
            if (plan.destination.id != selection.destinationId) {
                return@SdkOperation sdkFailure("sdk.run-selection", "Review the same destination before launch.")
            }
            val checked = localRunRejection(channel, selection) ?: resolveLocal(selection, local())
            if (checked is Result.Failure) return@SdkOperation checked
            val build = plan.resolvedBuild
            if (plan != (checked as Result.Success).value || build == null) {
                return@SdkOperation sdkFailure(
                    "sdk.run-selection",
                    "Review the same destination and completed build before launch.",
                )
            }

            val source = Path.of(build.uri)
            if (!Files.isRegularFile(source)) {
                return@SdkOperation sdkFailure(
                    "sdk.stale-artefact",
                    "The selected launch artefact is unavailable: $source",
                )
            }
            val dir = channel.outputDirectory("build/sarga/ide/runs/$id")
            val input = dir.resolve("selected.${build.format}")
            try {
                Files.copy(source, input)
                if (digest(input) != build.identity) {
                    return@SdkOperation sdkFailure(
                        "sdk.stale-artefact",
                        "The selected launch artefact has changed: $source",
                    )
                }
                if (isCancelled) return@SdkOperation sdkFailure("sdk.cancelled", "The run was cancelled before launch.")
                runNativeProcess(plan, build, input)
            } finally {
                Files.deleteIfExists(input)
                if (Files.list(dir).use { it.findAny().isEmpty }) Files.deleteIfExists(dir)
            }
        }

    private fun SdkOperation<RunSession>.runNativeProcess(
        plan: LaunchPlan,
        build: ArtefactRef,
        input: Path,
    ): Result<RunSession> {
        val selection = plan.request
        val arguments =
            if (build.format == "jar") {
                listOf("run", "-jar", input.toString())
            } else {
                listOf("run", input.toString())
            }
        val stdout = input.resolveSibling("stdout.log")
        val stderr = input.resolveSibling("stderr.log")
        val selectedRole = selection.roles.singleOrNull() ?: "local"
        // Workspace closure cancels registered runs under the same lock.
        val (child, role) =
            synchronized(channel) {
                val process = channel.start(arguments, stdout, stderr)
                val run = RunRef(id, build, plan.destination.id, selectedRole, process.pid().toString())
                attach(process)
                inputs[run] = selection
                active[run] = this
                process to run
            }
        val running =
            RunSession(
                id,
                plan,
                listOf(role),
                OperationPhase.RUNNING,
                emptyList(),
                listOf(stdout.toUri(), stderr.toUri()),
            )
        return try {
            publish("process-started", OperationPhase.RUNNING, snapshot = running)
            val exit = child.waitFor()
            val logs =
                listOf(stdout, stderr).filter(Files::isRegularFile).map {
                    ArtefactRef(it.toUri(), "log", digest(it), selection.target, id, null)
                }
            observeNativeExit(exit)
            val phase =
                when {
                    isCancelled -> OperationPhase.CANCELLED
                    exit != 0 -> OperationPhase.FAILED
                    else -> OperationPhase.COMPLETED
                }
            val ended = running.copy(phase = phase, logs = logs, liveLogs = emptyList())
            val diagnostics =
                if (exit == 0 || isCancelled) {
                    emptyList()
                } else {
                    failureDiagnostics(exit, selection.target, stdout, stderr, logs)
                }
            publish("process-exited", phase, snapshot = ended, outputs = logs, diagnostics = diagnostics)
            if (exit == 0 || isCancelled) Result.success(ended) else Result.Failure(diagnostics)
        } finally {
            active.remove(role)
            SdkConnection.terminate(child)
        }
    }

    private fun failureDiagnostics(
        exitCode: Int,
        target: TargetRef,
        stdout: Path,
        stderr: Path,
        logs: List<ArtefactRef>,
    ): List<Diagnostic> {
        val reply = SdkReply(exitCode, tail(stdout), tail(stderr))
        val source =
            when {
                reply.errors.isNotBlank() -> stderr
                reply.output.isNotBlank() -> stdout
                else -> null
            }?.toUri()
        val log = logs.firstOrNull { it.uri == source }
        return mapper.failure(reply, target, log).diagnostics
    }

    override fun stop(run: RunRef): Result<Unit> =
        if (run.nativeRunId != null) {
            native.stop(run)
        } else {
            active[run]?.cancel() ?: sdkFailure("sdk.run-inactive", "The exact Sarga run is no longer active.")
        }

    override fun resumeInputs(run: RunRef): Result<LaunchRequest> {
        if (run.nativeRunId != null) return native.inputs(run)
        val request = inputs[run]
        return if (request == null) {
            sdkFailure("sdk.run-unknown", "The exact Sarga run is unknown.")
        } else {
            Result.success(request.copy(grant = request.grant.copy(trusted = false, confirmation = "")))
        }
    }

    fun close() {
        active.values.forEach { it.cancel() }
        inputs.clear()
        native.clear()
    }

    private fun local(): RunDestination =
        RunDestination(
            "local",
            System.getProperty("os.name"),
            "local",
            channel.revision,
            System.getProperty("os.arch"),
            CapabilitySet(setOf("run", "stop"), emptyMap(), channel.revision),
        )
}

private fun LaunchRequest.hasLegacyRuntimeOverrides(): Boolean =
    debug || map != null || entry != null || arguments.isNotEmpty() ||
        roles.size > 1 || roles.any(String::isBlank) || variant != target.target

private fun ArtefactRef.isLegacyRunInput(target: TargetRef): Boolean =
    this.target == target && format in setOf("jar", "splan") && uri.scheme == "file" && identity.matches(sha256)

private val sha256 = Regex("[0-9a-f]{64}")

private fun digest(file: Path): String {
    val hash = MessageDigest.getInstance("SHA-256")
    DigestInputStream(Files.newInputStream(file), hash).use { it.transferTo(OutputStream.nullOutputStream()) }
    return HexFormat.of().formatHex(hash.digest())
}

private fun tail(path: Path): String =
    try {
        Files.newByteChannel(path).use { file ->
            val size = file.size()
            val start = (size - LOG_TAIL_BYTES).coerceAtLeast(0)
            file.position(start)
            Channels.newInputStream(file).readNBytes((size - start).toInt()).toString(Charsets.UTF_8)
        }
    } catch (_: NoSuchFileException) {
        ""
    }

private const val LOG_TAIL_BYTES = 65_536

private fun localRunRejection(
    channel: SdkConnection,
    request: LaunchRequest,
): Result<Nothing>? {
    val target = request.target
    val build = request.build
    return when {
        target.workspace != channel.workspace || request.destinationId != "local" || "run" !in channel.commands -> {
            channel.unsupported("the selected run destination")
        }

        request.hasLegacyRuntimeOverrides() -> {
            channel.unsupported("the requested runtime configuration")
        }

        build != null && !build.isLegacyRunInput(target) -> {
            sdkFailure("sdk.run-build", "Select an admitted Sarga archive or plan for this target.")
        }

        else -> {
            null
        }
    }
}

private fun resolveLocal(
    request: LaunchRequest,
    destination: RunDestination,
): Result<LaunchPlan> {
    val build = request.build
    val prerequisites =
        if (build == null) {
            listOf(
                sdkDiagnostic(
                    "sdk.run-build-required",
                    "Select the built archive or plan before launch.",
                ).copy(severity = "info"),
            )
        } else {
            emptyList()
        }
    return Result.success(
        LaunchPlan(
            request.copy(arguments = request.arguments.toList(), roles = request.roles.toList()),
            destination,
            build,
            prerequisites,
        ),
    )
}
