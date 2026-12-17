package domain.model.logplotter

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The Log Plotter pickers (pane channel picker and the command-bar channel dropdown) share one
 * categorisation: [LogChannelCatalog.groupByCategory].
 */
class LogChannelCatalogGroupingTest {

    private fun channel(id: String, category: LogChannelCategory, unit: String = "") =
        PlotParameterDescriptor(id = id, name = id, alias = "", unit = unit, category = category)

    @Test
    fun `groups follow the category declaration order and empty categories are dropped`() {
        val grouped = LogChannelCatalog.groupByCategory(
            listOf(
                channel("tmot", LogChannelCategory.TEMPERATURES, "°C"),
                channel("nmot", LogChannelCategory.ENGINE_SPEED, "rpm"),
                channel("pvdks_w", LogChannelCategory.BOOST_PRESSURE, "mbar"),
                channel("tans", LogChannelCategory.TEMPERATURES, "°C"),
            ),
        )

        // LogChannelCategory declares BOOST_PRESSURE, then ENGINE_SPEED, then TEMPERATURES.
        assertEquals(
            listOf(LogChannelCategory.BOOST_PRESSURE, LogChannelCategory.ENGINE_SPEED, LogChannelCategory.TEMPERATURES),
            grouped.keys.toList(),
        )
    }

    @Test
    fun `channels keep their input order inside a category`() {
        val grouped = LogChannelCatalog.groupByCategory(
            listOf(
                channel("tmot", LogChannelCategory.TEMPERATURES),
                channel("nmot", LogChannelCategory.ENGINE_SPEED),
                channel("tans", LogChannelCategory.TEMPERATURES),
                channel("tmot_2", LogChannelCategory.TEMPERATURES),
            ),
        )

        assertEquals(listOf("tmot", "tans", "tmot_2"), grouped.getValue(LogChannelCategory.TEMPERATURES).map { it.id })
    }

    @Test
    fun `no channels give no groups`() {
        assertTrue(LogChannelCatalog.groupByCategory(emptyList()).isEmpty())
    }
}
