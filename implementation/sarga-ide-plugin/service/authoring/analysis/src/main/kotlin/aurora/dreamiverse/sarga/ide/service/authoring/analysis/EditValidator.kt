package aurora.dreamiverse.sarga.ide.service.authoring.analysis

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.EditPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result

internal class EditValidator {
    fun validate(plan: EditPlan, snapshots: DocumentSnapshots): Result<EditPlan> = synchronized(snapshots) {
        for ((uri, changes) in plan.changes.groupBy { it.span.uri }) {
            val current = snapshots.read(plan.target.workspace, uri)
                ?: return@synchronized analysisFailure("analysis.edit-source", "Open the edited document before reviewing its changes: $uri")
            val ranges = changes.map { it.span.range }.sortedBy { it.start }
            if (current.target.dialect != plan.target.dialect || changes.any { it.span.revision != current.version } ||
                ranges.any { !current.text.containsRange(it) }) {
                return@synchronized analysisFailure("analysis.edit-stale", "The edits are invalid for the current text of $uri.")
            }
            if (ranges.zipWithNext().any { (left, right) -> left.start == right.start || left.end > right.start }) {
                return@synchronized analysisFailure("analysis.edit-overlap", "The SDK returned overlapping edits for $uri.")
            }
        }
        Result.success(plan)
    }
}
