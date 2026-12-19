package domain.model.logplotter

import data.parser.med17log.Med17LogParser
import java.util.Locale
import kotlin.math.abs

/**
 * Functional tuning category for grouping logged & derived parameters in the Log Plotter
 * two-column channel picker and the command-bar channel dropdown.
 */
enum class LogChannelCategory(val label: String, val shortLabel: String) {
    DYNO_AND_CALC("Dyno & calculated", "Dyno/Calc"),
    BOOST_PRESSURE("Boost & pressure", "Boost"),
    LOAD_AIRFLOW("Load & airflow", "Load/Air"),
    FUELING_LAMBDA("Fueling & lambda", "Fuel"),
    IGNITION_KNOCK("Ignition & knock", "Ign/Knock"),
    TORQUE("Torque & interventions", "Torque"),
    ENGINE_SPEED("Engine, RPM & speed", "RPM/Speed"),
    THROTTLE_CAMS("Throttle, pedal & cams", "Throttle/Cam"),
    TEMPERATURES("Temperatures", "Temps"),
    FLAGS_DIAG("Flags, voltage & diag", "Flags/Diag"),
    OTHER("Other", "Other"),
}

/**
 * Descriptor for ANY plottable parameter (raw CSV column, derived engineering channel, or
 * Virtual Dyno curve) across loaded [LogTable]s, including optional cylinder/bank [family] grouping.
 */
data class PlotParameterDescriptor(
    val id: String,
    val name: String,
    val alias: String,
    val unit: String,
    val category: LogChannelCategory,
    val isDerived: Boolean = false,
    val isDynoChannel: Boolean = false,
    val family: String? = null,
    val familyAlias: String? = null,
    val decimals: Int = 1,
) {
    val shortLabel: String get() = name
    val subtitle: String
        get() = if (alias.isNotBlank() && !alias.equals(name, ignoreCase = true)) alias else ""
}

/** Configuration of a single synchronized chart pane (Left Y channels + Right Y channels). */
data class PlotPaneConfig(
    val paneId: Int,
    val leftChannelIds: List<String> = emptyList(),
    val rightChannelIds: List<String> = emptyList(),
) {
    val totalSelected: Int get() = leftChannelIds.size + rightChannelIds.size
}

/**
 * Collapsed legend key on a pane header: either a single channel or a ≥3-member indexed family
 * (e.g. `dwkrz_1–6` or `rkrn_w_1–6`).
 */
data class PaneLegendKey(
    val keyId: String,
    val family: String?,
    val label: String,
    val tooltip: String,
    val unit: String,
    val channelIds: List<String>,
    val decimals: Int,
)

/** Destination chosen by [LogChannelCatalog.autoTargetAxis] or the search "Add to" matrix. */
sealed interface ChannelTargetAxis {
    data object Auto : ChannelTargetAxis
    data class PaneAxis(val paneIndex: Int, val useRightAxis: Boolean) : ChannelTargetAxis
    data object NewPane : ChannelTargetAxis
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
 * Ranked search hit carrying character match offsets so the UI can highlight the exact matched
 * substring inside the symbol or alias.
 */
data class RankedChannelMatch(
    val descriptor: PlotParameterDescriptor,
    val score: Int,
    val symbolMatchStart: Int,
    val aliasMatchStart: Int,
    val matchLength: Int,
)

/**
 * Builds the complete, categorized, family-grouped, searchable parameter catalog from loaded
 * [LogTable]s (ME7Logger, MED17 DS1, Zeitronix, MxT Logger, or generic CSV) with ZERO truncation.
 */
object LogChannelCatalog {

    private val FAMILY_SUFFIX_REGEX = Regex("""^(.+?)[_\s]+#?(\d+)$""")

