package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Reads and compares previews and dispatches authorized render and native-open requests. */
interface MediaPort {
    fun preview(request: MediaRequest): Result<MediaView>
    fun seek(view: MediaView, time: Duration): Result<MediaView>
    fun compare(before: MediaView, after: MediaView): Result<ComparisonView>
    fun render(request: MediaRequest): Operation<RenderResult>
    fun openNative(asset: ArtefactRef, grant: ActionGrant): Result<Uri>
}
