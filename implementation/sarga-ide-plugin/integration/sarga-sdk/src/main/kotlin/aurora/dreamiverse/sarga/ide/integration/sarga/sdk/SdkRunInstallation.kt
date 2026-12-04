package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.InstallReceipt
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunSession
import com.fasterxml.jackson.databind.JsonNode

/** Uses a separate SDK installer only when the reviewed launch requires its receipt. */
internal class SdkRunInstallation(
    private val run: SdkReviewedRun,
) {
    fun prepare(
        review: Map<String, String>,
        operation: SdkOperation<RunSession>,
    ): Result<InstallReceipt?> =
        if (run.plan.installRequired && run.plan.request.restartOf == null) {
            when (val admission = run.requests.start("run.install", mapOf("review" to review))) {
                is Result.Failure -> admission
                is Result.Success -> observe(admission.value, operation)
            }
        } else {
            Result.success(null)
        }

    private fun observe(
        reference: SdkIdeOperation,
        operation: SdkOperation<RunSession>,
    ): Result<InstallReceipt> {
        operation.cancelThrough(reference::cancel)
        val terminal =
            reference.observe { event ->
                operation.publish("install", OperationPhase.RUNNING, diagnostics = sdkIdeDiagnostics(event))
            }
        val status = sdkIdeText(terminal, "status")
        if (status != "ok") {
            val diagnostics = sdkIdeDiagnostics(terminal)
            return when {
                diagnostics.isNotEmpty() -> Result.failure(diagnostics)
                status == "cancelled" -> sdkCancelled()
                else -> sdkFailure("sdk.run-install", "Sarga ended installation without a receipt or diagnostic.")
            }
        }
        val receipt = decode(terminal.required("result"))
        val installed =
            RunSession(
                operation.id,
                run.plan,
                emptyList(),
                OperationPhase.RUNNING,
                emptyList(),
                readiness = "pending",
                installReceiptId = receipt.receiptId,
                nativeState = "installed",
                installation = receipt,
            )
        operation.publish("installed", OperationPhase.RUNNING, installed)
        return Result.success(receipt)
    }

    fun decode(record: JsonNode): InstallReceipt {
        val build = requireNotNull(run.plan.resolvedBuild)
        val receipt =
            InstallReceipt(
                sdkIdeText(record, "receiptId"),
                sdkIdeText(record, "buildReceiptId"),
                sdkIdeText(record, "inputDigest"),
                sdkIdeText(record, "entryId"),
                sdkIdeText(record, "roleId"),
                sdkIdeText(record, "destinationId"),
                record.path("applicationId").textValue(),
                record.path("nativeDeviceId").textValue(),
            )
        require(
            receipt.buildReceiptId == build.receiptId && receipt.inputDigest == build.identity &&
                receipt.entryId == run.entry && receipt.roleId == run.role &&
                receipt.destinationId == run.plan.destination.id,
        ) { "Sarga installed a different build, entry, role or destination." }
        return receipt
    }
}
