package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildOutput
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CaptureRequest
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
) : SdkBuildAccess,
    SdkDebugAccess by channel.debugger,
    SdkInspectionAccess {
    private val root = Path.of(channel.workspace.root)
    private val compileSelection = SdkCompileSelection(channel, mapper, root)
    private val declaredBuild = SdkNativeBuild(channel)
    private val inspection = SdkNativeInspection(channel)
    private val missingCompileCommand = if ("compile" in channel.commands) null else "the native compile command"

    override fun prepareGradlePublication(target: TargetRef): Result<Unit> {
        val scope = SdkBuildScope.resolve(target)
        val producer =
            SdkReceiptProducerSettings.configured(scope.root, scope.target.sdkTargetId()) ?: return Result.success(Unit)
        val publication = channel.producerAt(scope.root, producer)
        return when (
            val reported =
                publication.capabilities(
                    scope.target,
                    setOf("receipts.publish"),
                    requireTarget = true,
                )
        ) {
            is Result.Failure -> {
                reported
            }

            is Result.Success -> {
                if ("receipts.publish" in reported.value.available) {
                    Result.success(Unit)
                } else {
                    reported.value.unavailable["receipts.publish"]?.let { Result.failure(listOf(it)) }
                        ?: channel.unsupported("registered external output publication")
                }
            }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    override fun actions(
        target: TargetRef,
        destinationId: String?,
    ): Result<List<BuildAction>> =
        try {
            if (target.workspace == channel.workspace) {
                declaredBuild.actions(target, destinationId)
            } else {
                sdkFailure("sdk.workspace", "Select the active IDE workspace revision.")
            }
        } catch (failure: Exception) {
            sdkFailure("sdk.build-actions", failure)
        }

    override fun check(request: BuildRequest): Result<List<Diagnostic>> =
        try {
            val rejected = admissionFailure(request)
            if (rejected != null) {
                rejected
            } else if (declaredBuild.supports(request)) {
                declaredBuild.check(request)
            } else if (!supportsCompile(request)) {
                channel.unsupported(missingCompileCommand ?: "validation of the requested compile selection")
            } else {
                compileSelection.check(request.target, selector(request))
            }
        } catch (failure: Exception) {
            sdkFailure("sdk.compile-selection", failure)
        }

    override fun build(request: BuildRequest): Operation<BuildOutput> =
        SdkOperation(request.action) {
            val rejected = admissionFailure(request)
            if (rejected != null) {
                rejected
            } else if (declaredBuild.supports(request)) {
                declaredBuild.run(request, this)
            } else if (!supportsCompile(request)) {
                val feature =
                    missingCompileCommand ?: "compilation for the requested dialect, variant, platform or profile"
                channel.unsupported(feature)
            } else if (request.itemReview?.let { !SdkBuildItemReview.unchanged(it) } == true) {
                sdkFailure("sdk.compile-selection", "The authored build item changed. Review it again.")
            } else {
                val output = channel.outputDirectory("build/sarga/ide/$id").resolve("code.jar")
                val selection = selector(request)
                val arguments = listOf("compile", "--target", selection, "--jar", output.toString())
                val refresh = listOfNotNull(request.refreshScope?.let { "--refresh" })
                val reply = execute(channel, listOf("-C", root.toString()) + refresh + arguments)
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
                    if (request.itemReview != null && !SdkPlanArchiveIndex.hasSelectedPlan(published, selection)) {
                        return@SdkOperation sdkFailure(
                            "sdk.build-output",
                            "Sarga did not publish the reviewed plan for $selection.",
                        )
                    }
                    val format = if (request.itemReview == null) "jar" else "sarga-plan-archive"
                    val artefact =
                        ArtefactRef(
                            output.toUri(),
                            format,
                            artefactDigest(published),
                            request.target,
                            id,
                            request.itemReview?.source,
                        )
                    channel.artefacts.record(artefact)
                    Result.success(BuildOutput(request, artefact, listOf(artefact), false, emptyList()))
                }
            }
        }

    override fun inspect(query: InspectionQuery): Result<RuntimeObservation> = inspection.inspect(query)

    override fun capture(request: CaptureRequest): Operation<RuntimeCapture> = inspection.capture(request)

    override fun openNative(run: RunRef, tool: String, grant: ActionGrant): Result<Uri> =
        inspection.openNative(run, tool, grant)

    override fun openSavedInsights(
        ref: ArtefactRef,
        grant: ActionGrant,
    ): Result<Uri> = inspection.openSavedInsights(ref, grant)

    private fun supportsCompile(request: BuildRequest): Boolean =
        request.action == "compile" && missingCompileCommand == null &&
            (request.itemReview != null || request.target.dialect == SourceDialect.KOTLIN) &&
            request.variant == request.target.target &&
            request.profile == null &&
            request.platform in setOf("jvm", System.getProperty("os.name")) &&
            request.architecture in setOf("any", System.getProperty("os.arch"))

    private fun admissionFailure(request: BuildRequest): Result<Nothing>? {
        val scope = request.refreshScope
        val approved =
            request.target.workspace == channel.workspace &&
                request.declaredAction?.matches(request) != false &&
                request.grant.approvesSdkAction(request.target, request.action, request.approvalFingerprint)
        val refreshAvailable =
            channel.advertisesRefresh && scope == channel.workspace.root && scope == request.itemReview?.refreshScope &&
                request.declaredAction == null && request.profile == null && request.action == "compile"
        return when {
            !approved -> {
                sdkFailure("sdk.unapproved", "Approve the exact Sarga build request.")
            }

            scope != null && !refreshAvailable -> {
                sdkFailure("sdk.build-cache", "Refresh is unavailable for the selected build scope.")
            }

            else -> {
                null
            }
        }
    }

    private fun selector(request: BuildRequest): String =
        request.itemReview?.item?.selector ?: request.target.sdkTargetId()
}
