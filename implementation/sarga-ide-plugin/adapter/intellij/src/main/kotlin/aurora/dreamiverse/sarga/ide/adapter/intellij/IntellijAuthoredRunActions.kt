package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildItemReview

internal data class IntellijAuthoredRunActions(
    val build: suspend (BuildItemReview) -> Unit,
    val debug: suspend (BuildItemReview) -> Unit,
    val debugProblem: (BuildItemReview) -> String?,
    val showDebug: Boolean,
)
