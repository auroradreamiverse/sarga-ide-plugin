package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Projects supported native observations and captures through an active session. */
interface SdkInspectionAccess {
    fun insightsPlan(ref: ArtefactRef): Result<RuntimeInsightsPlan>
    fun openInsights(plan: RuntimeInsightsPlan, grant: ActionGrant): Operation<RuntimeInsightsHandoff>
    fun inspect(query: InspectionQuery): Result<RuntimeObservation>
    fun capture(request: CaptureRequest): Operation<RuntimeCapture>
    fun openNative(run: RunRef, tool: String, grant: ActionGrant): Result<Uri>
}
