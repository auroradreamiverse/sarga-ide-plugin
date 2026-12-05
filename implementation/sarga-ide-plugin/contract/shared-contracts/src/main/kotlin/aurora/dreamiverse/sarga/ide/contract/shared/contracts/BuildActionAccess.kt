package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Provides read-only discovery of the SDK build selections for a target. */
interface BuildActionAccess {
    /** Lists the native actions offered by the installed SDK. */
    fun actions(
        target: TargetRef,
        destinationId: String? = null,
    ): Result<List<BuildAction>>
}
