package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildOutput
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CaptureRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugCommand
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.InspectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestination
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunSession
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeCapture
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeObservation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkBuildAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkDebugAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkInspectionAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkRunAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Uri
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.HexFormat

internal class SdkExecutionProvider(
    private val channel: SdkConnection,
    private val mapper: SdkResultMapper,
) : SdkBuildAccess, SdkRunAccess, SdkDebugAccess, SdkInspectionAccess {
    private val root = Path.of(channel.workspace.root)

    override fun check(request: BuildRequest): Result<List<Diagnostic>> = try {
        if (!approved(request.grant, request.target) || request.grant.action != request.action) {
            sdkFailure("sdk.unapproved", "Select and approve the exact target inspection.")
        } else if (!supportsCompile(request) || "inspect" !in channel.commands) {
            channel.unsupported("inspection of the requested build selection")
        } else {
            val reply = channel.execute(projectCommand("inspect", "--target", selector(request.target)))
            if (reply.exitCode == 0) Result.success(emptyList()) else mapper.failure(reply, request.target)
        }
    } catch (failure: Exception) {
        sdkFailure("sdk.inspect", failure.message.orEmpty())
    }

    override fun build(request: BuildRequest): Operation<BuildOutput> =
        SdkOperation("compile") {
            if (!approved(request.grant, request.target) || request.grant.action != request.action) {
                sdkFailure("sdk.unapproved", "Approve the Sarga build for this target.")
            } else if (!supportsCompile(request)) {
                channel.unsupported("compilation for the requested dialect, variant, platform or profile")
            } else {
                val output = root.resolve("build/sarga/ide/$id/code.jar")
                Files.createDirectories(output.parent)
                val reply = execute(channel, projectCommand("compile", "--target", selector(request.target), "--jar", output.toString()))
                if (reply.exitCode != 0) {
                    mapper.failure(reply, request.target)
                } else if (!Files.isRegularFile(output)) {
                    sdkFailure("sdk.build-output", "Sarga compilation did not publish the requested archive: $output")
                } else {
                    val artefact = ArtefactRef(output.toUri(), "jar", digest(output), request.target, id, null)
                    Result.success(BuildOutput(request, artefact, listOf(artefact), false, emptyList()))
                }
            }
        }

    override fun destinations(target: TargetRef): Result<List<RunDestination>> =
        if (target.workspace == channel.workspace && "run" in channel.commands) {
            Result.success(listOf(localDestination()))
        } else {
            channel.unsupported("run destinations")
        }

    override fun resolve(request: LaunchRequest): Result<LaunchPlan> {
        val build = request.build
        if (!approved(request.grant, request.target) || "run" !in channel.commands || build == null ||
            request.destinationId != "local" || build.target != request.target ||
            build.format !in setOf("jar", "splan") || build.uri.scheme != "file") {
            return sdkFailure("sdk.launch-selection", "Select an approved local Sarga archive or plan for this target.")
        }
        if (request.debug || request.map != null || request.entry != null || request.arguments.isNotEmpty() ||
            request.roles.size > 1) return channel.unsupported("the requested runtime configuration")

        return Result.success(LaunchPlan(request, localDestination(), build, emptyList()))
    }

    override fun launch(plan: LaunchPlan, grant: ActionGrant): Operation<RunSession> =
        SdkOperation("run") {
            val request = plan.request
            val build = plan.resolvedBuild
            val resolved = resolve(request)
            if (resolved is Result.Failure) {
                resolved
            } else if (build == null || plan != (resolved as Result.Success).value || grant != request.grant) {
                sdkFailure("sdk.unapproved", "Review the same Sarga launch plan before running it.")
            } else {
                val file = Path.of(build.uri)
                if (!Files.isRegularFile(file) || digest(file) != build.identity) {
                    sdkFailure("sdk.stale-artefact", "The selected launch artefact has changed: $file")
                } else {
                    val arguments = if (build.format == "jar") arrayOf("run", "-jar", file.toString())
                    else arrayOf("run", file.toString())
                    var pid = ""
                    val reply = execute(channel, projectCommand(*arguments)) { pid = it.pid().toString() }
                    if (reply.exitCode != 0) mapper.failure(reply, request.target)
                    else Result.success(RunSession(id, plan, listOf(
                        RunRef(id, build, plan.destination.id, request.roles.singleOrNull() ?: "local", pid),
                    ), OperationPhase.COMPLETED, emptyList()))
                }
            }
        }

    override fun stop(run: RunRef): Result<Unit> = channel.unsupported("stopping an external run by process ID")
    override fun resumeInputs(run: RunRef): Result<LaunchRequest> = channel.unsupported("recovering previous launch inputs")
    override fun attach(request: DebugRequest): Operation<DebugSnapshot> = channel.unsupportedOperation("runtime debugging")
    override fun command(command: DebugCommand): Result<DebugSnapshot> = channel.unsupported("runtime debugger commands")
    override fun detach(run: RunRef): Result<Unit> = channel.unsupported("runtime debugger detach")
    override fun inspect(query: InspectionQuery): Result<RuntimeObservation> = channel.unsupported("live runtime inspection")
    override fun capture(request: CaptureRequest): Operation<RuntimeCapture> = channel.unsupportedOperation("runtime captures")
    override fun openNative(run: RunRef, tool: String, grant: ActionGrant): Result<Uri> =
        channel.unsupported("opening a native runtime inspector")

    private fun supportsCompile(request: BuildRequest): Boolean =
        request.action == "compile" && "compile" in channel.commands && request.target.dialect == SourceDialect.KOTLIN &&
            request.variant == request.target.target && request.profile == null &&
            request.platform in setOf("jvm", System.getProperty("os.name")) &&
            request.architecture in setOf("any", System.getProperty("os.arch"))

    private fun approved(grant: ActionGrant, target: TargetRef): Boolean =
        grant.trusted && grant.confirmation.isNotBlank() && grant.workspace == target.workspace &&
            grant.selectionFingerprint == target.graphFingerprint && target.workspace == channel.workspace

    private fun projectCommand(vararg arguments: String): List<String> = listOf("-C", root.toString(), *arguments)

    private fun selector(target: TargetRef): String = "${target.module.trimEnd(':')}:${target.target}"

    private fun localDestination(): RunDestination = RunDestination(
        "local", System.getProperty("os.name"), "local", channel.revision,
        System.getProperty("os.arch"), CapabilitySet(setOf("run"), emptyMap(), channel.revision),
    )

    private fun digest(file: Path): String {
        val hash = MessageDigest.getInstance("SHA-256")
        DigestInputStream(Files.newInputStream(file), hash).use { it.transferTo(OutputStream.nullOutputStream()) }
        return HexFormat.of().formatHex(hash.digest())
    }
}
