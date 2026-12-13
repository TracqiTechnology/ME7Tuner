package domain.model.logplotter

import data.parser.med17log.Med17LogParser
import java.util.Locale

/**
 * Functional tuning category for grouping logged & derived parameters in the Log Plotter
 * dropdown spinners and search autosuggest.
 */
enum class LogChannelCategory(val label: String, val shortLabel: String) {
    DYNO_AND_CALC("Dyno & Calculated", "Dyno/Calc"),
    BOOST_PRESSURE("Boost & Pressure", "Boost"),
    LOAD_AIRFLOW("Load & Airflow", "Load/Air"),
    FUELING_LAMBDA("Fueling & Lambda", "Fuel"),
    IGNITION_KNOCK("Ignition & Knock", "Ign/Knock"),
    TORQUE("Torque & Interventions", "Torque"),
    ENGINE_SPEED("Engine, RPM & Speed", "RPM/Speed"),
    THROTTLE_CAMS("Throttle, Pedal & Cams", "Throttle/Cam"),
    TEMPERATURES("Temperatures", "Temps"),
    FLAGS_DIAG("Flags, Voltage & Diag", "Flags/Diag"),
    OTHER("Other", "Other"),
}

/**
 * Lightweight descriptor for ANY plottable parameter (raw CSV column, derived engineering channel,
 * or Virtual Dyno curve) across one or more loaded [LogTable]s.
 */
data class PlotParameterDescriptor(
    val id: String,
    val name: String,
    val alias: String,
    val unit: String,
    val category: LogChannelCategory,
    val isDerived: Boolean = false,
    val isDynoChannel: Boolean = false,
) {
    val shortLabel: String
        get() = name

    val subtitle: String
        get() = if (alias.isNotBlank() && !alias.equals(name, ignoreCase = true)) alias else ""
}

/**
 * Configuration of a single chart pane in the unified Log Plotter (Left Y channels + Right Y channels).
 */
data class PlotPaneConfig(
    val paneId: Int,
    val leftChannelIds: List<String> = emptyList(),
    val rightChannelIds: List<String> = emptyList(),
) {
    val totalSelected: Int get() = leftChannelIds.size + rightChannelIds.size
}

/**
 * X-axis selection supporting both standard engineered axes and ANY arbitrary logged parameter
 * (e.g. plotting `mshfm_w` vs `uhfm_w`, or `pvdks_w` vs `ldtvm`).
 */
sealed interface PlotterXAxisSelection {
    data class Standard(val axis: PlotterXAxis) : PlotterXAxisSelection
    data class Channel(val channelId: String, val label: String, val unit: String) : PlotterXAxisSelection

    val displayLabel: String
        get() = when (this) {
            is Standard -> axis.label
            is Channel -> if (unit.isNotBlank()) "$label ($unit)" else label
        }

    val chartAxisName: String
        get() = when (this) {
            is Standard -> axis.label
            is Channel -> label
        }
}

/**
 * Builds the complete, categorized, searchable parameter catalog from any set of loaded [LogTable]s
 * (ME7Logger, MED17 DS1, Zeitronix, MxT Logger, or generic CSV) with ZERO truncation so every
 * logged column can be plotted on any pane and axis.
 */
object LogChannelCatalog {

