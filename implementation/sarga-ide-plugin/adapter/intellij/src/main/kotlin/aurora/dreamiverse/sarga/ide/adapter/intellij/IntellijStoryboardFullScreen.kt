package aurora.dreamiverse.sarga.ide.adapter.intellij

import java.awt.BorderLayout
import java.awt.GraphicsEnvironment
import java.awt.KeyEventDispatcher
import java.awt.KeyboardFocusManager
import java.awt.event.KeyEvent
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JWindow
import javax.swing.SwingUtilities

internal const val STORYBOARD_FULL_SCREEN = "sarga.storyboard.fullScreen"
private const val STORYBOARD_EXIT_FULL_SCREEN = "sarga.storyboard.exitFullScreen"

internal fun JComponent.exitStoryboardFullScreen() {
    (SwingUtilities.getRootPane(this)?.getClientProperty(STORYBOARD_EXIT_FULL_SCREEN) as? Runnable)?.run()
}

internal fun JComponent.isStoryboardFullScreen(): Boolean =
    SwingUtilities.getRootPane(this)?.getClientProperty(STORYBOARD_FULL_SCREEN) == true

internal fun storyboardNavigationHeight(height: Int): Int = (height * 0.05).toInt()

/** Moves the live player to the screen that contains the editor and returns it on exit. */
internal class IntellijStoryboardFullScreen(
    private val editor: JPanel,
    private val player: JComponent,
    private val changed: (Boolean) -> Unit,
) {
    private var window: JWindow? = null
    private val keys = KeyboardFocusManager.getCurrentKeyboardFocusManager()
    private val escape = KeyEventDispatcher { event ->
        if (event.id != KeyEvent.KEY_PRESSED || event.keyCode != KeyEvent.VK_ESCAPE ||
            window == null || SwingUtilities.getWindowAncestor(event.component) !== window
        ) {
            false
        } else {
            exit()
            true
        }
    }

    fun toggle() {
        if (window != null) {
            exit()
            return
        }
        if (GraphicsEnvironment.isHeadless() || !editor.isShowing) return
        val owner = SwingUtilities.getWindowAncestor(editor) ?: return
        val screen = editor.graphicsConfiguration ?: return
        val surface = JWindow(owner, screen)
        surface.rootPane.putClientProperty(STORYBOARD_FULL_SCREEN, true)
        surface.rootPane.putClientProperty(STORYBOARD_EXIT_FULL_SCREEN, Runnable { exit() })
        surface.bounds = screen.bounds
        surface.contentPane.add(player, BorderLayout.CENTER)
        window = surface
        keys.addKeyEventDispatcher(escape)
        try {
            screen.device.fullScreenWindow = surface
            surface.isVisible = true
            surface.requestFocus()
            changed(true)
        } catch (failure: RuntimeException) {
            exit()
            throw failure
        }
    }

    fun exit() {
        val surface = window ?: return
        window = null
        keys.removeKeyEventDispatcher(escape)
        val screen = surface.graphicsConfiguration.device
        if (screen.fullScreenWindow === surface) screen.fullScreenWindow = null
        editor.add(player, BorderLayout.CENTER)
        surface.dispose()
        editor.revalidate()
        editor.repaint()
        changed(false)
    }
}
