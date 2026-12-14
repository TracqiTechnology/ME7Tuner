package ecu.med9

import data.preferences.kffwtbr.KffwtbrPreferences
import data.preferences.kfldhbn.KfldhbnPreferences
import data.preferences.kfldimx.KfldimxPreferences
import data.preferences.kfldiopu.KfldioPuPreferences
import data.preferences.kfldrl.KfldrlPreferences
import data.preferences.kfldrq0.Kfldrq0Preferences
import data.preferences.kfldrq1.Kfldrq1Preferences
import data.preferences.kfldrq2.Kfldrq2Preferences
import data.preferences.kfmiop.KfmiopPreferences
import data.preferences.kfmirl.KfmirlPreferences
import data.preferences.kfvpdksd.KfvpdksdPreferences
import data.preferences.kfwdkmsn.KfwdkmsnPreferences
import data.preferences.kfzw.KfzwPreferences
import data.preferences.kfzwop.KfzwopPreferences
import data.preferences.krkte.KrktePreferences
import data.preferences.wdkugdn.WdkugdnPreferences
import ecu.api.EcuMapCatalog
import ecu.api.EcuMapCatalog.MapSlot
import ecu.api.EcuMapCatalog.PlatformSnapshotMaps
import ecu.api.EcuMapCatalog.SnapshotResolutionContext

/**
 * Authoritative map catalog & snapshot resolver for Bosch MED9.x.
 */
object Med9MapCatalog : EcuMapCatalog {

    override val setupSlots: List<MapSlot> = listOf(
        MapSlot("KRKTE", KrktePreferences),
        MapSlot("KFMIOP", KfmiopPreferences),
        MapSlot("KFMIRL", KfmirlPreferences),
        MapSlot("KFZWOP", KfzwopPreferences),
        MapSlot("KFZW", KfzwPreferences),
        MapSlot("KFVPDKSD", KfvpdksdPreferences),
        MapSlot("WDKUGDN", WdkugdnPreferences),
        MapSlot("KFWDKMSN", KfwdkmsnPreferences),
        MapSlot("KFLDRL", KfldrlPreferences),
        MapSlot("KFLDIMX", KfldimxPreferences),
        MapSlot("KFLDHBN", KfldhbnPreferences),
        MapSlot("KFLDIOPU", KfldioPuPreferences),
        MapSlot("KFWTBR", KffwtbrPreferences),
        MapSlot("KFLDRQ0", Kfldrq0Preferences),
        MapSlot("KFLDRQ1", Kfldrq1Preferences),
        MapSlot("KFLDRQ2", Kfldrq2Preferences)
    )

    override val agentKeyMapNames: List<String> = listOf(
        "MLHFM", "KRKTE", "KFMIOP", "KFMIRL", "KFZW", "KFZWOP",
        "KFVPDKSD", "WDKUGDN", "KFLDRL", "KFLDIMX", "KFPBRK", "KFURL", "KFPRG", "LDRXN"
    )

    override fun resolveSnapshotExtras(ctx: SnapshotResolutionContext): PlatformSnapshotMaps {
        val btsCandidates = ctx.mapList.filter { (d, m) ->
            !ctx.isCodewordOrSwitch(d) && !ctx.isAxisView(d) && m.zAxis.size >= 2 && (m.zAxis.firstOrNull()?.size ?: 0) >= 2 &&
                (d.tableName.startsWith("KFLBTS", ignoreCase = true) || d.tableDescription.startsWith("KFLBTS", ignoreCase = true))
        }
        val nonAfr = btsCandidates.filterNot { (d, m) ->
            d.tableName.contains("afr", ignoreCase = true) ||
                d.zAxis.unit.contains("afr", ignoreCase = true) ||
                (m.zAxis.flatMap { it.asList() }.filter { it.isFinite() }.maxOrNull() ?: 0.0) > 5.0
        }.ifEmpty { btsCandidates }
        val kflbts = nonAfr.firstOrNull()?.second ?: ctx.symbol("KFLBTS", require2d = true)
        val kfzw = KfzwPreferences.resolveIn(ctx.mapList)?.second
            ?: ctx.byProfile("KFZW")
            ?: ctx.name2d("KFZW", "IgCtl_agGDIout_GM_0_")
        return PlatformSnapshotMaps(kflbts = kflbts, kfzw = kfzw)
    }
}
