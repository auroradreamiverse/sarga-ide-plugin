package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Reads and compares previews and dispatches authorized render and native-open requests. */
interface MediaPort {
    fun preview(request: MediaRequest): Result<MediaView>

    /** Reads the SDK's products or reviews the selected frame interval. */
    fun renderOptions(request: MediaRequest): Result<List<MediaRenderChoice>>

    fun seek(view: MediaView, time: Duration): Result<MediaView>
    fun compare(before: MediaView, after: MediaView): Result<ComparisonView>
    fun render(request: MediaRequest): Operation<RenderResult>
    fun openNative(asset: ArtefactRef, grant: ActionGrant): Result<Uri>

    /** Reviews a retained media selection and its qualified native application. */
    fun mediaHandoff(selection: MediaHandoffSelection): Result<MediaHandoffPlan>

    /** Opens the exact approved media selection in the reviewed application. */
    fun openMedia(request: ReviewedMediaHandoff): Result<Uri>
}
