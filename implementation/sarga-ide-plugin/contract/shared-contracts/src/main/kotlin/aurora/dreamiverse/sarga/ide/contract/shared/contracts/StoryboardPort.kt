package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Reads board and shot contexts and runs named eligible storyboard workflows. */
interface StoryboardPort {
    fun boards(target: TargetRef, cursor: String?): Result<Page<StoryboardView>>
    fun open(board: ArtefactRef): Result<StoryboardView>
    fun shot(board: ArtefactRef, id: String): Result<StoryboardShot>
    fun shotAt(board: ArtefactRef, time: Duration): Result<StoryboardShot>
    fun run(board: ArtefactRef, grant: ActionGrant): Operation<List<ArtefactRef>>
}
