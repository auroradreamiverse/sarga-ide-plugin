package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Describes a resolved Sarga or JVM dependency and its attached source or binaries. */
data class DependencyView(
    val coordinate: String,
    val kind: String,
    val sources: Uri?,
    val binary: ArtefactRef?,
)
