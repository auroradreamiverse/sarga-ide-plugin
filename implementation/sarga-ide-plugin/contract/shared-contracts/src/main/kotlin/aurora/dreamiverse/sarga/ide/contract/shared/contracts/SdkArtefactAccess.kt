package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Reads supported outputs using their actual format and recorded provenance. */
interface SdkArtefactAccess {
    fun browse(query: ArtefactQuery): Result<Page<ArtefactView>>
    fun open(ref: ArtefactRef): Result<ArtefactView>
    fun project(ref: ArtefactRef, selection: ReceiptProjectionSelection): Result<Page<ReceiptProjectionValue>> =
        Result.failure(listOf(Diagnostic("artefact.projection-unavailable", "error",
            "The selected SDK does not expose saved receipt projections.", null, null, null)))
}