    /** Virtual Dyno curves exposed as first-class selectable parameters in the Dyno & Calculated category. */
    fun virtualDynoDescriptors(units: PlotterUnits): List<PlotParameterDescriptor> {
        val isImp = units == PlotterUnits.IMPERIAL
        return listOf(
            PlotParameterDescriptor(
                id = if (isImp) DerivedChannelIds.DYNO_WHP else DerivedChannelIds.DYNO_WKW,
                name = "Wheel Power",
                alias = "Virtual Dyno road-load wheel power",
                unit = units.wheelPowerLabel,
                category = LogChannelCategory.DYNO_AND_CALC,
                isDerived = true,
                isDynoChannel = true,
            ),
            PlotParameterDescriptor(
                id = if (isImp) DerivedChannelIds.DYNO_WTQ_LBFT else DerivedChannelIds.DYNO_WTQ_NM,
                name = "Wheel Torque",
                alias = "Virtual Dyno road-load wheel torque",
                unit = units.torqueLabel,
                category = LogChannelCategory.DYNO_AND_CALC,
                isDerived = true,
                isDynoChannel = true,
            ),
            PlotParameterDescriptor(
                id = if (isImp) DerivedChannelIds.DYNO_CRANK_HP else DerivedChannelIds.DYNO_CRANK_KW,
                name = "Crank Power",
                alias = "Estimated flywheel power (drivetrain loss adjusted)",
                unit = units.crankPowerLabel,
                category = LogChannelCategory.DYNO_AND_CALC,
                isDerived = true,
                isDynoChannel = true,
            ),
            PlotParameterDescriptor(
                id = if (isImp) DerivedChannelIds.DYNO_CRANK_TQ_LBFT else DerivedChannelIds.DYNO_CRANK_TQ_NM,
                name = "Crank Torque",
                alias = "Estimated flywheel torque (drivetrain loss adjusted)",
                unit = units.torqueLabel,
                category = LogChannelCategory.DYNO_AND_CALC,
                isDerived = true,
                isDynoChannel = true,
            ),
            PlotParameterDescriptor(
                id = DerivedChannelIds.DYNO_ACCEL_G,
                name = "Longitudinal Accel",
                alias = "Virtual Dyno forward acceleration",
                unit = "g",
                category = LogChannelCategory.DYNO_AND_CALC,
                isDerived = true,
                isDynoChannel = true,
            ),
        )
    }

    /**
     * Collects EVERY unique parameter across [tables] (plus Virtual Dyno channels when [includeDyno]
     * is true) and classifies each one into its [LogChannelCategory].
     *
     * For derived unit-paired channels (psi vs mbar, °F vs °C, mph vs km/h), prioritizes the active
     * [units] system's variant cleanly without hiding any raw logged column.
     */
    fun buildCatalog(
        tables: List<LogTable>,
        units: PlotterUnits,
        includeDyno: Boolean = true,
    ): List<PlotParameterDescriptor> {
        val out = LinkedHashMap<String, PlotParameterDescriptor>()

        if (includeDyno && tables.isNotEmpty()) {
            for (d in virtualDynoDescriptors(units)) {
                out[d.id] = d
            }
        }

        // Canonical reverse lookup across all tables to assist classification
        val canonicalById = HashMap<String, CanonicalSignal>()
        val knockIds = HashSet<String>()
        for (t in tables) {
            for ((sig, chId) in t.canonicalMap) {
                canonicalById.putIfAbsent(chId, sig)
            }
            knockIds += t.knockChannelIds
        }

        // Derived channels first (cleanly grouped under Dyno & Calculated), then ALL raw logged columns
        val isImp = units == PlotterUnits.IMPERIAL
        val hiddenOppositeUnitDerived = if (isImp) {
            setOf(
                DerivedChannelIds.REL_BOOST_MBAR,
                DerivedChannelIds.REQ_BOOST_MBAR,
                DerivedChannelIds.BOOST_ERROR_MBAR,
                DerivedChannelIds.IAT_C,
                DerivedChannelIds.SPEED_KMH,
            )
        } else {
            setOf(
                DerivedChannelIds.REL_BOOST_PSI,
                DerivedChannelIds.REQ_BOOST_PSI,
                DerivedChannelIds.BOOST_ERROR_PSI,
                DerivedChannelIds.IAT_F,
                DerivedChannelIds.SPEED_MPH,
            )
        }

        for (t in tables) {
            for (ch in t.channels) {
                if (!ch.isDerived) continue
                if (ch.id in hiddenOppositeUnitDerived) continue
                if (ch.id in out) continue
                out[ch.id] = PlotParameterDescriptor(
                    id = ch.id,
                    name = ch.name,
                    alias = ch.alias,
                    unit = ch.unit,
                    category = LogChannelCategory.DYNO_AND_CALC,
                    isDerived = true,
                    isDynoChannel = false,
                )
            }
        }

        for (t in tables) {
            for (ch in t.channels) {
                if (ch.isDerived) continue
                if (ch.id in out) continue
                val cat = classify(
                    channel = ch,
                    canonicalSignal = canonicalById[ch.id],
                    isKnock = ch.id in knockIds,
                )
                out[ch.id] = PlotParameterDescriptor(
                    id = ch.id,
                    name = ch.name,
                    alias = ch.alias,
                    unit = ch.unit,
                    category = cat,
                    isDerived = false,
                    isDynoChannel = false,
                )
            }
        }

        return out.values.toList()
    }

