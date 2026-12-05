package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Prepares supported previews and renders the selected output range. */
interface SdkMediaAccess {
    fun preview(request: MediaRequest): Result<MediaView>

    /** Reads the SDK's products or reviews the selected frame interval. */
    fun renderOptions(request: MediaRequest): Result<List<MediaRenderChoice>>

    fun render(request: MediaRequest): Operation<RenderResult>
    fun openNative(asset: ArtefactRef, grant: ActionGrant): Result<Uri>

    /** Reviews a retained media selection and its qualified native application. */
    fun mediaHandoff(selection: MediaHandoffSelection): Result<MediaHandoffPlan>

    /** Opens the exact approved media selection in the reviewed application. */
    fun openMedia(request: ReviewedMediaHandoff): Result<Uri>
}
