package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugAttachApproval
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugAttachReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import java.util.UUID

internal fun approveAttach(run: RunRef, mode: String, onReview: (DebugAttachReview) -> Unit = {}) =
    DebugAttachApproval { plan ->
        val launch = checkNotNull(run.sdkReview)
        assertNotEquals(launch.planId, plan.planId)
        assertNotEquals(launch.planRevision, plan.planRevision)
        assertEquals(launch.hostGeneration, plan.ownerGeneration)
        assertEquals(run.nativeRunId, plan.runId)
        assertEquals(run.processId, plan.processRef)
        assertEquals(run.nativeBinding?.buildFingerprint ?: launch.buildFingerprint, plan.buildFingerprint)
        assertEquals(run.nativeBinding?.roleId ?: run.role, plan.roleId)
        assertEquals(run.nativeBinding?.destinationId ?: run.destinationId, plan.destinationId)
        assertEquals(run.nativeBinding?.worldId, plan.worldId)
        assertEquals(mode, plan.mode)
        onReview(plan)
        ActionGrant(checkNotNull(run.build.target).workspace, "debug.attach", true, plan.planRevision, UUID.randomUUID().toString())
    }
