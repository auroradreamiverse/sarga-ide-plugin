package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Reads authored editorial views and executes eligible board workflows. */
interface SdkStoryboardAccess {
    fun boards(target: TargetRef, cursor: String?): Result<Page<StoryboardView>>
    fun openBoard(board: ArtefactRef): Result<StoryboardView>

    /** Lists the SDK actions for the reviewed board and optional shot. */
    fun actions(selection: StoryboardActionQuery): Result<List<StoryboardAction>> = Result.success(emptyList())

    /** Submits the exact reviewed action and returns its retained output references. */
    fun produce(request: StoryboardProductionRequest): Operation<List<ArtefactRef>> = run(request.board, request.grant)
    fun run(board: ArtefactRef, grant: ActionGrant): Operation<List<ArtefactRef>>
}
