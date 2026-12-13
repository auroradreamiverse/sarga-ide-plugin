package aurora.dreamiverse.sarga.ide.adapter.intellij

import com.intellij.util.ui.JBUI
import java.awt.BasicStroke
import java.awt.Component
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import javax.swing.Icon
import javax.swing.JButton

internal enum class StoryboardIcon : Icon {
    SPLIT,
    SINGLE,
    FULL_SCREEN,
    EXIT_FULL_SCREEN,
    ;

    override fun getIconWidth(): Int = JBUI.scale(20)

    override fun getIconHeight(): Int = iconWidth

    override fun paintIcon(component: Component, graphics: Graphics, x: Int, y: Int) {
        val draw = graphics.create() as Graphics2D
        try {
            draw.translate(x, y)
            val scale = iconWidth / 24.0
            draw.scale(scale, scale)
            draw.color = component.foreground
            draw.stroke = BasicStroke(1.7f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
            draw.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            when (this) {
                SPLIT, SINGLE -> {
                    draw.drawRoundRect(3, 5, 18, 14, 4, 4)
                    if (this == SPLIT) draw.drawLine(12, 5, 12, 19)
                }

                FULL_SCREEN, EXIT_FULL_SCREEN -> {
                    val low = if (this == FULL_SCREEN) 3 else 8
                    val high = 24 - low
                    val inset = if (this == FULL_SCREEN) 5 else -5
                    for ((x0, x1) in listOf(low to low + inset, high to high - inset)) {
                        draw.drawLine(x0, low, x1, low)
                        draw.drawLine(x0, low, x0, low + inset)
                        draw.drawLine(x0, high, x1, high)
                        draw.drawLine(x0, high, x0, high - inset)
                    }
                }
            }
        } finally {
            draw.dispose()
        }
    }
}

internal fun JButton.setStoryboardIcon(value: Icon, action: String) {
    icon = value
    toolTipText = action
    accessibleContext.accessibleName = action
}
