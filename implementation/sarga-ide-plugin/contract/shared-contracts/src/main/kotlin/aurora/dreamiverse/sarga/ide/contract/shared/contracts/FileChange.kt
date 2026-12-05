package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Describes a new or changed file with its expected previous content state. */
data class FileChange(
    val path: Uri,
    val before: FileHash?,
    val after: Bytes,
    val executable: Boolean = false,
)
