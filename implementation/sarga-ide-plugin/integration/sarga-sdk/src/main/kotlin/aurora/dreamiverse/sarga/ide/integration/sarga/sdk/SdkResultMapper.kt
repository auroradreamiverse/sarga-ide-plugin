package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Bytes
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import java.nio.channels.ClosedByInterruptException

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

    internal fun failure(
        reply: SdkReply,
        target: TargetRef,
        log: ArtefactRef? = null,
    ): Result.Failure {
        val message =
            reply.errors.ifBlank { reply.output }.ifBlank {
                "Sarga exited with code ${reply.exitCode} for ${target.module.trimEnd(':')}:${target.target}."
            }
        return Result.Failure(listOf(diagnostic(Bytes(message.toByteArray()), target).copy(log = log)))
    }
}

internal fun sdkDiagnostic(code: String, message: String): Diagnostic =
    Diagnostic(code, "error", message, null, null, null)

internal fun sdkFailure(code: String, message: String): Result<Nothing> =
    Result.failure(listOf(sdkDiagnostic(code, message)))

internal const val SDK_CANCELLED_CODE = "sdk.cancelled"

internal fun sdkCancelled(): Result<Nothing> = sdkFailure(SDK_CANCELLED_CODE, "The Sarga SDK operation was cancelled.")

internal fun sdkFailure(
    code: String,
    failure: Exception,
    fallback: String = failure.javaClass.simpleName,
): Result<Nothing> {
    if (failure is InterruptedException || failure is ClosedByInterruptException) {
        Thread.currentThread().interrupt()
        return sdkCancelled()
    }
    return sdkFailure(code, failure.message ?: fallback)
}