    /** Classifies any raw or derived [LogChannel] into a functional [LogChannelCategory]. */
    fun classify(
        channel: LogChannel,
        canonicalSignal: CanonicalSignal? = null,
        isKnock: Boolean = false,
    ): LogChannelCategory {
        if (channel.isDerived) return LogChannelCategory.DYNO_AND_CALC
        if (isKnock) return LogChannelCategory.IGNITION_KNOCK

        when (canonicalSignal) {
            CanonicalSignal.ACT_MAP_MBAR, CanonicalSignal.REQ_MAP_MBAR,
            CanonicalSignal.BARO_MBAR, CanonicalSignal.WGDC_PCT -> return LogChannelCategory.BOOST_PRESSURE
            CanonicalSignal.ACT_LOAD_PCT, CanonicalSignal.REQ_LOAD_PCT,
            CanonicalSignal.MAF_GS, CanonicalSignal.MAF_V -> return LogChannelCategory.LOAD_AIRFLOW
            CanonicalSignal.ACT_LAMBDA, CanonicalSignal.REQ_LAMBDA,
            CanonicalSignal.STFT_FACTOR, CanonicalSignal.LTFT_FACTOR,
            CanonicalSignal.INJ_PULSE_MS, CanonicalSignal.RAIL_PRESSURE,
            CanonicalSignal.ETHANOL_PCT -> return LogChannelCategory.FUELING_LAMBDA
            CanonicalSignal.TIMING_DEG -> return LogChannelCategory.IGNITION_KNOCK
            CanonicalSignal.ECU_TORQUE_NM -> return LogChannelCategory.TORQUE
            CanonicalSignal.RPM, CanonicalSignal.SPEED_KMH, CanonicalSignal.GEAR -> return LogChannelCategory.ENGINE_SPEED
            CanonicalSignal.THROTTLE_PCT, CanonicalSignal.PEDAL_PCT -> return LogChannelCategory.THROTTLE_CAMS
            CanonicalSignal.IAT_C, CanonicalSignal.COOLANT_C,
            CanonicalSignal.EGT_C, CanonicalSignal.AMBIENT_TEMP_C -> return LogChannelCategory.TEMPERATURES
            null -> Unit
        }

        val raw = channel.name.trim().lowercase(Locale.ROOT)
        val sym = Med17LogParser.extractSignalName(channel.name).trim().lowercase(Locale.ROOT)
        val alias = channel.alias.trim().lowercase(Locale.ROOT)
        val unit = channel.unit.trim().lowercase(Locale.ROOT)
        val combined = "$raw $sym $alias"

        fun symStarts(vararg prefixes: String): Boolean =
            prefixes.any { raw.startsWith(it) || sym.startsWith(it) }

        fun anyContains(vararg words: String): Boolean =
            words.any { combined.contains(it) }

        // 1. Flags / Switches / Diagnostics / CAN / DTC / Battery Voltage
        if (raw.startsWith("b_") || sym.startsWith("b_") ||
            symStarts("flg_", "dfes_", "can_", "extcan", "canframe", "customresult", "mapswitch", "refuelled") ||
            anyContains("dtc", "mil", "brake light", "brake pedal", "clutch", "cruise", "battery", "voltage batt", "oil level", "oil pres", "brake pres") ||
            sym == "wub" || sym == "ubsq" || sym == "com_pbrk" || sym == "com_stcrctlpan" ||
            symStarts("oil_")
        ) {
            // Keep knock voltages (rkrn_w) under Ignition & Knock, throttle/pedal/MAF voltages under their groups
            if (!symStarts("rkrn", "udkp", "upwg", "uhfm", "usvk")) {
                return LogChannelCategory.FLAGS_DIAG
            }
        }

        // 2. Ignition, Knock & Misfire
        if (symStarts(
                "zw", "dzw", "dwkrz", "wkr", "rkrn", "fzabg", "detazw", "ign_", "ignadj",
                "blendignition", "wbhxxs", "wdho",
            ) ||
            anyContains("ignition", "knock", "misfire", "retard", "timing", "soi ", "eoi") ||
            unit.contains("kw") && (unit.contains("°") || unit.contains("grad") || unit.contains("deg"))
        ) {
            return LogChannelCategory.IGNITION_KNOCK
        }

        // 3. Torque & Interventions
        if (symStarts(
                "mifa", "migs", "misol", "miszul", "mrfa", "mibas", "mimax", "miist", "milsol",
                "mifal", "mizsol", "coets_", "pthlead_", "pthset_", "rngmod_", "tra_trq", "glbda_sttrq",
            ) ||
            anyContains("torque", "tq intvn", "tq req", "tq lim", "tq act", "tq tgt", "tq eng", "tq base", "mom ") ||
            unit == "nm"
        ) {
            return LogChannelCategory.TORQUE
        }

        // 4. Temperatures (check before Boost/Fuel so EGT, IAT, fuel temp, oil temp land cleanly in Temps)
        if (symStarts("tans", "tmot", "tabg", "taikr", "tavdk", "tavv", "toel", "tflvr", "tumg", "tumc", "gbx_toil") ||
            anyContains("temp", "egt", "coolant", "iat", "intake air", "ambient", "outside air") ||
            unit.contains("°c") || unit.contains("°f") || unit.contains("grad c") || unit.contains("deg c")
        ) {
            return LogChannelCategory.TEMPERATURES
        }

        // 5. Fueling, Lambda, Injectors, Fuel Pressure, Ethanol
        if (symStarts(
                "lam", "dlam", "fr_", "frm_", "fra_", "longft", "rka", "ora_", "rk_", "rkpfi",
                "ti_", "ti1", "te_", "timin", "frkate", "prroh", "prsoll", "prdiff", "prdr",
                "pbk", "flaf", "psp_rps", "dmkrhdev", "ethanol", "usvk", "injsys_", "blendfuel",
                "vtrip", "tfst", "coeom_idxinj",
            ) ||
            anyContains("lambda", "afr", "fuel", "inject", "stft", "ltft", "adaptation", "ethanol", "o2s", "hpf", "lpf", "rail", "tank level", "pfi", "gdi") ||
            unit == "ms" || unit == "afr" || unit == "lambda" || unit == "mpa" || unit == "g/min"
        ) {
            return LogChannelCategory.FUELING_LAMBDA
        }

        // 6. Boost, Pressure & Wastegate PID
        if (symStarts(
                "pvdk", "pvdg", "pvds", "pvdxs", "pvv_", "plsol", "ps_", "pssol", "psrg", "pus_", "pu_",
                "pbrint", "plfmsdk", "ldtv", "ldim", "ldit", "ldpt", "ldrd", "tvld", "fho", "vpssp", "vpvtp",
            ) ||
            anyContains("boost", "wastegate", "wgdc", "baro", "atmo", "pressure", "pres ", "ldr ", "compressor", "turbine", "altitude", "bypass valve") ||
            unit == "mbar" || unit == "hpa" || unit == "psi" || unit == "bar" || unit == "kpa"
        ) {
            return LogChannelCategory.BOOST_PRESSURE
        }

        // 7. Load & Airflow
        if (symStarts("rl", "frlmx", "mshfm", "msdk", "msabv", "uhfm", "fupsrl", "blendload") ||
            anyContains("load", "airflow", "air flow", "mass flow", "maf", "filling") ||
            unit == "g/s" || unit == "kg/h"
        ) {
            return LogChannelCategory.LOAD_AIRFLOW
        }

        // 8. Throttle, Pedal & Variable Cam Timing (NWS/VVT)
        if (symStarts("wdk", "wped", "udkp", "upwg", "wnw", "fwnw", "fnwu", "airsys_rabsthr") ||
            anyContains("throttle", "pedal", "camshaft", "cam timing", "vvt", "nws") ||
            unit == "dk" || unit == "%dk" || unit == "ped" || unit == "% ped"
        ) {
            return LogChannelCategory.THROTTLE_CAMS
        }

        // 9. Engine Speed, Vehicle Speed, Gear, Accel, Time
        if (symStarts("nmot", "nsol", "entryrpm", "newlaunch", "gang", "vfil", "vfzg", "vehv_", "slip", "com_alng", "com_atrnvrs", "time") ||
            anyContains("rpm", "engine speed", "vehicle speed", "whl spd", "whl slip", "gear", "launch", "accel", "timestamp", "lateral g") ||
            unit == "rpm" || unit == "1/min" || unit == "km/h" || unit == "mph" || unit == "gear" || unit == "m/s^2"
        ) {
            return LogChannelCategory.ENGINE_SPEED
        }

        return LogChannelCategory.OTHER
    }

