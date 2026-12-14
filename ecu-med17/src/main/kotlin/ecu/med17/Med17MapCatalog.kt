package ecu.med17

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
import data.preferences.krkte.KrkteGdiPreferences
import data.preferences.krkte.KrktePfiPreferences
import data.preferences.rkw.RkwPreferences
import data.preferences.tvub.TvubPfiPreferences
import domain.math.map.Map3d
import domain.model.fueltrim.FuelTrimAnalyzer
import ecu.api.EcuMapCatalog
import ecu.api.EcuMapCatalog.MapSlot
import ecu.api.EcuMapCatalog.PlatformSnapshotMaps
import ecu.api.EcuMapCatalog.SnapshotResolutionContext

/**
 * Authoritative map catalog & DS1 snapshot resolver for Bosch MED17.x.
 */
object Med17MapCatalog : EcuMapCatalog {

    override val setupSlots: List<MapSlot> = listOf(
        MapSlot("KRKATE (Port)", KrktePfiPreferences),
        MapSlot("KRKATE (Direct)", KrkteGdiPreferences),
        MapSlot("TVUB (Port)", TvubPfiPreferences),
        MapSlot("KFMIOP", KfmiopPreferences),
        MapSlot("KFMIRL", KfmirlPreferences),
        MapSlot("KFZWOP", KfzwopPreferences),
        MapSlot("KFZW", KfzwPreferences),
        MapSlot("KFLDRL", KfldrlPreferences),
        MapSlot("KFLDIMX", KfldimxPreferences),
        MapSlot("KFLDIOPU", KfldioPuPreferences),
        MapSlot("KFLDRQ0", Kfldrq0Preferences),
        MapSlot("KFLDRQ1", Kfldrq1Preferences),
        MapSlot("KFLDRQ2", Kfldrq2Preferences),
        MapSlot(
            title = "rk_w (Fuel Trim)",
            preference = RkwPreferences,
            recommendedPredicate = { def ->
                FuelTrimAnalyzer.isRkwTable(def.tableDescription) &&
                    FuelTrimAnalyzer.isMapSwitchTable(def.tableDescription)
            }
        )
    )

    override val agentKeyMapNames: List<String> = listOf(
        "KFMIOP", "KFMIRL", "KFZW", "KFZWOP", "PFI_SPLIT_WARM", "KRKTE", "KFLDRL", "KFLDIMX"
    )

    override fun resolveSnapshotExtras(ctx: SnapshotResolutionContext): PlatformSnapshotMaps {
        val sw = ctx.ds1MapSwitchLabel
        val klmdmxnmot = ctx.symbol("KLMDMXNMOT")
        val kfmdrlmxnmot = ctx.symbol("KFMDRLMXNMOT", "KFMDMAXNMOTS", require2d = true)
        val kfrlxtsrn = ctx.symbol("KFRLXTSRN", require2d = true, preferNameContains = sw)
        val kfvntuxs = ctx.symbol("KFVNTUXS", require2d = true, preferNameContains = sw)
        val kfvvtvatu = ctx.symbol("KFVVTVATU", require2d = true, preferNameContains = sw)
        val pvdsrxabs = ctx.scalar(ctx.symbol("PVDSRXABS", requireScalar = true))
        val mdnorm = ctx.scalar(ctx.symbol("MDNORM", requireScalar = true))
        val ds1BoostTarget = ctx.symbol("DS1_BoostTarget", "BstCtl_pTgt", preferNameContains = sw)
        val imxAmbOffset = ctx.symbol("BstCtl_rIntglLimAmbT_M", require2d = true)
        val pfiSplitWarm = ctx.byProfile("PFI_SPLIT_WARM")
            ?: ctx.name2d("InjSys_facPrtnPfiGdiHomNrmWrm_GM", "PFI share normal op HOM warm")
        val rkw = if (sw != "Gasoline 0") {
            ctx.symbol("InjSys_RelMCorHom1_MAP", require2d = true, preferNameContains = sw)
                ?: RkwPreferences.resolveIn(ctx.mapList)?.second
                ?: ctx.byProfile("RKW")
                ?: ctx.name2d("InjSys_RelMCorHom1_MAP", "RKW")
        } else {
            RkwPreferences.resolveIn(ctx.mapList)?.second
                ?: ctx.byProfile("RKW")
                ?: ctx.name2d("InjSys_RelMCorHom1_MAP", "RKW")
        }
        val kflbts = resolveMed17Kflbts(ctx, sw)
        val kfzw = if (sw != "Gasoline 0") {
            ctx.mapList.firstOrNull { (d, m) ->
                m.zAxis.size >= 2 && (m.zAxis.firstOrNull()?.size ?: 0) >= 2 &&
                    d.tableDescription.contains("IgCtl_agGDIout_GM", ignoreCase = true) &&
                    d.tableName.contains(sw, ignoreCase = true)
            }?.second
                ?: KfzwPreferences.resolveIn(ctx.mapList)?.second
                ?: ctx.byProfile("KFZW")
                ?: ctx.name2d("KFZW", "IgCtl_agGDIout_GM_0_")
        } else {
            KfzwPreferences.resolveIn(ctx.mapList)?.second
                ?: ctx.byProfile("KFZW")
                ?: ctx.name2d("KFZW", "IgCtl_agGDIout_GM_0_")
        }

        return PlatformSnapshotMaps(
            klmdmxnmot = klmdmxnmot,
            kfmdrlmxnmot = kfmdrlmxnmot,
            kfrlxtsrn = kfrlxtsrn,
            kfvntuxs = kfvntuxs,
            kfvvtvatu = kfvvtvatu,
            pvdsrxabs = pvdsrxabs,
            mdnorm = mdnorm,
            ds1BoostTarget = ds1BoostTarget,
            imxAmbOffset = imxAmbOffset,
            pfiSplitWarm = pfiSplitWarm,
            rkw = rkw,
            kflbts = kflbts,
            kfzw = kfzw
        )
    }

    private fun resolveMed17Kflbts(ctx: SnapshotResolutionContext, switchLabel: String): Map3d? {
        val btsCandidates = ctx.mapList.filter { (d, m) ->
            !ctx.isCodewordOrSwitch(d) && !ctx.isAxisView(d) && m.zAxis.size >= 2 && (m.zAxis.firstOrNull()?.size ?: 0) >= 2 &&
                (d.tableName.startsWith("KFLBTS", ignoreCase = true) || d.tableDescription.startsWith("KFLBTS", ignoreCase = true))
        }
        val switchFiltered = btsCandidates.filter { (d, _) ->
            d.tableName.contains(switchLabel, ignoreCase = true)
        }.ifEmpty { btsCandidates }
        val nonAfr = switchFiltered.filterNot { (d, m) ->
            d.tableName.contains("afr", ignoreCase = true) ||
                d.zAxis.unit.contains("afr", ignoreCase = true) ||
                (m.zAxis.flatMap { it.asList() }.filter { it.isFinite() }.maxOrNull() ?: 0.0) > 5.0
        }.ifEmpty { switchFiltered }
        return nonAfr.firstOrNull()?.second ?: ctx.symbol(
            "KFLBTS",
            require2d = true,
            preferNameContains = switchLabel
        )
    }
}
