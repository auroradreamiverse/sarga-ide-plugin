package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Projects supported native observations and captures through an active session. */
interface SdkInspectionAccess : RuntimeInsightsAccess {
    fun inspect(query: InspectionQuery): Result<RuntimeObservation>
    fun capture(request: CaptureRequest): Operation<RuntimeCapture>
    fun openNative(run: RunRef, tool: String, grant: ActionGrant): Result<Uri>

    override fun openSavedInsights(
        ref: ArtefactRef,
        grant: ActionGrant,
    ): Result<Uri> =
        Result.failure(
            listOf(
                Diagnostic(
                    "inspection.insights-unavailable",
                    "error",
                    "The SDK cannot open this trace.",
                    null,
                    null,
                    null,
                ),
            ),
        )
}
