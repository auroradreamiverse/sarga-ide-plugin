package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildItemReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef

internal data class IntellijAuthoredRunActions(
    val build: suspend (BuildItemReview) -> Unit,
    val debug: suspend (BuildItemReview, IntellijDebuggerObserver) -> Unit,
    val stop: suspend (RunRef) -> Unit,
    val detach: suspend (RunRef) -> Unit,
    val debugProblem: (BuildItemReview) -> String?,
    val showDebug: Boolean,
)
