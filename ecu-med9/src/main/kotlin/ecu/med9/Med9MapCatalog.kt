package ecu.med9

import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.port.CalibrationMapSlot
import ecu.api.EcuMapCatalog
import ecu.api.EcuMapCatalog.MapSlot
import ecu.api.EcuMapCatalog.PlatformSnapshotMaps
import ecu.api.EcuMapCatalog.SnapshotResolutionContext
import java.util.Locale

/**
 * Authoritative map catalog & snapshot resolver for Bosch MED9.x.
 */
object Med9MapCatalog : EcuMapCatalog {

    override val setupSlots: List<MapSlot> = listOf(
        MapSlot("KRKTE", CalibrationMapSlot.KRKTE),
        MapSlot("KFMIOP", CalibrationMapSlot.KFMIOP),
        MapSlot("KFMIRL", CalibrationMapSlot.KFMIRL),
        MapSlot("KFZWOP", CalibrationMapSlot.KFZWOP),
        MapSlot("KFZW", CalibrationMapSlot.KFZW),
        MapSlot("KFVPDKSD", CalibrationMapSlot.KFVPDKSD),
        MapSlot("WDKUGDN", CalibrationMapSlot.WDKUGDN),
        MapSlot("KFWDKMSN", CalibrationMapSlot.KFWDKMSN),
        MapSlot("KFLDRL", CalibrationMapSlot.KFLDRL),
        MapSlot("KFLDIMX", CalibrationMapSlot.KFLDIMX),
        MapSlot("KFLDHBN", CalibrationMapSlot.KFLDHBN),
        MapSlot("KFLDIOPU", CalibrationMapSlot.KFLDIOPU),
        MapSlot("KFWTBR", CalibrationMapSlot.KFFWTBR),
        MapSlot("KFLDRQ0", CalibrationMapSlot.KFLDRQ0),
        MapSlot("KFLDRQ1", CalibrationMapSlot.KFLDRQ1),
        MapSlot("KFLDRQ2", CalibrationMapSlot.KFLDRQ2)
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
        val lamfa = resolveLamfa(ctx.mapList)?.second
        val kfzw = ctx.bySlot(CalibrationMapSlot.KFZW)?.second
            ?: ctx.byProfile("KFZW")
            ?: ctx.name2d("KFZW", "IgCtl_agGDIout_GM_0_")
        return PlatformSnapshotMaps(lamfa = lamfa, kflbts = kflbts, kfzw = kfzw, lamfaAuthoritative = true)
    }

    override fun resolveCanonicalMap(
        name: String,
        mapList: List<Pair<TableDefinition, Map3d>>,
        hack5120: Boolean
    ): Pair<TableDefinition, Map3d>? = when (name.trim().uppercase(Locale.ROOT)) {
        "LAMFA" -> resolveLamfa(mapList)
        else -> null
    }

    private val LAMFA_TOKEN_REGEX = Regex("""(?<![A-Za-z0-9_])LAMFA(?:_|\b)""", RegexOption.IGNORE_CASE)
    private val LAMFA_PRIMARY_TOKEN_REGEX = Regex("""(?<![A-Za-z0-9_])LAMFA(?:_0(?:_|\b)|\b)""", RegexOption.IGNORE_CASE)
    private val LAMFA_DESC_PREFIX_REGEX = Regex("""^\[?LAMFA(?:_|\b)""", RegexOption.IGNORE_CASE)
    private val NON_PRIMARY_LAMFA_NAME_REGEX = Regex(
        """(?<![A-Za-z0-9_])(?:[A-Za-z0-9_]+LAMFA[A-Za-z0-9_]*|LAMFA[A-Za-z0-9]+)""",
        RegexOption.IGNORE_CASE
    )

    private fun hasNonPrimaryLamfaName(tableName: String): Boolean {
        val nonPri = NON_PRIMARY_LAMFA_NAME_REGEX.find(tableName) ?: return false
        val pri = LAMFA_TOKEN_REGEX.find(tableName) ?: return true
        return nonPri.range.first <= pri.range.first
    }

    private fun resolveLamfa(
        mapList: List<Pair<TableDefinition, Map3d>>
    ): Pair<TableDefinition, Map3d>? {
        val cands = mapList.filter { (d, m) ->
            val n = d.tableName.trim().lowercase(Locale.ROOT)
            val desc = d.tableDescription.trim().lowercase(Locale.ROOT)
            val isAxis = desc == "x axis" || desc == "y axis" || n.startsWith("axis:") || n.endsWith(" axis")
            val isCw = n.contains("code word") || n.contains("codeword") || n.startsWith("cw")
            !isAxis && !isCw && !hasNonPrimaryLamfaName(d.tableName) &&
                m.zAxis.size >= 2 && (m.zAxis.firstOrNull()?.size ?: 0) >= 2 && (
                LAMFA_TOKEN_REGEX.containsMatchIn(d.tableName) ||
                    LAMFA_DESC_PREFIX_REGEX.containsMatchIn(d.tableDescription.trim())
                )
        }
        if (cands.isEmpty()) return null
        fun isErasedMed9Lamfa(m: Map3d): Boolean {
            val vals = m.zAxis.flatMap { it.asList() }.filter { it.isFinite() }
            if (vals.isEmpty()) return true
            val minZ = vals.min()
            val maxZ = vals.max()
            // Reject blank/zeroed (<0.50), out-of-range (>20.0), or constant Bosch 0xFF NOR flash (UBYTE*2/256 = 1.9921875)
            return maxZ < 0.50 || maxZ > 20.0 || (maxZ - minZ <= 1e-3 && minZ in 1.9..5.0)
        }
        val validCands = cands.filterNot { (_, m) -> isErasedMed9Lamfa(m) }
        if (validCands.isEmpty()) return null
        val nonAfr = validCands.filterNot { (d, m) ->
            val maxZ = m.zAxis.flatMap { it.asList() }.filter { it.isFinite() }.maxOrNull() ?: 0.0
            d.tableName.contains("afr", ignoreCase = true) ||
                d.zAxis.unit.contains("afr", ignoreCase = true) ||
                maxZ > 5.0
        }.ifEmpty { validCands }
        return nonAfr.firstOrNull { (d, _) -> d.tableName.trim().equals("LAMFA", ignoreCase = true) }
            ?: nonAfr.firstOrNull { (d, _) -> LAMFA_PRIMARY_TOKEN_REGEX.containsMatchIn(d.tableName) }
            ?: nonAfr.firstOrNull { (d, _) -> LAMFA_TOKEN_REGEX.containsMatchIn(d.tableName) }
            ?: nonAfr.firstOrNull { (d, _) -> d.tableDescription.trim().equals("LAMFA", ignoreCase = true) }
            ?: nonAfr.firstOrNull { (d, _) -> LAMFA_PRIMARY_TOKEN_REGEX.containsMatchIn(d.tableDescription) }
            ?: nonAfr.first()
    }
}
