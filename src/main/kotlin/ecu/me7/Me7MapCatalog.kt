package ecu.me7

import data.preferences.kffwtbr.KffwtbrPreferences
import data.preferences.kfldimx.KfldimxPreferences
import data.preferences.kfldiopu.KfldioPuPreferences
import data.preferences.kfldrl.KfldrlPreferences
import data.preferences.kfldrq0.Kfldrq0Preferences
import data.preferences.kfldrq1.Kfldrq1Preferences
import data.preferences.kfldrq2.Kfldrq2Preferences
import data.preferences.kfmiop.KfmiopPreferences
import data.preferences.kfmirl.KfmirlPreferences
import data.preferences.kfpbrk.KfpbrkPreferences
import data.preferences.kfpbrknw.KfpbrknwPreferences
import data.preferences.kfprg.KfprgPreferences
import data.preferences.kfvpdksd.KfvpdksdPreferences
import data.preferences.kfwdkmsn.KfwdkmsnPreferences
import data.preferences.kfzw.KfzwPreferences
import data.preferences.kfzwop.KfzwopPreferences
import data.preferences.krkte.KrktePreferences
import data.preferences.mlhfm.MlhfmPreferences
import data.preferences.wdkugdn.WdkugdnPreferences
import domain.math.map.Map3d
import domain.model.me7.Hack5120Mode
import domain.model.me7.Me7ProtectionMaps
import ecu.api.EcuMapCatalog
import ecu.api.EcuMapCatalog.MapSlot
import ecu.api.EcuMapCatalog.PlatformSnapshotMaps
import ecu.api.EcuMapCatalog.SnapshotResolutionContext

/**
 * Authoritative map catalog & snapshot resolver for Bosch ME7.x.
 */
object Me7MapCatalog : EcuMapCatalog {

    override val setupSlots: List<MapSlot> = listOf(
        MapSlot("KRKTE", KrktePreferences),
        MapSlot("MLHFM", MlhfmPreferences),
        MapSlot("KFMIOP", KfmiopPreferences),
        MapSlot("KFMIRL", KfmirlPreferences),
        MapSlot("KFZWOP", KfzwopPreferences),
        MapSlot("KFZW", KfzwPreferences),
        MapSlot("KFVPDKSD", KfvpdksdPreferences),
        MapSlot("WDKUGDN", WdkugdnPreferences),
        MapSlot("KFWDKMSN", KfwdkmsnPreferences),
        MapSlot("KFLDRL", KfldrlPreferences),
        MapSlot("KFLDIMX", KfldimxPreferences),
        MapSlot("KFPBRK", KfpbrkPreferences),
        MapSlot("KFPBRKNW", KfpbrknwPreferences),
        MapSlot("KFPRG", KfprgPreferences),
        MapSlot("KFLDIOPU", KfldioPuPreferences),
        MapSlot("KFFWTBR", KffwtbrPreferences),
        MapSlot("KFLDRQ0", Kfldrq0Preferences),
        MapSlot("KFLDRQ1", Kfldrq1Preferences),
        MapSlot("KFLDRQ2", Kfldrq2Preferences)
    )

    override val agentKeyMapNames: List<String> = listOf(
        "MLHFM", "KRKTE", "KFMIOP", "KFMIRL", "KFZW", "KFZWOP",
        "KFVPDKSD", "WDKUGDN", "KFLDRL", "KFLDIMX", "KFPBRK", "KFURL", "KFPRG", "LDRXN"
    )

    override fun resolveSnapshotExtras(ctx: SnapshotResolutionContext): PlatformSnapshotMaps {
        fun resolvePid1d(spec: Me7ProtectionMaps.Me7MapSpec, key: String): Map3d? {
            val pair = if (ctx.effectiveHack5120) {
                Me7ProtectionMaps.resolve(ctx.mapList, spec, hack5120 = true)
            } else null
            val m = pair?.second ?: ctx.byProfile(key) ?: ctx.name2d(key) ?: return null
            if (!ctx.effectiveHack5120) return m
            val zSlope = Hack5120Mode.linearSlope(pair?.first?.zAxis)
            return if (zSlope != null && zSlope > 0.035) ctx.scaleZ(m, 0.5) else m
        }

        val kftarx = ctx.symbol("KFTARX", require2d = true)
        val ldrq0dy = resolvePid1d(Me7ProtectionMaps.Me7MapSpec.LDRQ0DY, "LDRQ0DY") ?: ctx.symbol("LDRQ0DY")
        val ldrq1dy = resolvePid1d(Me7ProtectionMaps.Me7MapSpec.LDRQ1DY, "LDRQ1DY") ?: ctx.symbol("LDRQ1DY")
        val ldrq1st = resolvePid1d(Me7ProtectionMaps.Me7MapSpec.LDRQ1ST, "LDRQ1ST") ?: ctx.symbol("LDRQ1ST")
        val ldrq0s = run {
            val resolved0s = if (ctx.effectiveHack5120) {
                Me7ProtectionMaps.resolve(ctx.mapList, Me7ProtectionMaps.Me7MapSpec.LDRQ0S, hack5120 = true)
            } else null
            val raw0s = ctx.scalar(resolved0s?.second ?: ctx.symbol("LDRQ0S", requireScalar = true))
            val zSlope = Hack5120Mode.linearSlope(resolved0s?.first?.zAxis)
            if (ctx.effectiveHack5120 && raw0s != null && zSlope != null && zSlope > 0.035) raw0s * 0.5 else raw0s
        }
        val kflbts = resolveNonAfrKflbts(ctx, preferSwitchLabel = null)
        val tabgbts = ctx.scalar(ctx.symbol("TABGBTS", requireScalar = true))
        val kfzw = KfzwPreferences.resolveIn(ctx.mapList)?.second
            ?: ctx.byProfile("KFZW")
            ?: ctx.name2d("KFZW", "IgCtl_agGDIout_GM_0_")

        return PlatformSnapshotMaps(
            kftarx = kftarx,
            ldrq0dy = ldrq0dy,
            ldrq1dy = ldrq1dy,
            ldrq1st = ldrq1st,
            ldrq0s = ldrq0s,
            kflbts = kflbts,
            tabgbts = tabgbts,
            kfzw = kfzw
        )
    }

    internal fun resolveNonAfrKflbts(ctx: SnapshotResolutionContext, preferSwitchLabel: String?): Map3d? {
        val btsCandidates = ctx.mapList.filter { (d, m) ->
            !ctx.isCodewordOrSwitch(d) && !ctx.isAxisView(d) && m.zAxis.size >= 2 && (m.zAxis.firstOrNull()?.size ?: 0) >= 2 &&
                (d.tableName.startsWith("KFLBTS", ignoreCase = true) || d.tableDescription.startsWith("KFLBTS", ignoreCase = true))
        }
        val switchFiltered = if (preferSwitchLabel != null) {
            btsCandidates.filter { (d, _) -> d.tableName.contains(preferSwitchLabel, ignoreCase = true) }.ifEmpty { btsCandidates }
        } else btsCandidates
        val nonAfr = switchFiltered.filterNot { (d, m) ->
            d.tableName.contains("afr", ignoreCase = true) ||
                d.zAxis.unit.contains("afr", ignoreCase = true) ||
                (m.zAxis.flatMap { it.asList() }.filter { it.isFinite() }.maxOrNull() ?: 0.0) > 5.0
        }.ifEmpty { switchFiltered }
        return nonAfr.firstOrNull()?.second ?: ctx.symbol(
            "KFLBTS",
            require2d = true,
            preferNameContains = preferSwitchLabel
        )
    }
}
