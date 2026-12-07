package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Lists and inspects exact saved output revisions. */
interface ArtefactPort : ArtefactProjectionAccess {
    fun browse(query: ArtefactQuery): Result<Page<ArtefactView>>

    fun open(ref: ArtefactRef): Result<ArtefactView>

    fun openStoryboardReceipt(query: StoryboardReceiptQuery): Result<StoryboardReceiptOutput> =
        Result.failure(listOf(Diagnostic("artefact.storyboard-owner-unavailable", "error",
            "The original storyboard receipt provider is unavailable.", null, null, null)))
}
