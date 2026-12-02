package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Identifies one bundled dialect catalogue, its Sarga source revision and compatible public module surfaces. */
data class CatalogueRef(
    val uri: Uri,
    val schema: String,
    val fingerprint: String,
    val sourceRevision: String,
    val dialect: SourceDialect,
    val moduleFingerprints: Map<String, String>,
)
