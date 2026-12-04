package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef

/** Retains the exact managed run and its launch plan across execution and debugger sessions. */
internal class SdkNativeRunTracker {
    private val runs = linkedMapOf<RunRef, SdkReviewedRun>()

    @Synchronized
    fun record(
        run: RunRef,
        reviewed: SdkReviewedRun,
    ) {
        runs.keys.removeIf { it.nativeRunId == run.nativeRunId && it.role == run.role }
        runs[run] = reviewed
        if (runs.size > RETAINED) runs.remove(runs.keys.first())
    }

    @Synchronized
    fun find(run: RunRef): SdkReviewedRun? = runs[run]

    @Synchronized
    fun clear() = runs.clear()

    private companion object {
        const val RETAINED = 64
    }
}
