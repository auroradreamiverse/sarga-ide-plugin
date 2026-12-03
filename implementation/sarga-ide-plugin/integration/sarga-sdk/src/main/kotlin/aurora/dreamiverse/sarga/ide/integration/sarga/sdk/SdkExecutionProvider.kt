package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildOutput
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CaptureRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugCommand
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSessionRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.InspectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeCapture
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeObservation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkBuildAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkDebugAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkInspectionAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Uri
import java.nio.file.Files
import java.nio.file.Path

internal class SdkExecutionProvider(
    private val channel: SdkConnection,
    private val mapper: SdkResultMapper,
) : SdkBuildAccess, SdkDebugAccess, SdkInspectionAccess {
    private val root = Path.of(channel.workspace.root)
    private val compileSelection = SdkCompileSelection(channel, mapper, root)
    private val declaredBuild = SdkNativeBuild(channel)
    private val missingCompileCommand = if ("compile" in channel.commands) null else "the native compile command"

    @Suppress("TooGenericExceptionCaught")
    override fun actions(target: TargetRef): Result<List<BuildAction>> =
        try {
            if (target.workspace == channel.workspace) {
                declaredBuild.actions(target)
            } else {
                sdkFailure("sdk.workspace", "Select the active IDE workspace revision.")
            }
        } catch (failure: Exception) {
            sdkFailure("sdk.build-actions", failure)
        }

    override fun check(request: BuildRequest): Result<List<Diagnostic>> = try {
        if (!approved(request)) {
            sdkFailure("sdk.unapproved", "Select and approve the exact Sarga compile request.")
        } else if (declaredBuild.supports(request)) {
            declaredBuild.check(request)
        } else if (!supportsCompile(request)) {
            channel.unsupported(missingCompileCommand ?: "validation of the requested compile selection")
        } else {
            compileSelection.check(request.target, selector(request.target))
        }
    } catch (failure: Exception) {
        sdkFailure("sdk.compile-selection", failure)
    }

    override fun build(request: BuildRequest): Operation<BuildOutput> =
        SdkOperation(request.action) {
            if (!approved(request)) {
                sdkFailure("sdk.unapproved", "Approve the Sarga build for this target.")
            } else if (declaredBuild.supports(request)) {
                declaredBuild.run(request, this)
            } else if (!supportsCompile(request)) {
                val feature =
                    missingCompileCommand ?: "compilation for the requested dialect, variant, platform or profile"
                channel.unsupported(feature)
            } else {
                val output = channel.outputDirectory("build/sarga/ide/$id").resolve("code.jar")
                val selection = selector(request.target)
                val arguments = listOf("compile", "--target", selection, "--jar", output.toString())
                val reply = execute(channel, listOf("-C", root.toString()) + arguments)
                if (reply.exitCode != 0) {
                    mapper.failure(reply, request.target)
                } else if (!Files.isRegularFile(output)) {
                    sdkFailure("sdk.build-output", "Sarga compilation did not publish the requested archive: $output")
                } else {
                    val published = output.toRealPath()
                    if (!published.startsWith(root.toRealPath())) {
                        return@SdkOperation sdkFailure(
                            "sdk.build-output",
                            "The published archive is outside the workspace: $output",
                        )
                    }
                    val artefact =
                        ArtefactRef(output.toUri(), "jar", artefactDigest(published), request.target, id, null)
                    channel.artefacts.record(artefact)
                    Result.success(BuildOutput(request, artefact, listOf(artefact), false, emptyList()))
                }
            }
        }

    override fun attach(request: DebugRequest): Operation<DebugSnapshot> = channel.unsupportedOperation("runtime debugging")
    override fun observe(session: DebugSessionRef): Operation<DebugSnapshot> =
        channel.unsupportedOperation("runtime debugger events")
    override fun command(command: DebugCommand): Result<DebugSnapshot> = channel.unsupported("runtime debugger commands")
    override fun detach(run: RunRef): Result<Unit> = channel.unsupported("runtime debugger detach")
    override fun inspect(query: InspectionQuery): Result<RuntimeObservation> = channel.unsupported("live runtime inspection")
    override fun capture(request: CaptureRequest): Operation<RuntimeCapture> = channel.unsupportedOperation("runtime captures")
    override fun openNative(run: RunRef, tool: String, grant: ActionGrant): Result<Uri> =
        channel.unsupported("opening a native runtime inspector")

    private fun supportsCompile(request: BuildRequest): Boolean =
        request.action == "compile" && missingCompileCommand == null &&
            request.target.dialect == SourceDialect.KOTLIN && request.variant == request.target.target &&
            request.profile == null &&
            request.platform in setOf("jvm", System.getProperty("os.name")) &&
            request.architecture in setOf("any", System.getProperty("os.arch"))

    private fun approved(request: BuildRequest): Boolean =
        request.target.workspace == channel.workspace &&
            request.declaredAction?.matches(request) != false &&
            request.grant.approvesSdkAction(request.target, request.action, request.approvalFingerprint)

    private fun selector(target: TargetRef): String = "${target.module.trimEnd(':')}:${target.target}"
}
