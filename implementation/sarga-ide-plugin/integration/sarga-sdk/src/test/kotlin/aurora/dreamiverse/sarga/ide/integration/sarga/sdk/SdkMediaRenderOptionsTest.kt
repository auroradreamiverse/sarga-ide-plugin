package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRenderOptionSelection
import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class SdkMediaRenderOptionsTest {
    @Test
    fun keepsProductSeparateFromPlaneAndRequiresTheReviewedScope() {
        val digest = "f".repeat(64)
        val choice = MediaRenderOptionSelection("render", "option-revision", listOf(MediaRange("frames", -1, 0)))
        val reply = ObjectMapper().readTree(
            """
            {"revision":"options","items":[{"sourceReceipt":{"receiptId":"scene","digest":"$digest"},
             "graphRevision":"graph","inputRevision":"inputs","optionId":"render","optionRevision":"option-revision",
             "passId":"main","productId":"main","planes":["beauty"],"profileId":"native","profileRevision":"profile",
             "clock":{"timelineId":"scene-clock","unit":"frames","numerator":1,"denominator":24},
             "allowedRanges":[{"unit":"frames","start":-2,"endExclusive":10}],"formats":["png"],
             "prerequisites":[],"reviewPlan":{"planId":"render-plan","planRevision":"selected-frames"}}]}
            """.trimIndent(),
        )
        val option = decodeRenderOptionPage(reply, "scene", digest, "graph", choice, 1).items.single()
        assertEquals("main", option.productId)
        assertEquals(listOf("beauty"), option.planes)
        assertEquals(-2L, option.allowedRanges.single().start)
        assertEquals("selected-frames", option.reviewPlan?.planRevision)
        assertThrows(IllegalArgumentException::class.java) {
            decodeRenderOptionPage(reply, "other-scene", digest, "graph", choice, 1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            decodeRenderOptionPage(reply, "scene", digest, "graph", choice.copy(optionRevision = "old"), 1)
        }
    }
}
