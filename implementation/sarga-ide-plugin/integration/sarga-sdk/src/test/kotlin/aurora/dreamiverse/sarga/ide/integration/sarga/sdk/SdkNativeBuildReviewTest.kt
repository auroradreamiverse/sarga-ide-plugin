package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildInputReceipt
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.NativeBuildDetails
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.URI

class SdkNativeBuildReviewTest {
    @Test
    fun bindsNativeBuildApprovalAndWireRequestToExactSavedInputs() {
        val workspace = WorkspaceRef("course", URI.create("file:///course"), 1)
        val target = TargetRef(workspace, ":", ":client", "sdk", "graph", SourceDialect.KOTLIN)
        val action = BuildAction(
            "unreal-package", "shipping", listOf("client"), "Mac", "arm64", "unreal-desktop", "unreal",
            "current", listOf("cook", "stage", "package"), emptyList(), "action-pin",
            NativeBuildDetails("unreal", "unreal-5.8.0-42", "client", "profile-v1", listOf("entry"), listOf("project")),
        )
        val input = BuildInputReceipt("project-receipt", "f".repeat(64))
        val inputs = mapOf("project" to input)
        val grant = ActionGrant(workspace, action.id, true, action.approvalFingerprint(inputs), "approved")
        val request = BuildRequest(target, action.variant, "client", action.platform, action.architecture,
            action.profile, action.id, grant, action, inputs)

        assertTrue(nativeBuildApproved(action, request))
        assertFalse(nativeBuildApproved(action, request.copy(inputReceipts = mapOf("project" to input.copy(receiptId = "other")))))
        assertFalse(nativeBuildApproved(action, request.copy(inputReceipts = emptyMap())))
        val payload = nativeBuildPayload(action, request)
        assertEquals("profile-v1", payload["toolchainRevision"])
        assertEquals(mapOf("project" to mapOf("receiptId" to input.receiptId, "digest" to input.digest)), payload["inputReceipts"])
        assertEquals(mapOf("planId" to action.id, "planRevision" to "df0d3ae55dd2bca4e6b11cdac3169b4dacdf4296bf2d27b0a5fbf01dabae4d12", "authorizationRef" to "approved"), payload["review"])
        assertTrue(nativeBuildPayload(action.copy(native = null), request).isEmpty())
    }
}
