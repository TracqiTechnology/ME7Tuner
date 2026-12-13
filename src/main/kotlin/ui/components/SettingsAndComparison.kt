package ui.components

import androidx.compose.foundation.LocalScrollbarStyle
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

private val DEFAULT_COMPARISON_MIN_HEIGHT = 320.dp

/**
 * Shared calculator layout placing [settings] above [comparison] while leaving a pinned Write
 * section below it in the parent Column. On tall windows [comparison] fills the remaining height;
 * on laptop viewports (e.g. 1280x800) where [settings] leaves less than [minComparisonHeight], the
 * two scroll together so the data tables never collapse to 0 px while Write stays pinned below.
 */
@Composable
fun SettingsAndComparison(
    modifier: Modifier,
    gap: Dp = 12.dp,
    minComparisonHeight: Dp = DEFAULT_COMPARISON_MIN_HEIGHT,
    settings: @Composable ColumnScope.() -> Unit,
    comparison: @Composable () -> Unit
) {
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val viewport = constraints.maxHeight
        val scroll = rememberScrollState()
        Layout(
            contents = listOf(
                { Column(verticalArrangement = Arrangement.spacedBy(gap), content = settings) },
                comparison
            ),
            modifier = Modifier.fillMaxWidth().verticalScroll(scroll)
        ) { (settingsContent, comparisonContent), constraints ->
            val top = settingsContent.single().measure(constraints.copy(minHeight = 0))
            val gapPx = gap.roundToPx()
            val height = maxOf(minComparisonHeight.roundToPx(), viewport - top.height - gapPx)
            val bottom = comparisonContent.single().measure(Constraints.fixed(constraints.maxWidth, height))
            layout(constraints.maxWidth, top.height + gapPx + height) {
                top.place(0, 0)
                bottom.place(0, top.height + gapPx)
            }
        }
        if (scroll.maxValue > 0 && scroll.maxValue < Int.MAX_VALUE) {
            VerticalScrollbar(
                adapter = rememberScrollbarAdapter(scroll),
                modifier = Modifier.align(Alignment.CenterEnd).offset(x = 12.dp).fillMaxHeight(),
                style = LocalScrollbarStyle.current.copy(
                    unhoverColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                    hoverColor = MaterialTheme.colorScheme.onSurfaceVariant
                )
            )
        }
    }
}
