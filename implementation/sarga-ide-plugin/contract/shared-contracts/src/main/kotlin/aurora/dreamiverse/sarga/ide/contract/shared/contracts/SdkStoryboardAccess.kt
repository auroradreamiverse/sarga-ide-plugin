package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Reads authored editorial views and executes eligible board workflows. */
interface SdkStoryboardAccess {
    fun boards(target: TargetRef, cursor: String?): Result<Page<StoryboardView>>
    fun openBoard(board: ArtefactRef): Result<StoryboardView>
    fun run(board: ArtefactRef, grant: ActionGrant): Operation<List<ArtefactRef>>
}
