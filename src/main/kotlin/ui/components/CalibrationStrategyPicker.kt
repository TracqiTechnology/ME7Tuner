package ui.components

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import ecu.api.CalibrationStrategy
import ui.components.tq.Kicker
import ui.components.tq.Plate
import ui.components.tq.TqPrimaryButton
import ui.components.tq.TqSegmented
import ui.theme.TqTheme

private val CalibrationStrategy.label: String
    get() = when (this) {
        CalibrationStrategy.DS1 -> "Dyno Spectrum DS1"
        CalibrationStrategy.OEM -> "OEM Bosch (experimental)"
    }

/** Null selection means Automatic. Only Create or Apply commits a concrete choice. */
@Composable
internal fun CalibrationStrategyPicker(
    selection: CalibrationStrategy?,
    recommendation: CalibrationStrategy?,
    onSelect: (CalibrationStrategy?) -> Unit,
    active: CalibrationStrategy? = null,
    onApply: ((CalibrationStrategy) -> Unit)? = null,
    reading: Boolean = false,
    loggerOnly: Boolean = false,
) {
    val colors = TqTheme.colors
    val type = TqTheme.typography
    val proposed = selection ?: recommendation
    val conflict = proposed == CalibrationStrategy.OEM && recommendation == CalibrationStrategy.DS1
    Plate(Modifier.fillMaxWidth()) {
        Kicker("Calibration strategy")
        if (onApply != null) {
            Text(
                if (active == null) "Unconfirmed · DS1 map discovery enabled" else "Active · " + active.label,
                style = type.bodyMedium, color = colors.text, modifier = Modifier.testTag("strategy-active"),
            )
        }
        TqSegmented(
            options = listOf(null, CalibrationStrategy.DS1, CalibrationStrategy.OEM),
            selected = selection, onSelect = onSelect,
            label = { it?.label ?: "Automatic" },
            optionTag = { "strategy-" + (it?.name ?: "AUTO") },
        )
        val hint = when {
            reading -> "Checking definitions…"
            proposed == null && loggerOnly -> "Choose later in Setup when you load definitions."
            proposed == null -> "No strategy identified. Choose manually or load matching definitions."
            conflict -> "DS1 switch maps found. OEM Bosch is read-only with these definitions. Load native definitions to edit."
            else -> buildString {
                if (selection == null) {
                    append("Definitions suggest ").append(proposed.label).append(". ")
                    append(if (onApply == null) "Create" else "Apply").append(" confirms this choice. ")
                }
                when (proposed) {
                    CalibrationStrategy.DS1 -> {
                        if (recommendation != CalibrationStrategy.DS1) append("No DS1 switch maps detected. ")
                        append("Use switch maps where available and native maps for other families.")
                    }
                    CalibrationStrategy.OEM -> append("Assign native maps manually. DS1 profiles and switch maps are hidden.")
                }
            }
        }
        Text(hint, style = type.bodySmall, color = if (conflict) colors.warn else colors.text2,
            modifier = Modifier.testTag("strategy-hint"))
        if (onApply != null && proposed != null && proposed != active) {
            TqPrimaryButton("Apply " + proposed.label, onClick = { onApply(proposed) },
                small = true, modifier = Modifier.testTag("strategy-apply"))
        }
    }
}
