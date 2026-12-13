package ui.components

import ui.theme.TqDarkColors
import ui.theme.TqLightColors
import kotlin.test.Test
import kotlin.test.assertTrue

class MapTableThemeTest {

    @Test
    fun `tqHeatFill uses subtle TracQi violet tint over plate surface rather than legacy neon rainbow`() {
        for (palette in listOf(TqDarkColors, TqLightColors)) {
            val low = tqHeatFill(0.0, 0.0, 100.0, palette)
            val mid = tqHeatFill(50.0, 0.0, 100.0, palette)
            val high = tqHeatFill(100.0, 0.0, 100.0, palette)

            // All cells share violet's blue-dominant hue (never legacy pure green or pure red)
            assertTrue(low.blue >= low.green, "low cell should be violet-tinted, not green: $low")
            assertTrue(mid.blue >= mid.green, "mid cell should be violet-tinted, not yellow/green: $mid")
            assertTrue(high.blue >= high.red, "high cell should stay violet-tinted, not neon red: $high")

            // In dark theme, intensity increases monotonically with value from low -> mid -> high
            if (palette.isDark) {
                assertTrue(low.blue < mid.blue && mid.blue < high.blue,
                    "dark heatmap should ramp smoothly from low ($low) to mid ($mid) to high ($high)")
                // Background stays dark enough for light TqColors.text readability
                assertTrue(high.green < 0.55f, "high cell must keep dark-surface contrast for light text: $high")
            } else {
                // In light theme, stays light enough for dark ink text readability
                assertTrue(high.blue > 0.7f && high.red > 0.6f, "light heatmap must keep dark-text contrast: $high")
            }
        }
    }
}