    /** Virtual Dyno curves exposed as first-class selectable parameters in `Dyno & calculated`. */
    fun virtualDynoDescriptors(units: PlotterUnits): List<PlotParameterDescriptor> {
        val isImp = units == PlotterUnits.IMPERIAL
        return listOf(
            PlotParameterDescriptor(
                id = if (isImp) DerivedChannelIds.DYNO_WHP else DerivedChannelIds.DYNO_WKW,
                name = "Wheel power",
                alias = "Virtual dyno, at the wheels",
                unit = units.wheelPowerLabel.lowercase(Locale.ROOT),
                category = LogChannelCategory.DYNO_AND_CALC,
                isDerived = true,
                isDynoChannel = true,
                decimals = 1,
            ),
            PlotParameterDescriptor(
                id = if (isImp) DerivedChannelIds.DYNO_WTQ_LBFT else DerivedChannelIds.DYNO_WTQ_NM,
                name = "Wheel torque",
                alias = "Virtual dyno, at the wheels",
                unit = units.torqueLabel,
                category = LogChannelCategory.DYNO_AND_CALC,
                isDerived = true,
                isDynoChannel = true,
                decimals = 1,
            ),
            PlotParameterDescriptor(
                id = if (isImp) DerivedChannelIds.DYNO_CRANK_HP else DerivedChannelIds.DYNO_CRANK_KW,
                name = "Crank power",
                alias = "Wheel power with drivetrain loss added back",
                unit = units.crankPowerLabel.lowercase(Locale.ROOT),
                category = LogChannelCategory.DYNO_AND_CALC,
                isDerived = true,
                isDynoChannel = true,
                decimals = 1,
            ),
            PlotParameterDescriptor(
                id = if (isImp) DerivedChannelIds.DYNO_CRANK_TQ_LBFT else DerivedChannelIds.DYNO_CRANK_TQ_NM,
                name = "Crank torque",
                alias = "Wheel torque with drivetrain loss added back",
                unit = units.torqueLabel,
                category = LogChannelCategory.DYNO_AND_CALC,
                isDerived = true,
                isDynoChannel = true,
                decimals = 1,
            ),
            PlotParameterDescriptor(
                id = DerivedChannelIds.DYNO_ACCEL_G,
                name = "Acceleration",
                alias = "From speed over time",
                unit = "g",
                category = LogChannelCategory.DYNO_AND_CALC,
                isDerived = true,
                isDynoChannel = true,
                decimals = 2,
            ),
        )
    }

