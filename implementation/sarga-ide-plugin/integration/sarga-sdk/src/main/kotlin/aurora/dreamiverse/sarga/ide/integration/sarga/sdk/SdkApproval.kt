package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef

internal fun ActionGrant.approvesSdkAction(
    target: TargetRef,
    action: String,
): Boolean =
    trusted && this.action == action && workspace == target.workspace &&
        selectionFingerprint.isNotBlank() && selectionFingerprint == target.graphFingerprint &&
        confirmation.isNotBlank()
