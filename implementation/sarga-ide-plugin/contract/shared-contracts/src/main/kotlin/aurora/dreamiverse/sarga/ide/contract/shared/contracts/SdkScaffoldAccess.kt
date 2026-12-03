package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Uses the installed SDK to review and apply native project and module scaffolds. */
interface SdkScaffoldAccess {
    /** Lists the native starter selections for the requested creation context. */
    fun starters(query: ScaffoldStarterQuery): Result<List<ScaffoldStarter>>

    /** Requests and retains the SDK's exact plan before any project files are written. */
    fun preview(request: ScaffoldRequest): Result<ScaffoldPlan>

    /** Applies a retained plan after approval and returns the verified destination. */
    fun apply(
        plan: ScaffoldPlan,
        grant: ActionGrant,
    ): Result<Uri>
}