    /**
     * Smart ranked search & autosuggest across ALL parameters in [catalog].
     * Matches symbol name, extracted MED17 signal token, human alias/description, unit, and category.
     * Supports multi-token queries (e.g. `"boost mbar"`, `"knock cyl"`, `"fuel trim"`).
     */
    fun search(
        catalog: List<PlotParameterDescriptor>,
        query: String,
        categoryFilter: LogChannelCategory? = null,
    ): List<PlotParameterDescriptor> {
        val base = if (categoryFilter != null) catalog.filter { it.category == categoryFilter } else catalog
        val trimmed = query.trim().lowercase(Locale.ROOT)
        if (trimmed.isEmpty()) return base

        val tokens = trimmed.split(Regex("\\s+")).filter { it.isNotEmpty() }
        val scored = ArrayList<Pair<Int, PlotParameterDescriptor>>(base.size)

        for (item in base) {
            val nameL = item.name.lowercase(Locale.ROOT)
            val symL = Med17LogParser.extractSignalName(item.name).lowercase(Locale.ROOT)
            val aliasL = item.alias.lowercase(Locale.ROOT)
            val unitL = item.unit.lowercase(Locale.ROOT)
            val catL = "${item.category.label} ${item.category.shortLabel}".lowercase(Locale.ROOT)
            val haystack = "$nameL $symL $aliasL $unitL $catL"

            if (!tokens.all { haystack.contains(it) }) continue

            val score = when {
                nameL == trimmed || symL == trimmed -> 1000
                nameL.startsWith(trimmed) || symL.startsWith(trimmed) -> 800
                aliasL.startsWith(trimmed) -> 650
                nameL.contains(trimmed) || symL.contains(trimmed) -> 500
                aliasL.contains(trimmed) -> 350
                catL.contains(trimmed) -> 200
                else -> 100
            } + (if (item.isDerived) 15 else 0)

            scored += score to item
        }

        scored.sortWith(compareByDescending<Pair<Int, PlotParameterDescriptor>> { it.first }.thenBy { it.second.name.lowercase(Locale.ROOT) })
        return scored.map { it.second }
    }