    /**
     * Collects EVERY unique parameter across [tables] (plus Virtual Dyno channels when [includeDyno]
     * is true), classifies each into its [LogChannelCategory], and tags indexed cylinder/bank
     * families (≥3 siblings sharing a base prefix such as `dwkrz_1..6`, `rkrn_w_1..6`, `wkrdya_1..4`).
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

        val canonicalById = HashMap<String, CanonicalSignal>()
        val knockIds = HashSet<String>()
        for (t in tables) {
            for ((sig, chId) in t.canonicalMap) {
                canonicalById.putIfAbsent(chId, sig)
            }
            knockIds += t.knockChannelIds
        }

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

        // 1. Derived engineering channels
        for (t in tables) {
            for (ch in t.channels) {
                if (!ch.isDerived || ch.id in hiddenOppositeUnitDerived || ch.id in out) continue
                out[ch.id] = PlotParameterDescriptor(
                    id = ch.id,
                    name = ch.name,
                    alias = ch.alias,
                    unit = ch.unit,
                    category = LogChannelCategory.DYNO_AND_CALC,
                    isDerived = true,
                    isDynoChannel = false,
                    decimals = inferDecimals(ch.unit, ch.name),
                )
            }
        }

        // 2. ALL raw logged columns (zero truncation!)
        val rawCandidates = mutableListOf<PlotParameterDescriptor>()
        val seenRaw = HashSet<String>()
        for (t in tables) {
            for (ch in t.channels) {
                if (ch.isDerived || ch.id in out || !seenRaw.add(ch.id)) continue
                val cat = classify(
                    channel = ch,
                    canonicalSignal = canonicalById[ch.id],
                    isKnock = ch.id in knockIds,
                )
                rawCandidates += PlotParameterDescriptor(
                    id = ch.id,
                    name = ch.name,
                    alias = ch.alias,
                    unit = ch.unit,
                    category = cat,
                    isDerived = false,
                    isDynoChannel = false,
                    decimals = inferDecimals(ch.unit, ch.name),
                )
            }
        }

        // Detect indexed cylinder / bank families (>= 3 members with identical base prefix + category)
        val familyBuckets = HashMap<Pair<String, LogChannelCategory>, MutableList<PlotParameterDescriptor>>()
        for (d in rawCandidates) {
            val base = extractFamilyBase(d.name) ?: continue
            familyBuckets.getOrPut(base to d.category) { mutableListOf() }.add(d)
        }
        val validFamilies = familyBuckets.filterValues { it.size >= 3 }

        for (d in rawCandidates) {
            val base = extractFamilyBase(d.name)
            val famMembers = if (base != null) validFamilies[base to d.category] else null
            val enriched = if (base != null && famMembers != null) {
                d.copy(
                    family = base,
                    familyAlias = buildFamilyAlias(base, famMembers),
                )
            } else d
            out[enriched.id] = enriched
        }

        return out.values.toList()
    }

    private fun extractFamilyBase(name: String): String? {
        val sym = Med17LogParser.extractSignalName(name).trim()
        val m = FAMILY_SUFFIX_REGEX.matchEntire(sym) ?: return null
        val prefix = m.groupValues[1].trim()
        val idx = m.groupValues[2].toIntOrNull() ?: return null
        if (prefix.length < 3 || idx !in 0..16) return null
        // Avoid grouping sensor pairs like udkp1/2 or upwg1/2 (those only have 2 members anyway; >=3 gate protects too)
        return prefix
    }

    private fun buildFamilyAlias(base: String, members: List<PlotParameterDescriptor>): String {
        val count = members.size
        val low = base.lowercase(Locale.ROOT)
        return when {
            low.startsWith("dwkrz") || low == "wkrv" || low == "kr" -> "Ignition retard, $count cylinders"
            low.startsWith("rkrn") -> "Knock voltage, $count cylinders"
            low.startsWith("wkrdya") -> "Adapted knock angle, $count dynamic ranges"
            low.startsWith("fzabg") -> "Misfire count, $count cylinders"
            low.startsWith("zwcalcar") -> "Ignition timing, $count cylinders"
            else -> {
                val sampleAlias = members.firstOrNull { it.alias.isNotBlank() }?.alias
                    ?.replace(Regex("""\s*(cyl|cylinder|#)\s*\d+""", RegexOption.IGNORE_CASE), "")
                    ?.trim()
                if (!sampleAlias.isNullOrBlank()) "$sampleAlias, $count channels" else "$base, $count channels"
            }
        }
    }

    private fun inferDecimals(unit: String, name: String): Int {
        val u = unit.trim().lowercase(Locale.ROOT)
        val n = name.trim().lowercase(Locale.ROOT)
        return when {
            u == "rpm" || u == "1/min" || u == "mbar" || u == "hpa" || u == "#" || u == "gear" -> 0
            u == "afr" || u == "lambda" || u == "λ" || u == "v" || u == "ms" || u == "g" || u.contains("kw") -> 2
            n.startsWith("fr_") || n.startsWith("fra_") || n.startsWith("frm_") || n.startsWith("lams") || n == "fho" -> 3
            else -> 1
        }
    }

    /**
     * Collapses ≥3 members of the same indexed family on a single axis into one [PaneLegendKey]
     * (e.g. `dwkrz_1–6`), keeping 1–2 channels individual.
     */
    fun groupPaneKeys(
        channelIds: List<String>,
        catalogById: Map<String, PlotParameterDescriptor>,
    ): List<PaneLegendKey> {
        val famCounts = HashMap<String, Int>()
        for (id in channelIds) {
            val fam = catalogById[id]?.family ?: continue
            famCounts[fam] = (famCounts[fam] ?: 0) + 1
        }
        val allInFam = HashMap<String, Int>()
        for (d in catalogById.values) {
            val f = d.family ?: continue
            allInFam[f] = (allInFam[f] ?: 0) + 1
        }
        val out = mutableListOf<PaneLegendKey>()
        val seenFam = HashMap<String, MutableList<String>>()
        val famOrder = mutableListOf<String>()
        for (id in channelIds) {
            val d = catalogById[id]
            val fam = d?.family
            if (fam != null && (famCounts[fam] ?: 0) >= 3) {
                val bucket = seenFam[fam]
                if (bucket == null) {
                    seenFam[fam] = mutableListOf(id)
                    famOrder += fam
                    out += PaneLegendKey(
                        keyId = "fam:$fam",
                        family = fam,
                        label = fam, // filled below once bucket complete
                        tooltip = "",
                        unit = d.unit,
                        channelIds = emptyList(),
                        decimals = d.decimals,
                    )
                } else {
                    bucket += id
                }
            } else {
                out += PaneLegendKey(
                    keyId = id,
                    family = null,
                    label = d?.shortLabel ?: id,
                    tooltip = d?.subtitle?.ifBlank { d.name } ?: id,
                    unit = d?.unit.orEmpty(),
                    channelIds = listOf(id),
                    decimals = d?.decimals ?: 1,
                )
            }
        }
        return out.map { k ->
            val fam = k.family ?: return@map k
            val ids = seenFam[fam].orEmpty()
            val total = allInFam[fam] ?: ids.size
            val label = if (ids.size == total) "${fam}_1–$total" else "$fam ×${ids.size}"
            val alias = catalogById[ids.first()]?.familyAlias ?: "$label · ${ids.size} channels"
            k.copy(label = label, tooltip = alias, channelIds = ids)
        }
    }

