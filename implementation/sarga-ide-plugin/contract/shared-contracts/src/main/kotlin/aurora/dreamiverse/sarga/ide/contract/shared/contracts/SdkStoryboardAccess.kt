package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Discovers and starts SDK-native production from a portable board cut. */
interface SdkStoryboardNativeAccess {
    fun actions(selection: StoryboardNativeSelection): Result<List<StoryboardAction>>
    fun produce(request: NativeStoryboardProductionRequest): Operation<List<ArtefactRef>>
}

/** Reads authored editorial views and executes eligible board workflows. */
interface SdkStoryboardAccess {
    fun boards(target: TargetRef, cursor: String?): Result<Page<StoryboardView>>
    fun openBoard(board: ArtefactRef): Result<StoryboardView>

    /** Lists the SDK actions for the reviewed board and optional shot. */
    fun actions(selection: StoryboardActionQuery): Result<List<StoryboardAction>>

    /** Submits the exact reviewed action and returns its retained output references. */
    fun produce(request: StoryboardProductionRequest): Operation<List<ArtefactRef>>
    fun run(board: ArtefactRef, grant: ActionGrant): Operation<List<ArtefactRef>>
}
