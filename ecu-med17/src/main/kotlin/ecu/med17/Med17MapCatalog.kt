package ecu.med17

import domain.math.map.Map3d
import domain.model.fueltrim.FuelTrimAnalyzer
import domain.port.CalibrationMapSlot
import ecu.api.EcuMapCatalog
import ecu.api.EcuMapCatalog.MapSlot
import ecu.api.EcuMapCatalog.PlatformSnapshotMaps
import ecu.api.EcuMapCatalog.SnapshotResolutionContext
import ecu.api.MapWriteTargetPolicy.CalibrationMapFamily
import ecu.api.MapWriteTargetPolicy.SwitchCatalog

/**
 * Authoritative map catalog & DS1 snapshot resolver for Bosch MED17.x.
 */
object Med17MapCatalog : EcuMapCatalog {

    private val DS1_SWITCH_REGEX = Regex("""^(Gasoline|Ethanol)\s+(\d+)$""", RegexOption.IGNORE_CASE)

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

        val pfiSplitWarm = resolveDs1SwitchedMap(CalibrationMapFamily.PFI_SHARE_WARM, ctx, sw)
            ?: ctx.byProfile("PFI_SPLIT_WARM")
            ?: ctx.name2d("InjSys_facPrtnPfiGdiHomNrmWrm_GM", "PFI share normal op HOM warm")
        val rkw = resolveDs1SwitchedMap(CalibrationMapFamily.RKW_TRIM, ctx, sw)
            ?: ctx.bySlot(CalibrationMapSlot.RKW)?.second
            ?: ctx.byProfile("RKW")
            ?: ctx.name2d("InjSys_RelMCorHom1_MAP", "RKW")
        val kflbts = resolveMed17Kflbts(ctx, sw)
        val kfzw = resolveDs1SwitchedMap(CalibrationMapFamily.KFZW_MAIN, ctx, sw)
            ?: ctx.bySlot(CalibrationMapSlot.KFZW)?.second
            ?: ctx.byProfile("KFZW")
            ?: ctx.name2d("KFZW", "IgCtl_agGDIout_GM_0_", "IgCtl_agGDIPFIOut_GM_0_")
        val isDefaultGas0 = sw.trim().equals("Gasoline 0", ignoreCase = true)
        fun isNativeUnswitched(def: data.parser.xdf.TableDefinition): Boolean =
            !def.tableName.contains("Gasoline", ignoreCase = true) &&
                !def.tableName.contains("Ethanol", ignoreCase = true) &&
                !def.tableDescription.contains("Gasoline", ignoreCase = true) &&
                !def.tableDescription.contains("Ethanol", ignoreCase = true)
        val slotKrktePfi = if (isDefaultGas0 && isSwitchBankUniform(CalibrationMapFamily.KRKATE_PFI, ctx)) {
            ctx.bySlot(CalibrationMapSlot.KRKTE_PFI)
                ?.takeIf { (def, _) -> isNativeUnswitched(def) }
                ?.let { (_, m) -> ctx.scalar(m) }
        } else null
        val slotKrkteGdi = if (isDefaultGas0 && isSwitchBankUniform(CalibrationMapFamily.KRKATE_GDI, ctx)) {
            ctx.bySlot(CalibrationMapSlot.KRKTE_GDI)
                ?.takeIf { (def, _) -> isNativeUnswitched(def) }
                ?.let { (_, m) -> ctx.scalar(m) }
        } else null
        val krktePfi = ctx.scalar(
            resolveDs1SwitchedMap(CalibrationMapFamily.KRKATE_PFI, ctx, sw)
                ?: ctx.bySlot(CalibrationMapSlot.KRKTE_PFI)?.second
                ?: ctx.byProfile("KRKTE_PFI")
                ?: ctx.symbol("KRKATEPFI", requireScalar = true, preferNameContains = sw)
        )
        val krkteGdi = ctx.scalar(
            resolveDs1SwitchedMap(CalibrationMapFamily.KRKATE_GDI, ctx, sw)
                ?: ctx.bySlot(CalibrationMapSlot.KRKTE_GDI)?.second
                ?: ctx.byProfile("KRKTE_GDI")
                ?: ctx.symbol("KRKATE", requireScalar = true, preferNameContains = sw)
        )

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
            kfzw = kfzw,
            krkte = krkteGdi ?: krktePfi,
            krktePfi = krktePfi,
            krkteGdi = krkteGdi,
            slotKrktePfi = slotKrktePfi,
            slotKrkteGdi = slotKrkteGdi
        )
    }

    /**
     * Resolves the active DS1 map-switch table/scalar for [family] matching [switchLabel]
     * (e.g. `"Gasoline 0"`, `"Ethanol 2"`) using the single authoritative [Ds1MapWriteTargetPolicy]
     * discovery catalog across both DAZA (`404A/E/G/J`) and DNWA (`404H/L`) XDFs.
     */
    private fun resolveDs1SwitchedMap(
        family: CalibrationMapFamily,
        ctx: SnapshotResolutionContext,
        switchLabel: String
    ): Map3d? {
        val catalog = Ds1MapWriteTargetPolicy.discoverTargets(family, ctx.mapList)
        if (!catalog.hasSwitchSlots) return null
        return resolveFromCatalog(family, catalog, switchLabel)
    }

    /**
     * Returns `true` when [family] has no DS1 switch slots or every discovered Gasoline/Ethanol
     * switch slot holds the exact same scalar value (as on stock BINs where DS1 flex-fuel /
     * multi-map slots have not been diverged). When any Gasoline/Ethanol slot diverges, DS1
     * switch slots are actively tuned and unused native scalars must never override them.
     */
    private fun isSwitchBankUniform(
        family: CalibrationMapFamily,
        ctx: SnapshotResolutionContext
    ): Boolean {
        val catalog = Ds1MapWriteTargetPolicy.discoverTargets(family, ctx.mapList)
        if (!catalog.hasSwitchSlots) return true
        val values = (catalog.gasolineSlots + catalog.ethanolSlots)
            .mapNotNull { ctx.scalar(it.map) }
        if (values.size <= 1) return true
        val first = values.first()
        return values.all { kotlin.math.abs(it - first) < 1e-6 }
    }

    private fun resolveFromCatalog(
        family: CalibrationMapFamily,
        catalog: SwitchCatalog,
        switchLabel: String
    ): Map3d? {
        val match = DS1_SWITCH_REGEX.matchEntire(switchLabel.trim())
        val isEthanol = match?.groupValues?.get(1)?.equals("Ethanol", ignoreCase = true)
            ?: switchLabel.contains("ethanol", ignoreCase = true)
        val idx = match?.groupValues?.get(2)?.toIntOrNull() ?: 0
        val slots = if (isEthanol) catalog.ethanolSlots else catalog.gasolineSlots
        val matchingIdx = slots.filter { it.mapSwitchIndex == idx }
        if (matchingIdx.isEmpty()) return null
        if (family == CalibrationMapFamily.RKW_TRIM) {
            matchingIdx.firstOrNull { it.variantLabel.equals("HO1", ignoreCase = true) }
                ?.let { return it.map }
        }
        return matchingIdx.first().map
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