    /** Builds the default [PlotPaneConfig] list for a one-click [PlotterPreset] using real channel IDs. */
    fun presetPaneConfigs(
        preset: PlotterPreset,
        tables: List<LogTable>,
        units: PlotterUnits,
        showCrank: Boolean,
    ): List<PlotPaneConfig> {
        val isImp = units == PlotterUnits.IMPERIAL
        fun firstChannelId(resolver: (LogTable) -> String?): String? =
            tables.firstNotNullOfOrNull { resolver(it) }

        fun firstAvailable(vararg ids: String): String? =
            ids.firstOrNull { id -> tables.any { it.channel(id) != null } }

        return when (preset) {
            PlotterPreset.DYNO -> {
                val pwrId = when {
                    showCrank && isImp -> DerivedChannelIds.DYNO_CRANK_HP
                    showCrank && !isImp -> DerivedChannelIds.DYNO_CRANK_KW
                    !showCrank && isImp -> DerivedChannelIds.DYNO_WHP
                    else -> DerivedChannelIds.DYNO_WKW
                }
                val tqId = when {
                    showCrank && isImp -> DerivedChannelIds.DYNO_CRANK_TQ_LBFT
                    showCrank && !isImp -> DerivedChannelIds.DYNO_CRANK_TQ_NM
                    !showCrank && isImp -> DerivedChannelIds.DYNO_WTQ_LBFT
                    else -> DerivedChannelIds.DYNO_WTQ_NM
                }
                val boostId = firstAvailable(if (isImp) DerivedChannelIds.REL_BOOST_PSI else DerivedChannelIds.REL_BOOST_MBAR)
                val timId = firstChannelId { it.canonical(CanonicalSignal.TIMING_DEG)?.id }
                listOf(
                    PlotPaneConfig(
                        paneId = 0,
                        leftChannelIds = if (isImp) listOf(pwrId, tqId) else listOf(pwrId),
                        rightChannelIds = if (isImp) emptyList() else listOf(tqId),
                    ),
                    PlotPaneConfig(
                        paneId = 1,
                        leftChannelIds = listOfNotNull(boostId),
                        rightChannelIds = listOfNotNull(timId),
                    ),
                )
            }

            PlotterPreset.BOOST_SPOOL -> {
                val actBoost = firstAvailable(if (isImp) DerivedChannelIds.REL_BOOST_PSI else DerivedChannelIds.REL_BOOST_MBAR)
                val reqBoost = firstAvailable(if (isImp) DerivedChannelIds.REQ_BOOST_PSI else DerivedChannelIds.REQ_BOOST_MBAR)
                val wgdc = firstChannelId { it.canonical(CanonicalSignal.WGDC_PCT)?.id }
                val loadAct = firstChannelId { it.canonical(CanonicalSignal.ACT_LOAD_PCT)?.id }
                val loadReq = firstChannelId { it.canonical(CanonicalSignal.REQ_LOAD_PCT)?.id }
                listOf(
                    PlotPaneConfig(0, leftChannelIds = listOfNotNull(actBoost, reqBoost)),
                    PlotPaneConfig(1, leftChannelIds = listOfNotNull(wgdc), rightChannelIds = listOfNotNull(loadAct, loadReq)),
                )
            }

            PlotterPreset.FUELING_AFR -> {
                val afrAct = firstAvailable(DerivedChannelIds.AFR_ACTUAL)
                val afrReq = firstAvailable(DerivedChannelIds.AFR_REQUESTED)
                val stft = firstChannelId { it.canonical(CanonicalSignal.STFT_FACTOR)?.id }
                val ltft = firstChannelId { it.canonical(CanonicalSignal.LTFT_FACTOR)?.id }
                val aux = firstAvailable(DerivedChannelIds.IDC_PCT)
                    ?: firstChannelId { it.canonical(CanonicalSignal.MAF_GS)?.id }
                    ?: firstChannelId { it.canonical(CanonicalSignal.RAIL_PRESSURE)?.id }
                listOf(
                    PlotPaneConfig(0, leftChannelIds = listOfNotNull(afrAct, afrReq)),
                    PlotPaneConfig(1, leftChannelIds = listOfNotNull(stft, ltft), rightChannelIds = listOfNotNull(aux)),
                )
            }

            PlotterPreset.IGNITION_KNOCK -> {
                val tim = firstChannelId { it.canonical(CanonicalSignal.TIMING_DEG)?.id }
                val iat = firstAvailable(if (isImp) DerivedChannelIds.IAT_F else DerivedChannelIds.IAT_C)
                val knock = firstAvailable(DerivedChannelIds.MAX_KNOCK_DEG)
                listOf(
                    PlotPaneConfig(0, leftChannelIds = listOfNotNull(tim), rightChannelIds = listOfNotNull(iat)),
                    PlotPaneConfig(1, leftChannelIds = listOfNotNull(knock)),
                )
            }

            PlotterPreset.CUSTOM -> listOf(
                PlotPaneConfig(
                    paneId = 0,
                    leftChannelIds = listOfNotNull(firstAvailable(if (isImp) DerivedChannelIds.REL_BOOST_PSI else DerivedChannelIds.REL_BOOST_MBAR)),
                ),
                PlotPaneConfig(paneId = 1),
            )
        }
    }

