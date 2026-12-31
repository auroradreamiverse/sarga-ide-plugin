package aurora.dreamiverse.sarga.ide.adapter.intellij

import com.intellij.openapi.Disposable
import com.intellij.openapi.util.Disposer
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import java.awt.BorderLayout
import java.awt.FlowLayout
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLayeredPane
import javax.swing.JPanel
import javax.swing.JSplitPane
import javax.swing.plaf.basic.BasicSplitPaneUI

/** Keeps the storyboard editor stable while selections and their playback leases change. */
internal class IntellijStoryboardWorkspace : Disposable {
    internal data class Selection(val pane: Int, val generation: Long)

    private class Pane {
        var generation = 0L
        var owner: Disposable? = null
        val focus = JButton()
        val body = JPanel(BorderLayout())
        val view = JPanel(BorderLayout()).apply {
            add(focus, BorderLayout.NORTH)
            add(body, BorderLayout.CENTER)
        }
    }

    private val panes = List(2) { Pane() }
    private var first = 0
    private var focused = 0
    private var split = false
    private var closed = false
    private val panesContainer = JPanel(BorderLayout())
    private val splitButton = JButton().apply { addActionListener { toggleSplit() } }
    private val fullScreenButton = JButton()
    private val toolbar = JPanel(FlowLayout(FlowLayout.TRAILING, 4, 0)).apply {
        isOpaque = false
        add(splitButton)
        add(fullScreenButton)
    }
    private val player = object : JLayeredPane() {
        init {
            add(panesContainer, DEFAULT_LAYER)
            add(toolbar, PALETTE_LAYER)
        }

        override fun doLayout() {
            if (isStoryboardFullScreen()) {
                val bar = storyboardNavigationHeight(height)
                val widthOfIcons = minOf(width, toolbar.preferredSize.width)
                panesContainer.setBounds(0, 0, width, height)
                toolbar.setBounds(width - widthOfIcons - 6, height - bar, widthOfIcons, bar)
            } else {
                val bar = toolbar.preferredSize.height
                toolbar.setBounds(0, 0, width, bar)
                panesContainer.setBounds(0, bar, width, (height - bar).coerceAtLeast(0))
            }
        }
    }
    val component = JPanel(BorderLayout()).apply { add(player, BorderLayout.CENTER) }
    private val fullScreen = IntellijStoryboardFullScreen(component, player) { on ->
        fullScreenButton.setStoryboardIcon(
            if (on) StoryboardIcon.EXIT_FULL_SCREEN else StoryboardIcon.FULL_SCREEN,
            if (on) "Exit Full Screen" else "Full Screen",
        )
        splitButton.isVisible = !on
        markFocus()
        player.revalidate()
        player.repaint()
    }

    init {
        fullScreenButton.setStoryboardIcon(StoryboardIcon.FULL_SCREEN, "Full Screen")
        fullScreenButton.addActionListener { fullScreen.toggle() }
        panes.forEachIndexed { index, pane ->
            pane.focus.addActionListener {
                focused = index
                markFocus()
            }
            show(pane, JBLabel("Select a storyboard in the Sarga sidebar."), null)
        }
        arrange()
    }

    fun begin(): Selection {
        val pane = panes[focused]
        val selection = Selection(focused, ++pane.generation)
        replace(selection) { JBLabel("Loading storyboard…") to null }
        return selection
    }

    fun status(message: String) {
        if (panes[first].generation == 0L) replace(Selection(first, 0)) { JBLabel(message) to null }
    }

    fun replace(selection: Selection, content: () -> Pair<JComponent, Disposable?>): Boolean {
        val pane = panes[selection.pane]
        if (closed || pane.generation != selection.generation) return false
        val (view, disposable) = content()
        show(pane, view, disposable)
        return true
    }

    private fun show(pane: Pane, view: JComponent, owner: Disposable?) {
        pane.owner?.let(Disposer::dispose)
        pane.owner = owner
        pane.body.removeAll()
        pane.body.add(view, BorderLayout.CENTER)
        pane.body.revalidate()
        pane.body.repaint()
    }

    private fun toggleSplit() {
        split = !split
        if (split) {
            focused = 1 - first
        } else {
            val removed = panes[1 - focused]
            ++removed.generation
            show(removed, JBLabel("Select a storyboard in the Sarga sidebar."), null)
            first = focused
        }
        arrange()
    }

    private fun arrange() {
        panesContainer.removeAll()
        splitButton.setStoryboardIcon(
            if (split) StoryboardIcon.SINGLE else StoryboardIcon.SPLIT,
            if (split) "Single view" else "Split view",
        )
        val primary = panes[first].view
        val secondary = panes[1 - first].view
        if (split) {
            val comparison = comparisonView(primary, secondary)
            comparison.resizeWeight = 0.5
            panesContainer.add(comparison, BorderLayout.CENTER)
            comparison.setDividerLocation(0.5)
        } else {
            panesContainer.add(primary, BorderLayout.CENTER)
        }
        markFocus()
        panesContainer.revalidate()
        panesContainer.repaint()
    }

    private fun comparisonView(
        primary: JPanel,
        secondary: JPanel,
    ): JSplitPane =
        object : JSplitPane(HORIZONTAL_SPLIT, primary, secondary) {
            override fun doLayout() {
                val full = isStoryboardFullScreen()
                (ui as? BasicSplitPaneUI)?.divider?.isVisible = !full
                primary.isVisible = !full || focused == first
                secondary.isVisible = !full || focused != first
                if (full) {
                    panes[focused].view.setBounds(0, 0, width, height)
                } else {
                    super.doLayout()
                }
            }
        }

    private fun markFocus() {
        panes.forEachIndexed { index, pane ->
            pane.focus.isVisible = split && !player.isStoryboardFullScreen()
            pane.focus.text = if (index == first) "Left storyboard" else "Right storyboard"
            pane.focus.isSelected = index == focused
            pane.view.border = when {
                !split -> null
                index == focused -> BorderFactory.createLineBorder(JBColor.namedColor("Component.focusColor", JBColor.BLUE))
                else -> BorderFactory.createEmptyBorder(1, 1, 1, 1)
            }
        }
    }

    override fun dispose() {
        closed = true
        fullScreen.exit()
        for (pane in panes) {
            pane.owner?.let(Disposer::dispose)
            pane.owner = null
        }
    }
}