    private fun normalizeUnitKey(rawUnit: String): String {
        val u = rawUnit.trim().lowercase(Locale.ROOT)
        return when {
            u.isEmpty() -> ""
            u == "%" || u.startsWith("% ") || u == "%dk" || u == "%ped" || u == "%v" || u == "dk" || u == "ped" -> "%"
            u == "°" || u == "deg" || u == "°kw" || u == "grad" || u.contains("kw") && (u.contains("°") || u.contains("grad") || u.contains("deg")) || u == "°crk" -> "deg"
            u == "mbar" || u == "hpa" -> "mbar"
            u == "°c" || u == "c" || u == "deg c" || u == "degc" -> "c"
            u == "°f" || u == "f" || u == "deg f" || u == "degf" -> "f"
            u == "rpm" || u == "1/min" -> "rpm"
            else -> u
        }
    }

    /**
     * Auto-picks the cleanest destination pane/axis for [descriptor] by unit:
     * 1. Existing axis whose current channels all share the same normalized unit;
     * 2. First pane with an empty Right axis;
     * 3. A new pane if fewer than 4 panes exist;
     * 4. Otherwise the last pane's Right axis.
     */
    fun autoTargetAxis(
        descriptor: PlotParameterDescriptor,
        paneConfigs: List<PlotPaneConfig>,
        catalogById: Map<String, PlotParameterDescriptor>,
    ): ChannelTargetAxis {
        val u = normalizeUnitKey(descriptor.unit)
        if (u.isNotEmpty()) {
            for (i in paneConfigs.indices) {
                val p = paneConfigs[i]
                if (p.leftChannelIds.isNotEmpty() && p.leftChannelIds.all { normalizeUnitKey(catalogById[it]?.unit.orEmpty()) == u }) {
                    return ChannelTargetAxis.PaneAxis(i, false)
                }
                if (p.rightChannelIds.isNotEmpty() && p.rightChannelIds.all { normalizeUnitKey(catalogById[it]?.unit.orEmpty()) == u }) {
                    return ChannelTargetAxis.PaneAxis(i, true)
                }
            }
        }
        for (i in paneConfigs.indices) {
            if (paneConfigs[i].rightChannelIds.isEmpty()) {
                return ChannelTargetAxis.PaneAxis(i, true)
            }
        }
        return if (paneConfigs.size < 4) ChannelTargetAxis.NewPane
        else ChannelTargetAxis.PaneAxis((paneConfigs.size - 1).coerceAtLeast(0), true)
    }

    /** Locates where [channelId] is currently plotted across [paneConfigs], or null if not plotted. */
    fun locateChannel(channelId: String, paneConfigs: List<PlotPaneConfig>): Pair<Int, Boolean>? {
        for (i in paneConfigs.indices) {
            if (channelId in paneConfigs[i].leftChannelIds) return i to false
            if (channelId in paneConfigs[i].rightChannelIds) return i to true
        }
        return null
    }

