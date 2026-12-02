package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Describes a Sarga or JVM dependency with its scope and any available source or binary attachments. */
data class DependencyView(
    val coordinate: String,
    val kind: String,
    val sources: Uri?,
    val binary: ArtefactRef?,
    val scope: String? = null,
)
