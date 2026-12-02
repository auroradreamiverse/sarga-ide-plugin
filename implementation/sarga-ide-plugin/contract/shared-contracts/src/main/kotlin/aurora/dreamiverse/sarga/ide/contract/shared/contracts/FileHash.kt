package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Pins the exact previous file contents used as a precondition. */
data class FileHash(
    val algorithm: String,
    val digest: String,
)
