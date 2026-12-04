package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Prepares supported previews and renders the selected output range. */
interface SdkMediaAccess {
    fun renderOptions(request: MediaRenderOptionsQuery): Result<Page<MediaRenderOption>> =
        Result.failure(listOf(Diagnostic("media.render-options-unavailable", "error", "Render options are unavailable.", null, null, null)))

    fun preview(request: MediaRequest): Result<MediaView>
    fun render(request: MediaRequest): Operation<RenderResult>
    fun openNative(asset: ArtefactRef, grant: ActionGrant): Result<Uri>
}
