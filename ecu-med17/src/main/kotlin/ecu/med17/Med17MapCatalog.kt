package ecu.med17

import domain.math.map.Map3d
import domain.model.fueltrim.FuelTrimAnalyzer
import domain.port.CalibrationMapSlot
import ecu.api.EcuMapCatalog
import ecu.api.EcuMapCatalog.MapSlot
import ecu.api.EcuMapCatalog.PlatformSnapshotMaps
import ecu.api.EcuMapCatalog.SnapshotResolutionContext

/**
 * Authoritative map catalog & DS1 snapshot resolver for Bosch MED17.x.
 */
object Med17MapCatalog : EcuMapCatalog {

    override val setupSlots: List<MapSlot> = listOf(
        MapSlot("KRKATE (Port)", CalibrationMapSlot.KRKTE_PFI),
        MapSlot("KRKATE (Direct)", CalibrationMapSlot.KRKTE_GDI),
        MapSlot("TVUB (Port)", CalibrationMapSlot.TVUB_PFI),
        MapSlot("KFMIOP", CalibrationMapSlot.KFMIOP),
        MapSlot("KFMIRL", CalibrationMapSlot.KFMIRL),
        MapSlot("KFZWOP", CalibrationMapSlot.KFZWOP),
        MapSlot("KFZW", CalibrationMapSlot.KFZW),
        MapSlot("KFLDRL", CalibrationMapSlot.KFLDRL),
        MapSlot("KFLDIMX", CalibrationMapSlot.KFLDIMX),
        MapSlot("KFLDIOPU", CalibrationMapSlot.KFLDIOPU),
        MapSlot("KFLDRQ0", CalibrationMapSlot.KFLDRQ0),
        MapSlot("KFLDRQ1", CalibrationMapSlot.KFLDRQ1),
        MapSlot("KFLDRQ2", CalibrationMapSlot.KFLDRQ2),
        MapSlot(
            title = "rk_w (Fuel Trim)",
            slot = CalibrationMapSlot.RKW,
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
                ?: ctx.bySlot(CalibrationMapSlot.RKW)?.second
                ?: ctx.byProfile("RKW")
                ?: ctx.name2d("InjSys_RelMCorHom1_MAP", "RKW")
        } else {
            ctx.bySlot(CalibrationMapSlot.RKW)?.second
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
                ?: ctx.bySlot(CalibrationMapSlot.KFZW)?.second
                ?: ctx.byProfile("KFZW")
                ?: ctx.name2d("KFZW", "IgCtl_agGDIout_GM_0_")
        } else {
            ctx.bySlot(CalibrationMapSlot.KFZW)?.second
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