    /**
     * Translates unit-paired derived & dyno channel IDs inside [panes] when the user switches
     * Imperial ↔ Metric or Wheel ↔ Crank so their active channel selections stay live!
     */
    fun adaptPaneIdsForDisplaySettings(
        panes: List<PlotPaneConfig>,
        units: PlotterUnits,
        showCrank: Boolean,
    ): List<PlotPaneConfig> {
        val isImp = units == PlotterUnits.IMPERIAL
        fun mapId(id: String): String = when (id) {
            DerivedChannelIds.DYNO_WHP, DerivedChannelIds.DYNO_WKW,
            DerivedChannelIds.DYNO_CRANK_HP, DerivedChannelIds.DYNO_CRANK_KW -> when {
                showCrank && isImp -> DerivedChannelIds.DYNO_CRANK_HP
                showCrank && !isImp -> DerivedChannelIds.DYNO_CRANK_KW
                !showCrank && isImp -> DerivedChannelIds.DYNO_WHP
                else -> DerivedChannelIds.DYNO_WKW
            }
            DerivedChannelIds.DYNO_WTQ_LBFT, DerivedChannelIds.DYNO_WTQ_NM,
            DerivedChannelIds.DYNO_CRANK_TQ_LBFT, DerivedChannelIds.DYNO_CRANK_TQ_NM -> when {
                showCrank && isImp -> DerivedChannelIds.DYNO_CRANK_TQ_LBFT
                showCrank && !isImp -> DerivedChannelIds.DYNO_CRANK_TQ_NM
                !showCrank && isImp -> DerivedChannelIds.DYNO_WTQ_LBFT
                else -> DerivedChannelIds.DYNO_WTQ_NM
            }
            DerivedChannelIds.REL_BOOST_PSI, DerivedChannelIds.REL_BOOST_MBAR ->
                if (isImp) DerivedChannelIds.REL_BOOST_PSI else DerivedChannelIds.REL_BOOST_MBAR
            DerivedChannelIds.REQ_BOOST_PSI, DerivedChannelIds.REQ_BOOST_MBAR ->
                if (isImp) DerivedChannelIds.REQ_BOOST_PSI else DerivedChannelIds.REQ_BOOST_MBAR
            DerivedChannelIds.BOOST_ERROR_PSI, DerivedChannelIds.BOOST_ERROR_MBAR ->
                if (isImp) DerivedChannelIds.BOOST_ERROR_PSI else DerivedChannelIds.BOOST_ERROR_MBAR
            DerivedChannelIds.IAT_F, DerivedChannelIds.IAT_C ->
                if (isImp) DerivedChannelIds.IAT_F else DerivedChannelIds.IAT_C
            DerivedChannelIds.SPEED_MPH, DerivedChannelIds.SPEED_KMH ->
                if (isImp) DerivedChannelIds.SPEED_MPH else DerivedChannelIds.SPEED_KMH
            else -> id
        }
        return panes.map { pane ->
            pane.copy(
                leftChannelIds = pane.leftChannelIds.map(::mapId).distinct(),
                rightChannelIds = pane.rightChannelIds.map(::mapId).distinct(),
            )
        }
    }
}
