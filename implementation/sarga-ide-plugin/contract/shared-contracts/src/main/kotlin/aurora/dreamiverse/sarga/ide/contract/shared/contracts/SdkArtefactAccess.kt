package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Reads supported outputs using their actual format and recorded provenance. */
interface SdkArtefactAccess : ArtefactProjectionAccess {
    fun browse(query: ArtefactQuery): Result<Page<ArtefactView>>

    fun open(ref: ArtefactRef): Result<ArtefactView>
}
