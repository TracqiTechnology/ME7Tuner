package ecu.motronic

import data.preferences.kfldimx.KfldimxPreferences
import data.preferences.kfldiopu.KfldioPuPreferences
import data.preferences.kfldrl.KfldrlPreferences
import data.preferences.kfldrq0.Kfldrq0Preferences
import data.preferences.kfldrq1.Kfldrq1Preferences
import data.preferences.kfldrq2.Kfldrq2Preferences
import data.preferences.kfmiop.KfmiopPreferences
import data.preferences.kfmirl.KfmirlPreferences
import data.preferences.kfzw.KfzwPreferences
import data.preferences.kfzwop.KfzwopPreferences
import data.preferences.mlhfm.MlhfmPreferences
import ecu.api.EcuMapCatalog
import ecu.api.EcuMapCatalog.MapSlot
import ecu.api.EcuMapCatalog.PlatformSnapshotMaps
import ecu.api.EcuMapCatalog.SnapshotResolutionContext

/**
 * Authoritative map catalog & snapshot resolver for Bosch Motronic 3.8x–5.9x.
 */
object MotronicMapCatalog : EcuMapCatalog {

    override val setupSlots: List<MapSlot> = listOf(
        MapSlot("MLHFM", MlhfmPreferences),
        MapSlot("KFMIOP", KfmiopPreferences),
        MapSlot("KFMIRL", KfmirlPreferences),
        MapSlot("KFZWOP", KfzwopPreferences),
        MapSlot("KFZW", KfzwPreferences),
        MapSlot("KFLDRL", KfldrlPreferences),
        MapSlot("KFLDIMX", KfldimxPreferences),
        MapSlot("KFLDIOPU", KfldioPuPreferences),
        MapSlot("KFLDRQ0", Kfldrq0Preferences),
        MapSlot("KFLDRQ1", Kfldrq1Preferences),
        MapSlot("KFLDRQ2", Kfldrq2Preferences)
    )

    override val agentKeyMapNames: List<String> = listOf(
        "MLHFM", "KRKTE", "KFMIOP", "KFMIRL", "KFZW", "KFZWOP",
        "KFVPDKSD", "WDKUGDN", "KFLDRL", "KFLDIMX", "KFPBRK", "KFURL", "KFPRG", "LDRXN"
    )

    override fun resolveSnapshotExtras(ctx: SnapshotResolutionContext): PlatformSnapshotMaps {
        val kfzw = KfzwPreferences.resolveIn(ctx.mapList)?.second
            ?: ctx.byProfile("KFZW")
            ?: ctx.name2d("KFZW")
        return PlatformSnapshotMaps(kfzw = kfzw)
    }
}
