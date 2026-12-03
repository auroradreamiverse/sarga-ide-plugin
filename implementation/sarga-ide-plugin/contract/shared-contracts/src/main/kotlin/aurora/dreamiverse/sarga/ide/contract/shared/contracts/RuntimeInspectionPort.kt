package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Projects visual state and hands off exact runtime evidence and native tool actions. */
interface RuntimeInspectionPort {
    fun insightsPlan(ref: ArtefactRef): Result<RuntimeInsightsPlan>
    fun openInsights(plan: RuntimeInsightsPlan, grant: ActionGrant): Operation<RuntimeInsightsHandoff>
    fun inspect(query: InspectionQuery): Result<RuntimeObservation>
    fun capture(request: CaptureRequest): Operation<RuntimeCapture>
    fun compare(before: RuntimeCapture, after: RuntimeCapture): Result<ComparisonView>
    fun openNative(run: RunRef, tool: String, grant: ActionGrant): Result<Uri>
}
