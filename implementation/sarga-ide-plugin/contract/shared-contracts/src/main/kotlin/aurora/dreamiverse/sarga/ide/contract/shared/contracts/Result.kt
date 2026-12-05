package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Preserves a typed value or the diagnostics from the failing operation. */
sealed interface Result<out T> {
    data class Success<T>(val value: T) : Result<T>
    data class Failure(val diagnostics: List<Diagnostic>) : Result<Nothing>

    companion object {
        fun <T> success(value: T): Result<T> = Success(value)

        fun failure(diagnostics: List<Diagnostic>): Result<Nothing> = Failure(diagnostics.toList())
    }
}