    /**
     * Extracts a compact normalized `[0f..1f]` waveform preview (`sampleCount` points) for drawing
     * mini 56×18dp sparklines inside the two-column Channel Picker.
     */
    fun computeSparkline(
        channelId: String,
        pull: PlotterWotPull?,
        table: LogTable?,
        sampleCount: Int = 28,
    ): FloatArray? {
        val raw = when {
            pull != null -> AggregateSetAnalyzer.pullChannelArray(pull, table, channelId)
            table != null -> table.channel(channelId)?.values
            else -> null
        } ?: return null
        if (raw.size < 2) return null
        var lo = Double.POSITIVE_INFINITY
        var hi = Double.NEGATIVE_INFINITY
        var sum = 0.0
        var count = 0
        for (v in raw) {
            if (v.isFinite()) {
                if (v < lo) lo = v
                if (v > hi) hi = v
                sum += v
                count++
            }
        }
        if (count < 2 || !lo.isFinite() || !hi.isFinite()) return null
        val mean = sum / count
        val n = minOf(sampleCount, raw.size).coerceAtLeast(2)
        val span = hi - lo
        if (span <= 1e-9) return FloatArray(n) { 0.5f }

        // Bucket downsampling picking the sample furthest from the global mean so both smooth
        // WOT ramps AND brief spikes (knock retard, WOT pulls inside long logs) remain visible.
        val bucketStep = raw.size.toDouble() / n
        return FloatArray(n) { b ->
            val start = (b * bucketStep).toInt().coerceIn(0, raw.lastIndex)
            val end = (((b + 1) * bucketStep).toInt() - 1).coerceIn(start, raw.lastIndex)
            var chosen = Double.NaN
            var bestDist = -1.0
            for (i in start..end) {
                val v = raw[i]
                if (v.isFinite()) {
                    val d = abs(v - mean)
                    if (d > bestDist) {
                        bestDist = d
                        chosen = v
                    }
                }
            }
            if (!chosen.isFinite()) 0.5f
            else ((chosen - lo) / span).toFloat().coerceIn(0f, 1f)
        }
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

        if (raw.startsWith("b_") || sym.startsWith("b_") ||
            symStarts("flg_", "dfes_", "can_", "extcan", "canframe", "customresult", "mapswitch", "refuelled") ||
            anyContains("dtc", "mil", "brake light", "brake pedal", "clutch", "cruise", "battery", "voltage batt", "oil level", "oil pres", "brake pres") ||
            sym == "wub" || sym == "ubsq" || sym == "com_pbrk" || sym == "com_stcrctlpan" ||
            symStarts("oil_")
        ) {
            if (!symStarts("rkrn", "udkp", "upwg", "uhfm", "usvk")) {
                return LogChannelCategory.FLAGS_DIAG
            }
        }

        if (symStarts(
                "zw", "dzw", "dwkrz", "wkr", "rkrn", "fzabg", "detazw", "ign_", "ignadj",
                "blendignition", "wbhxxs", "wdho",
            ) ||
            anyContains("ignition", "knock", "misfire", "retard", "timing", "soi ", "eoi") ||
            (unit.contains("kw") && (unit.contains("°") || unit.contains("grad") || unit.contains("deg")))
        ) {
            return LogChannelCategory.IGNITION_KNOCK
        }

        if (symStarts(
                "mifa", "migs", "misol", "miszul", "mrfa", "mibas", "mimax", "miist", "milsol",
                "mifal", "mizsol", "coets_", "pthlead_", "pthset_", "rngmod_", "tra_trq", "glbda_sttrq",
            ) ||
            anyContains("torque", "tq intvn", "tq req", "tq lim", "tq act", "tq tgt", "tq eng", "tq base", "mom ") ||
            unit == "nm"
        ) {
            return LogChannelCategory.TORQUE
        }

        if (symStarts("tans", "tmot", "tabg", "taikr", "tavdk", "tavv", "toel", "tflvr", "tumg", "tumc", "gbx_toil") ||
            anyContains("temp", "egt", "coolant", "iat", "intake air", "ambient", "outside air") ||
            unit.contains("°c") || unit.contains("°f") || unit.contains("grad c") || unit.contains("deg c")
        ) {
            return LogChannelCategory.TEMPERATURES
        }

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

        if (symStarts(
                "pvdk", "pvdg", "pvds", "pvdxs", "pvv_", "plsol", "ps_", "pssol", "psrg", "pus_", "pu_",
                "pbrint", "plfmsdk", "ldtv", "ldim", "ldit", "ldpt", "ldrd", "tvld", "fho", "vpssp", "vpvtp",
            ) ||
            anyContains("boost", "wastegate", "wgdc", "baro", "atmo", "pressure", "pres ", "ldr ", "compressor", "turbine", "altitude", "bypass valve") ||
            unit == "mbar" || unit == "hpa" || unit == "psi" || unit == "bar" || unit == "kpa"
        ) {
            return LogChannelCategory.BOOST_PRESSURE
        }

        if (symStarts("rl", "frlmx", "mshfm", "msdk", "msabv", "uhfm", "fupsrl", "blendload") ||
            anyContains("load", "airflow", "air flow", "mass flow", "maf", "filling") ||
            unit == "g/s" || unit == "kg/h"
        ) {
            return LogChannelCategory.LOAD_AIRFLOW
        }

        if (symStarts("wdk", "wped", "udkp", "upwg", "wnw", "fwnw", "fnwu", "airsys_rabsthr") ||
            anyContains("throttle", "pedal", "camshaft", "cam timing", "vvt", "nws") ||
            unit == "dk" || unit == "%dk" || unit == "ped" || unit == "% ped"
        ) {
            return LogChannelCategory.THROTTLE_CAMS
        }

        if (symStarts("nmot", "nsol", "entryrpm", "newlaunch", "gang", "vfil", "vfzg", "vehv_", "slip", "com_alng", "com_atrnvrs", "time") ||
            anyContains("rpm", "engine speed", "vehicle speed", "whl spd", "whl slip", "gear", "launch", "accel", "timestamp", "lateral g") ||
            unit == "rpm" || unit == "1/min" || unit == "km/h" || unit == "mph" || unit == "gear" || unit == "m/s^2"
        ) {
            return LogChannelCategory.ENGINE_SPEED
        }

        return LogChannelCategory.OTHER
    }

