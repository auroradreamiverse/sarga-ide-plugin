package aurora.dreamiverse.sarga.ide.adapter.intellij

import com.intellij.openapi.Disposable
import com.intellij.openapi.util.Disposer
import com.intellij.util.ui.UIUtil
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.awt.Container
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.JRootPane
import javax.swing.JSplitPane
import javax.swing.SwingUtilities

class IntellijStoryboardWorkspaceTest {
    @Test
    fun reusesThePlayerAndReleasesAReplacedBoard() = SwingUtilities.invokeAndWait {
        val player = IntellijStoryboardWorkspace()
        val component = player.component
        val released = mutableListOf<String>()
        val first = player.begin()
        val still = JLabel("Box Recovery")
        assertTrue(player.replace(first) { still to Disposable { released.add(still.text) } })
        assertSame(still, labels(component).single())

        val second = player.begin()
        val timed = JLabel("City Movement")
        assertFalse(player.replace(first) { error("A superseded read must not create a player.") })
        assertTrue(player.replace(second) { timed to Disposable { released.add(timed.text) } })
        player.status("Background catalogue refresh")
        assertSame(timed, labels(component).single())
        assertEquals(listOf("Box Recovery"), released)

        Disposer.dispose(player)
        assertEquals(listOf("Box Recovery", "City Movement"), released)
        assertFalse(player.replace(second) { error("A closed editor must not create a player.") })
    }

    @Test
    fun keepsIndependentPaneStateAndDisposesOnlyTheUnfocusedPaneOnCollapse() = SwingUtilities.invokeAndWait {
        val player = IntellijStoryboardWorkspace()
        val active = mutableListOf("left", "right")
        player.replace(player.begin()) { JLabel("left") to Disposable { active.remove("left") } }
        val split = button(player.component, "Split view")
        assertTrue(split.text.isNullOrEmpty())
        assertEquals("Split view", split.accessibleContext.accessibleName)
        assertTrue(split.icon != null)
        split.doClick()
        player.replace(player.begin()) { JLabel("right") to Disposable { active.remove("right") } }
        assertEquals(setOf("left", "right"), labels(player.component).map { it.text }.toSet())
        button(player.component, "Single view").doClick()
        assertEquals(listOf("right"), active)
        assertEquals("right", labels(player.component).single().text)
        Disposer.dispose(player)
        assertEquals(emptyList<String>(), active)
    }

    private fun labels(root: Container): List<JLabel> =
        root.components.flatMap { if (it is JLabel) listOf(it) else if (it is Container) labels(it) else emptyList() }

    private fun button(root: Container, text: String): JButton =
        root.components.asSequence().flatMap { item ->
            if (item is JButton && item.toolTipText == text) sequenceOf(item)
            else if (item is Container) listOfNotNull(runCatching { button(item, text) }.getOrNull()).asSequence()
            else emptySequence()
        }.first()

    @Test
    fun fullScreenUsesOnlyTheFocusedPaneAndRestoresTheSameComparisonComponents() {
        SwingUtilities.invokeAndWait {
            val player = IntellijStoryboardWorkspace()
            val left = JLabel("Left board")
            val right = JLabel("Right board")
            player.replace(player.begin()) { left to null }
            button(player.component, "Split view").doClick()
            player.replace(player.begin()) { right to null }
            val root = JRootPane().apply { contentPane.add(player.component) }
            val comparison = checkNotNull(UIUtil.findComponentOfType(player.component, JSplitPane::class.java))
            comparison.setSize(1_200, 800)
            val firstPane = comparison.leftComponent
            val secondPane = comparison.rightComponent

            root.putClientProperty(STORYBOARD_FULL_SCREEN, true)
            comparison.doLayout()
            assertFalse(firstPane.isVisible)
            assertTrue(secondPane.isVisible)
            assertEquals(1_200, secondPane.width)
            assertEquals(800, secondPane.height)

            root.putClientProperty(STORYBOARD_FULL_SCREEN, false)
            comparison.doLayout()
            assertTrue(firstPane.isVisible)
            assertTrue(secondPane.isVisible)
            assertEquals(listOf(left, right), labels(comparison))
            Disposer.dispose(player)
        }
    }
}
