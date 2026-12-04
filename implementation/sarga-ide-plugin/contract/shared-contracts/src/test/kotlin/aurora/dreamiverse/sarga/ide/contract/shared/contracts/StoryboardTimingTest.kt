package aurora.dreamiverse.sarga.ide.contract.shared.contracts

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class StoryboardTimingTest {
    @Test
    fun anEditorialCutBelongsToTheIncomingShot() {
        val establishingShot = StoryboardTickRange(-12, 24)
        val arrivalShot = StoryboardTickRange(24, 72)

        assertTrue(-12L in establishingShot)
        assertTrue(23L in establishingShot)
        assertFalse(24L in establishingShot)
        assertTrue(24L in arrivalShot)
        assertFalse(72L in arrivalShot)
    }

    @Test
    fun rejectsAnEmptyPanelAndAClockWithoutATickRate() {
        assertThrows(IllegalArgumentException::class.java) { StoryboardTickRange(24, 24) }
        assertThrows(IllegalArgumentException::class.java) { StoryboardTickRange(48, 24) }
        assertThrows(IllegalArgumentException::class.java) { StoryboardClock(0, -12) }
    }
}