    /** Smart ranked search returning [RankedChannelMatch] with substring highlight indices. */
    fun searchRanked(
        catalog: List<PlotParameterDescriptor>,
        query: String,
        categoryFilter: LogChannelCategory? = null,
    ): List<RankedChannelMatch> {
        val base = if (categoryFilter != null) catalog.filter { it.category == categoryFilter } else catalog
        val trimmed = query.trim().lowercase(Locale.ROOT)
        if (trimmed.isEmpty()) {
            return base.map { RankedChannelMatch(it, 0, -1, -1, 0) }
        }

        val tokens = trimmed.split(Regex("\\s+")).filter { it.isNotEmpty() }
        val scored = ArrayList<RankedChannelMatch>(base.size)

        for (item in base) {
            val nameL = item.name.lowercase(Locale.ROOT)
            val symL = Med17LogParser.extractSignalName(item.name).lowercase(Locale.ROOT)
            val aliasL = item.alias.lowercase(Locale.ROOT)
            val unitL = item.unit.lowercase(Locale.ROOT)
            val catL = "${item.category.label} ${item.category.shortLabel}".lowercase(Locale.ROOT)
            val haystack = "$nameL $symL $aliasL $unitL $catL"

            if (!tokens.all { haystack.contains(it) }) continue

            val symIdx = nameL.indexOf(trimmed)
            val aliasIdx = aliasL.indexOf(trimmed)
            val score = when {
                nameL == trimmed || symL == trimmed -> 1000
                nameL.startsWith(trimmed) || symL.startsWith(trimmed) -> 800
                aliasL.startsWith(trimmed) -> 650
                nameL.contains(trimmed) || symL.contains(trimmed) -> 500
                aliasL.contains(trimmed) -> 350
                catL.contains(trimmed) -> 200
                else -> 100
            } + (if (item.isDerived) 15 else 0)

            scored += RankedChannelMatch(
                descriptor = item,
                score = score,
                symbolMatchStart = symIdx,
                aliasMatchStart = aliasIdx,
                matchLength = trimmed.length,
            )
        }

        scored.sortWith(
            compareByDescending<RankedChannelMatch> { it.score }
                .thenBy { it.descriptor.category.ordinal }
                .thenBy { it.descriptor.name.length }
                .thenBy { it.descriptor.name.lowercase(Locale.ROOT) }
        )
        return scored
    }

    /** Convenience wrapper returning matched [PlotParameterDescriptor]s in ranked order. */
    fun search(
        catalog: List<PlotParameterDescriptor>,
        query: String,
        categoryFilter: LogChannelCategory? = null,
    ): List<PlotParameterDescriptor> = searchRanked(catalog, query, categoryFilter).map { it.descriptor }

    /**
     * Groups [channels] under their [LogChannelCategory] in the enum's declaration order. A category
     * with no channel is absent; inside a category the input order (catalog or ranked) is kept. The
     * pane channel picker and the command-bar channel dropdown both build their sections from this.
     */
    fun groupByCategory(channels: List<PlotParameterDescriptor>): Map<LogChannelCategory, List<PlotParameterDescriptor>> {
        val byCategory = channels.groupBy { it.category }
        val ordered = LinkedHashMap<LogChannelCategory, List<PlotParameterDescriptor>>()
        for (category in LogChannelCategory.entries) {
            byCategory[category]?.let { ordered[category] = it }
        }
        return ordered
    }

