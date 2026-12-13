package ui.components

import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import java.awt.GraphicsEnvironment
import java.awt.Insets
import java.awt.Rectangle
import java.awt.Toolkit

/**
 * Computes startup window dimensions clamped to the active display's usable bounds (display bounds
 * minus taskbar / dock / menu bar insets).
 *
 * On Java 9+, AWT [GraphicsConfiguration.getBounds] and [Toolkit.getScreenInsets] already return
 * logical user-space coordinates (matching Compose Desktop `dp`), so HiDPI Windows laptops (e.g.
 * 1920×1080 at 125% or 150% scaling) get a window that fits cleanly on-screen instead of pushing
 * bottom action bars behind or below the taskbar.
 */
object WindowSizing {

    internal fun clampedSize(
        preferredWidth: Int,
        preferredHeight: Int,
        screenBounds: Rectangle?,
        screenInsets: Insets?,
        margin: Int = 16,
    ): DpSize {
        if (screenBounds == null || screenBounds.width <= 0 || screenBounds.height <= 0) {
            return DpSize(preferredWidth.dp, preferredHeight.dp)
        }
        val left = (screenInsets?.left ?: 0).coerceAtLeast(0)
        val right = (screenInsets?.right ?: 0).coerceAtLeast(0)
        val top = (screenInsets?.top ?: 0).coerceAtLeast(0)
        val bottom = (screenInsets?.bottom ?: 0).coerceAtLeast(0)

        val usableWidth = (screenBounds.width - left - right).coerceAtLeast(320)
        val usableHeight = (screenBounds.height - top - bottom).coerceAtLeast(240)

        val maxWidth = (usableWidth - margin).coerceAtLeast(minOf(320, usableWidth))
        val maxHeight = (usableHeight - margin).coerceAtLeast(minOf(240, usableHeight))

        return DpSize(
            width = minOf(preferredWidth, maxWidth).dp,
            height = minOf(preferredHeight, maxHeight).dp,
        )
    }

    fun initialSize(preferredWidth: Int, preferredHeight: Int, margin: Int = 16): DpSize {
        val (bounds, insets) = runCatching {
            if (GraphicsEnvironment.isHeadless()) return@runCatching null to null
            val config = GraphicsEnvironment.getLocalGraphicsEnvironment()
                .defaultScreenDevice.defaultConfiguration
            val b = config.bounds
            val i = Toolkit.getDefaultToolkit().getScreenInsets(config)
            b to i
        }.getOrDefault(null to null)
        return clampedSize(preferredWidth, preferredHeight, bounds, insets, margin)
    }
}
