package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Bytes
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef

class SdkResultMapper {
    fun diagnostic(nativeRecord: Bytes, target: TargetRef): Diagnostic {
        val message = nativeRecord.toByteArray().toString(Charsets.UTF_8).trim()
        return Diagnostic(
            "sdk.command",
            "error",
            message.ifEmpty { "Sarga failed for ${target.module}:${target.target}." },
            null,
            null,
            null,
        )
    }

    internal fun failure(reply: SdkReply, target: TargetRef): Result<Nothing> =
        Result.failure(listOf(diagnostic(Bytes(reply.errors.ifBlank { reply.output }.toByteArray()), target)))
}

internal fun sdkDiagnostic(code: String, message: String): Diagnostic =
    Diagnostic(code, "error", message, null, null, null)

internal fun sdkFailure(code: String, message: String): Result<Nothing> =
    Result.failure(listOf(sdkDiagnostic(code, message)))