    /**
     * Builds the default 3-pane [PlotPaneConfig] list for a one-click [PlotterPreset] matching the
     * Claude Design layout (pulls vs sets variants).
     */
    fun presetPaneConfigs(
        preset: PlotterPreset,
        tables: List<LogTable>,
        units: PlotterUnits,
        showCrank: Boolean,
        isAggregateSets: Boolean = false,
    ): List<PlotPaneConfig> {
        val isImp = units == PlotterUnits.IMPERIAL
        fun firstChannelId(resolver: (LogTable) -> String?): String? =
            tables.firstNotNullOfOrNull { resolver(it) }

        fun firstAvailable(vararg ids: String): String? =
            ids.firstOrNull { id -> tables.any { it.channel(id) != null } }

        val allKnockIds = tables.firstOrNull { it.knockChannelIds.isNotEmpty() }?.knockChannelIds.orEmpty()
        val activeKnockIds = allKnockIds.filter { id ->
            val l = id.lowercase(Locale.ROOT)
            l.startsWith("dwkrz_") || l.startsWith("wkrv") || l.startsWith("kr_")
        }
        val knockCylIds = activeKnockIds.ifEmpty { allKnockIds }
        val knockVoltageIds = tables.firstOrNull()?.channels
            ?.filter { !it.isDerived && it.name.lowercase(Locale.ROOT).startsWith("rkrn") }
            ?.map { it.id }.orEmpty()

        val actBoost = firstAvailable(if (isImp) DerivedChannelIds.REL_BOOST_PSI else DerivedChannelIds.REL_BOOST_MBAR)
        val reqBoost = firstAvailable(if (isImp) DerivedChannelIds.REQ_BOOST_PSI else DerivedChannelIds.REQ_BOOST_MBAR)
        val wgdc = firstChannelId { it.canonical(CanonicalSignal.WGDC_PCT)?.id }
        val loadAct = firstChannelId { it.canonical(CanonicalSignal.ACT_LOAD_PCT)?.id }
        val loadReq = firstChannelId { it.canonical(CanonicalSignal.REQ_LOAD_PCT)?.id }
        val maf = firstChannelId { it.canonical(CanonicalSignal.MAF_GS)?.id }
        val tps = firstChannelId { it.canonical(CanonicalSignal.THROTTLE_PCT)?.id }
        val tim = firstChannelId { it.canonical(CanonicalSignal.TIMING_DEG)?.id }
        val iat = firstAvailable(if (isImp) DerivedChannelIds.IAT_F else DerivedChannelIds.IAT_C)
        val maxKnock = firstAvailable(DerivedChannelIds.MAX_KNOCK_DEG)
        val afrAct = firstAvailable(DerivedChannelIds.AFR_ACTUAL)
        val afrReq = firstAvailable(DerivedChannelIds.AFR_REQUESTED)
        val stft = firstChannelId { it.canonical(CanonicalSignal.STFT_FACTOR)?.id }
        val inj = firstChannelId { it.canonical(CanonicalSignal.INJ_PULSE_MS)?.id }
        val idc = firstAvailable(DerivedChannelIds.IDC_PCT)
        val rail = firstChannelId { it.canonical(CanonicalSignal.RAIL_PRESSURE)?.id }

        val rawPanes: List<PlotPaneConfig> = when (preset) {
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
                if (isAggregateSets) {
                    listOf(
                        PlotPaneConfig(0, leftChannelIds = listOf(pwrId), rightChannelIds = listOf(DerivedChannelIds.DYNO_ACCEL_G)),
                        PlotPaneConfig(1, leftChannelIds = listOfNotNull(actBoost)),
                        PlotPaneConfig(2, leftChannelIds = listOfNotNull(tim)),
                    )
                } else {
                    val knockRight = if (knockCylIds.size >= 3) knockCylIds else listOfNotNull(maxKnock)
                    if (isImp) {
                        listOf(
                            PlotPaneConfig(
                                paneId = 0,
                                leftChannelIds = listOf(pwrId, tqId),
                                rightChannelIds = listOf(DerivedChannelIds.DYNO_ACCEL_G),
                            ),
                            PlotPaneConfig(1, leftChannelIds = listOfNotNull(actBoost, reqBoost), rightChannelIds = listOfNotNull(wgdc)),
                            PlotPaneConfig(2, leftChannelIds = listOfNotNull(tim), rightChannelIds = knockRight),
                        )
                    } else {
                        listOf(
                            PlotPaneConfig(paneId = 0, leftChannelIds = listOf(pwrId), rightChannelIds = listOf(tqId)),
                            PlotPaneConfig(paneId = 1, leftChannelIds = listOf(DerivedChannelIds.DYNO_ACCEL_G)),
                            PlotPaneConfig(2, leftChannelIds = listOfNotNull(actBoost, reqBoost), rightChannelIds = listOfNotNull(wgdc)),
                            PlotPaneConfig(3, leftChannelIds = listOfNotNull(tim), rightChannelIds = knockRight),
                        )
                    }
                }
            }

            PlotterPreset.BOOST_SPOOL -> if (isAggregateSets) {
                listOf(
                    PlotPaneConfig(0, leftChannelIds = listOfNotNull(actBoost)),
                    PlotPaneConfig(1, leftChannelIds = listOfNotNull(wgdc)),
                    PlotPaneConfig(2, leftChannelIds = listOfNotNull(loadAct)),
                )
            } else {
                listOf(
                    PlotPaneConfig(0, leftChannelIds = listOfNotNull(actBoost, reqBoost), rightChannelIds = listOfNotNull(wgdc)),
                    PlotPaneConfig(1, leftChannelIds = listOfNotNull(loadAct, loadReq)),
                    PlotPaneConfig(2, leftChannelIds = listOfNotNull(maf), rightChannelIds = listOfNotNull(tps)),
                )
            }

            PlotterPreset.FUELING_AFR -> if (isAggregateSets) {
                listOf(
                    PlotPaneConfig(0, leftChannelIds = listOfNotNull(afrAct ?: afrReq)),
                    PlotPaneConfig(1, leftChannelIds = listOfNotNull(inj ?: rail)),
                    PlotPaneConfig(2, leftChannelIds = listOfNotNull(maf)),
                )
            } else {
                listOf(
                    PlotPaneConfig(0, leftChannelIds = listOfNotNull(afrAct, afrReq), rightChannelIds = listOfNotNull(stft)),
                    PlotPaneConfig(1, leftChannelIds = listOfNotNull(inj ?: rail), rightChannelIds = listOfNotNull(idc)),
                    PlotPaneConfig(2, leftChannelIds = listOfNotNull(maf), rightChannelIds = listOfNotNull(iat)),
                )
            }

            PlotterPreset.IGNITION_KNOCK -> if (isAggregateSets) {
                listOf(
                    PlotPaneConfig(0, leftChannelIds = listOfNotNull(tim)),
                    PlotPaneConfig(1, leftChannelIds = listOfNotNull(maxKnock)),
                    PlotPaneConfig(2, leftChannelIds = listOfNotNull(iat)),
                )
            } else {
                val p2Left = if (knockCylIds.size >= 3) knockCylIds else listOfNotNull(maxKnock)
                val p3Left = if (knockVoltageIds.isNotEmpty()) knockVoltageIds else listOfNotNull(iat)
                listOf(
                    PlotPaneConfig(0, leftChannelIds = listOfNotNull(tim), rightChannelIds = if (knockVoltageIds.isNotEmpty()) listOfNotNull(iat) else emptyList()),
                    PlotPaneConfig(1, leftChannelIds = p2Left),
                    PlotPaneConfig(2, leftChannelIds = p3Left),
                )
            }

            PlotterPreset.CUSTOM -> listOf(
                PlotPaneConfig(0, leftChannelIds = listOfNotNull(actBoost)),
                PlotPaneConfig(1),
            )
        }

        val nonEmpty = rawPanes.filter { it.totalSelected > 0 }
        return if (nonEmpty.isNotEmpty()) {
            nonEmpty.mapIndexed { idx, p -> p.copy(paneId = idx) }
        } else {
            listOf(PlotPaneConfig(0, leftChannelIds = listOfNotNull(actBoost ?: tim ?: maf)))
        }
    }

    /** Translates unit-paired derived & dyno channel IDs when switching Imperial ↔ Metric or Wheel ↔ Crank. */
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
