package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Requests an eligible import, reimport or conversion of the exact source. */
data class AssetConversion(
    val source: ArtefactRef,
    val target: TargetRef,
    val recipe: String,
    val destination: Uri,
    val grant: ActionGrant,
)
