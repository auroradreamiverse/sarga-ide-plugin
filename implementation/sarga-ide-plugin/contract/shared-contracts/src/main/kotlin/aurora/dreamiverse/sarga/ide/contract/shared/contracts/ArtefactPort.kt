package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Lists and inspects exact saved output revisions. */
interface ArtefactPort {
    fun browse(query: ArtefactQuery): Result<Page<ArtefactView>>
    fun open(ref: ArtefactRef): Result<ArtefactView>
}
