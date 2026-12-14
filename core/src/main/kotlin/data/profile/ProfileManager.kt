package data.profile

import data.contract.Me7LogFileContract
import data.contract.Med17LogFileContract
import data.parser.a2l.A2lCalibrationParser
import data.parser.bin.BinParser
import data.parser.csv.WinOlsCsvParser
import data.parser.kp.KpHintParser
import data.parser.xdf.XdfParser
import data.preferences.closedloopfueling.ClosedLoopFuelingLogPreferences
import data.preferences.kffwtbr.KffwtbrPreferences
import data.preferences.kfzw.KfzwSwitchMapPreferences
import data.preferences.platform.EcuPlatformPreference
import data.preferences.kfldiopu.KfldioPuPreferences
import data.preferences.kfldrq0.Kfldrq0Preferences
import data.preferences.kfldrq1.Kfldrq1Preferences
import data.preferences.kfldrq2.Kfldrq2Preferences
import data.preferences.kfldhbn.KfldhbnPreferences
import data.preferences.kfldimx.KfldimxPreferences
import data.preferences.kfldrl.KfldrlPreferences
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
import data.preferences.krkte.KrktePfiPreferences
import data.preferences.krkte.KrkteGdiPreferences
import data.preferences.logheaderdefinition.LogHeaderPreference
import data.preferences.logheaderdefinition.Med17LogHeaderPreference
import data.preferences.MapPreference
import data.preferences.mlhfm.MlhfmPreferences
import data.preferences.openloopfueling.OpenLoopFuelingLogFilterPreferences
import data.preferences.plsol.PlsolPreferences
import data.preferences.primaryfueling.PrimaryFuelingPreferences
import data.preferences.rkw.RkwPreferences
import data.preferences.tvub.TvubPfiPreferences
import data.preferences.dualinjection.DualInjectionPreferences
import data.preferences.fueltrim.FuelTrimPreferences
import data.preferences.optimizer.OptimizerPreferences
import domain.model.fueltrim.FuelTrimSettings
import data.preferences.wdkugdn.WdkugdnPreferences
import data.project.Car
import data.project.CurrentProject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.serialization.json.Json
import java.io.File

/** The map references of the last applied profile that matched no loaded definition. Their slots stay empty. */
data class UnresolvedRefs(
    val maps: Map<MapPreference, MapDefinitionRef> = emptyMap(),
    val kfzwSwitch: List<MapDefinitionRef> = emptyList()
)

object ProfileManager {

    /** What in a table name says which of several like-named maps it is. */
    private val mapQualifier = Regex("""\(MAIN\)|\b(Gasoline|Ethanol)\s+\d+\b""", RegexOption.IGNORE_CASE)
    private val fuelSlotQualifier = Regex("""\b(Gasoline|Ethanol)\s+(\d+)\b""", RegexOption.IGNORE_CASE)
    private val parenthesizedBoschId = Regex("""\(([A-Z][A-Z0-9_]{2,})\)""")
    private val boschSymbolPattern = Regex("""^[A-Z][A-Z0-9_]{2,}$""")

    private fun isBoschSymbolToken(token: String): Boolean {
        if (token.length < 3) return false
        if (token.contains('_')) return token.all { it.isLetterOrDigit() || it == '_' || it == '.' || it == '[' || it == ']' }
        return boschSymbolPattern.matches(token)
    }

    private fun qualifiersCompatible(
        refText: String,
        defText: String,
        allowSlot0UnqualifiedFallback: Boolean = false
    ): Boolean {
        val refMain = refText.contains("(MAIN)", ignoreCase = true)
        if (refMain && !defText.contains("(MAIN)", ignoreCase = true)) return false
        val refFuel = fuelSlotQualifier.find(refText)
        if (refFuel != null) {
            val defFuel = fuelSlotQualifier.find(defText)
            if (defFuel == null) {
                val isGasoline0 = refFuel.groupValues[1].equals("Gasoline", ignoreCase = true) &&
                    refFuel.groupValues[2] == "0"
                return allowSlot0UnqualifiedFallback && isGasoline0
            }
            if (!refFuel.groupValues[1].equals(defFuel.groupValues[1], ignoreCase = true)) return false
            if (refFuel.groupValues[2] != defFuel.groupValues[2]) return false
        }
        return true
    }

    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val _defaultProfiles = MutableStateFlow<List<ConfigurationProfile>>(emptyList())
    val defaultProfiles: StateFlow<List<ConfigurationProfile>> = _defaultProfiles.asStateFlow()

    private val _userProfiles = MutableStateFlow<List<ConfigurationProfile>>(emptyList())
    val userProfiles: StateFlow<List<ConfigurationProfile>> = _userProfiles.asStateFlow()

    /** What the last [applyProfile] could not match; used while no car is open. */
    private val applied = MutableStateFlow(UnresolvedRefs())

    private val _profileVersion = MutableStateFlow(0)
    /** Bumped whenever [applyProfile] completes so open Calibration/Optimizer screens pick up new profile defaults. */
    val profileVersion: StateFlow<Int> = _profileVersion.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    /**
     * The map references of the profile that did not match, for the Configuration screen (which keeps those whose
     * slot is empty and whose table the loaded definitions lack). With a car open they are those of the car's own
     * profile (#206): the result of an earlier [applyProfile] is lost with the process, but the car's record is not,
     * and after a restart nothing applies the profile again once any slot is set. With no car open, the last
     * [applyProfile]'s. Built on first use, so that the project store is not touched before a screen asks.
     */
    val unresolvedRefs: StateFlow<UnresolvedRefs> by lazy {
        combine(applied, CurrentProject.car, _defaultProfiles, _userProfiles) { last, car, defaults, users ->
            if (car == null) last else refsOf(profileOf(car, defaults, users))
        }.stateIn(scope, SharingStarted.Eagerly, UnresolvedRefs())
    }

    /**
     * The profile [car] applies: the one it recorded; a car with none recorded gets the first bundled profile of
     * its family ([Car.profileName]); "No profile" has none. The Configuration screen applies it by the same rule.
     */
    private fun profileOf(car: Car, defaults: List<ConfigurationProfile>, users: List<ConfigurationProfile>): ConfigurationProfile? =
        when (val name = car.profileName) {
            null -> defaults.firstOrNull { it.ecuPlatform == car.family.name }
            Car.NO_PROFILE -> null
            else -> (defaults + users).firstOrNull { it.name == name && it.ecuPlatform == car.family.name }
        }

    private fun refsOf(profile: ConfigurationProfile?): UnresolvedRefs {
        if (profile == null) return UnresolvedRefs()
        val maps = mutableMapOf<MapPreference, MapDefinitionRef>()
        for ((key, ref) in profile.mapDefinitions) {
            val pref = mapPreferencesByKey[key] ?: continue
            maps[pref] = ref
        }
        return UnresolvedRefs(maps, profile.multiMapDefinitions["KFZW_SWITCH"].orEmpty())
    }

    private val mapPreferencesByKey: Map<String, MapPreference> = mapOf(
        "KRKTE" to KrktePreferences,
        "KRKATE" to KrktePreferences, // MED9 equivalent of KRKTE
        "MLHFM" to MlhfmPreferences,
        "KFMIOP" to KfmiopPreferences,
        "KFMIRL" to KfmirlPreferences,
        "KFZWOP" to KfzwopPreferences,
        "KFZW" to KfzwPreferences,
        "KFVPDKSD" to KfvpdksdPreferences,
        "WDKUGDN" to WdkugdnPreferences,
        "KFWDKMSN" to KfwdkmsnPreferences,
        "KFLDRL" to KfldrlPreferences,
        "KFLDIMX" to KfldimxPreferences,
        "KFLDHBN" to KfldhbnPreferences,
        "KFPBRK" to KfpbrkPreferences,
        "KFPBRKNW" to KfpbrknwPreferences,
        "KFPRG" to KfprgPreferences,
        "KFFWTBR" to KffwtbrPreferences,
        "KFWTBR" to KffwtbrPreferences,
        // MED17 dual-injection map slots
        "KRKTE_PFI" to KrktePfiPreferences,
        "KRKTE_GDI" to KrkteGdiPreferences,
        "TVUB_PFI" to TvubPfiPreferences,
        // MED17 boost control maps
        "KFLDIOPU" to KfldioPuPreferences,
        "KFLDRQ0" to Kfldrq0Preferences,
        "KFLDRQ1" to Kfldrq1Preferences,
        "KFLDRQ2" to Kfldrq2Preferences,
        // MED17 fuel trim correction map
        "RKW" to RkwPreferences,
    )

    /** Keys in [ConfigurationProfile.mapDefinitions] backed by a Setup [MapPreference] slot. */
    val recognizedMapPreferenceKeys: Set<String> get() = mapPreferencesByKey.keys

    /**
     * Keys in [ConfigurationProfile.mapDefinitions] that are intentionally resolved via
     * profile lookup / ECU auto-detection rather than a dedicated Setup [MapPreference] slot
     * (e.g., MED17 PFI split tables, secondary KFZWOP variants, and altitude/LC PID maps).
     */
    val auxiliaryMapDefinitionKeys: Set<String> = setOf(
        "PFI_SPLIT_WARM",
        "PFI_SPLIT_MID",
        "PFI_SPLIT_COLD",
        "KFZWOP_GDI",
        "KFZWOP_PFI",
        "KFZWOP_GDIPFI",
        "KFLDRPRECTL",
        "KFLDRQ0H",
        "KFLDRQ1H",
        "KFLDRQ2H",
        "KFLDRQ0LC",
        "KFLDRQ1LC",
        "KFLDRQ2LC"
    )

    /** Returns any mapDefinition keys in [profile] that are neither bound to a preference nor declared auxiliary. */
    fun unrecognizedMapKeys(profile: ConfigurationProfile): Set<String> =
        profile.mapDefinitions.keys - recognizedMapPreferenceKeys - auxiliaryMapDefinitionKeys

    init {
        _defaultProfiles.value = loadBundledProfiles()
    }

    /**
     * The current numeric settings and log headers as a profile with no map definitions: what a
     * car records of its settings. Reads no map selection, so it does not touch the parsed maps.
     */
    fun exportSettings(name: String): ConfigurationProfile =
        exportCurrentProfile(name, includeMaps = false)

    fun exportCurrentProfile(name: String): ConfigurationProfile = exportCurrentProfile(name, includeMaps = true)

    private fun exportCurrentProfile(name: String, includeMaps: Boolean): ConfigurationProfile {
        val mapDefs = mutableMapOf<String, MapDefinitionRef>()
        val seenPrefs = HashSet<MapPreference>()
        for ((key, pref) in if (includeMaps) mapPreferencesByKey else emptyMap()) {
            if (!seenPrefs.add(pref)) continue
            val selected = pref.getSelectedMap()
            if (selected != null) {
                val def = selected.first
                mapDefs[key] = MapDefinitionRef(
                    tableName = def.tableName,
                    tableDescription = def.tableDescription,
                    unit = def.zAxis.unit
                )
            }
        }

        val logHeaders = mutableMapOf<String, String>()
        for (header in Me7LogFileContract.Header.entries) {
            logHeaders[header.name] = LogHeaderPreference.getHeader(header)
        }

        val med17LogHeaders = mutableMapOf<String, String>()
        for (header in Med17LogFileContract.Header.entries) {
            med17LogHeaders[header.name] = Med17LogHeaderPreference.getHeader(header)
        }

        // Export multi-map definitions (e.g. KFZW switch maps)
        val multiMapDefs = mutableMapOf<String, List<MapDefinitionRef>>()
        val switchMaps = if (includeMaps) KfzwSwitchMapPreferences.getAllSelectedMaps() else emptyList()
        if (switchMaps.isNotEmpty()) {
            multiMapDefs["KFZW_SWITCH"] = switchMaps.mapNotNull { (_, pair) ->
                val (def, _) = pair ?: return@mapNotNull null
                MapDefinitionRef(
                    tableName = def.tableName,
                    tableDescription = def.tableDescription,
                    unit = def.zAxis.unit
                )
            }
        }

        val activePlatform = (CurrentProject.ecuFamily.value ?: EcuPlatformPreference.platform).name
        return ConfigurationProfile(
            name = name,
            description = "",
            ecuPlatform = activePlatform,
            ecuPartNumbers = emptyList(),
            mapDefinitions = mapDefs,
            primaryFueling = PrimaryFuelingConfig(
                airDensity = PrimaryFuelingPreferences.airDensity,
                displacement = PrimaryFuelingPreferences.displacement,
                numCylinders = PrimaryFuelingPreferences.numCylinders,
                stoichiometricAfr = PrimaryFuelingPreferences.stoichiometricAfr,
                gasolineGramsPerCcm = PrimaryFuelingPreferences.gasolineGramsPerCubicCentimeter,
                fuelInjectorSize = PrimaryFuelingPreferences.fuelInjectorSize,
                e0Density = PrimaryFuelingPreferences.e0Density,
                e0Afr = PrimaryFuelingPreferences.e0Afr,
                e100Density = PrimaryFuelingPreferences.e100Density,
                e100Afr = PrimaryFuelingPreferences.e100Afr
            ),
            plsol = PlsolConfig(
                barometricPressure = PlsolPreferences.barometricPressure,
                intakeAirTemperature = PlsolPreferences.intakeAirTemperature,
                kfurl = PlsolPreferences.kfurl,
                pbrints = PlsolPreferences.pbrints,
                displacement = PlsolPreferences.displacement,
                rpm = PlsolPreferences.rpm
            ),
            kfmiop = KfmiopConfig(
                maxMapPressure = KfmiopPreferences.maxMapPressure,
                maxBoostPressure = KfmiopPreferences.maxBoostPressure
            ),
            kfvpdksd = KfvpdksdConfig(
                maxWastegateCrackingPressure = KfvpdksdPreferences.maxWastegateCrackingPressure
            ),
            wdkugdn = WdkugdnConfig(
                displacement = WdkugdnPreferences.displacement
            ),
            closedLoopFueling = ClosedLoopFuelingConfig(
                minThrottleAngle = ClosedLoopFuelingLogPreferences.minThrottleAngle,
                minRpm = ClosedLoopFuelingLogPreferences.minRpm,
                maxDerivative = ClosedLoopFuelingLogPreferences.maxDerivative,
                mlofsKgH = ClosedLoopFuelingLogPreferences.mlofsKgH,
                useRobustEstimator = ClosedLoopFuelingLogPreferences.useRobustEstimator
            ),
            openLoopFueling = OpenLoopFuelingConfig(
                minThrottleAngle = OpenLoopFuelingLogFilterPreferences.minThrottleAngle,
                minRpm = OpenLoopFuelingLogFilterPreferences.minRpm,
                minMe7Points = OpenLoopFuelingLogFilterPreferences.minMe7Points,
                minAfrPoints = OpenLoopFuelingLogFilterPreferences.minAfrPoints,
                maxAfr = OpenLoopFuelingLogFilterPreferences.maxAfr,
                fuelInjectorSize = OpenLoopFuelingLogFilterPreferences.fuelInjectorSize,
                gasolineGramsPerCcm = OpenLoopFuelingLogFilterPreferences.gasolineGramsPerCubicCentimeter,
                numFuelInjectors = OpenLoopFuelingLogFilterPreferences.numFuelInjectors,
                stoichAfr = OpenLoopFuelingLogFilterPreferences.stoichAfr,
                transportLagMs = OpenLoopFuelingLogFilterPreferences.transportLagMs,
                mlofsKgH = OpenLoopFuelingLogFilterPreferences.mlofsKgH,
                widebandMe75Mode = OpenLoopFuelingLogFilterPreferences.widebandMe75Mode,
                cleanBinning = OpenLoopFuelingLogFilterPreferences.cleanBinning,
                tvubDeadTimeMs = OpenLoopFuelingLogFilterPreferences.tvubDeadTimeMs
            ),
            dualInjection = DualInjectionConfig(
                portInjectorFlowRateCcMin = DualInjectionPreferences.portInjectorFlowRateCcMin,
                portInjectorFuelPressureBar = DualInjectionPreferences.portInjectorFuelPressureBar,
                portInjectorDeadTimeMs = DualInjectionPreferences.portInjectorDeadTimeMs,
                directInjectorFlowRateCcMin = DualInjectionPreferences.directInjectorFlowRateCcMin,
                directInjectorFuelPressureBar = DualInjectionPreferences.directInjectorFuelPressureBar,
                directInjectorDeadTimeMs = DualInjectionPreferences.directInjectorDeadTimeMs,
                portSharePercentDefault = DualInjectionPreferences.portSharePercentDefault,
                krkateAlreadyPressureCompensated = DualInjectionPreferences.krkateAlreadyPressureCompensated,
                referencePortDifferentialPressureBar = DualInjectionPreferences.referencePortDifferentialPressureBar,
                operatingManifoldPressureBarGauge = DualInjectionPreferences.operatingManifoldPressureBarGauge,
                referenceDirectPressureBarAbsolute = DualInjectionPreferences.referenceDirectPressureBarAbsolute,
                numPortInjectors = DualInjectionPreferences.numPortInjectors,
                numDirectInjectors = DualInjectionPreferences.numDirectInjectors
            ),
            fuelTrim = FuelTrimPreferences.load().let { ft ->
                FuelTrimConfig(
                    trimThresholdPercent = ft.trimThresholdPercent,
                    minimumSamples = ft.minimumSamples,
                    outlierTolerancePercent = ft.outlierTolerancePercent,
                    maximumRpmChangePerSecond = ft.maximumRpmChangePerSecond,
                    requireClosedLoopWhenAvailable = ft.requireClosedLoopWhenAvailable,
                    maximumLambdaDeviation = ft.maximumLambdaDeviation,
                    includeWotWideband = ft.includeWotWideband
                )
            },
            optimizer = OptimizerConfig(
                mapToleranceMbar = OptimizerPreferences.mapToleranceMbar,
                ldrxnTarget = OptimizerPreferences.ldrxnTarget,
                kfldimxOverheadPercent = OptimizerPreferences.kfldimxOverheadPercent,
                minThrottleAngle = OptimizerPreferences.minThrottleAngle,
                kfurl = OptimizerPreferences.kfurl
            ),
            logHeaders = logHeaders,
            med17LogHeaders = med17LogHeaders,
            multiMapDefinitions = multiMapDefs
        )
    }

    /**
     * Resolves a profile map reference against the loaded XDF definitions.
     *
     * Tiered matching (XDF order preserved within a tier); the best match is the
     * reference's own table. It does not depend on the BIN: a profile can be applied
     * before the BIN's parse lands, and the user can switch BIN afterwards. Which of
     * several same-titled variants is live in the loaded BIN (e.g. the 2019 551M XDF's
     * 8-bit and 16-bit "KFZW") is decided when the slot is read, by
     * [data.preferences.liveVariant] in [MapPreference.getSelectedMap].
     */
    fun resolveMapRef(ref: MapDefinitionRef, tableDefs: List<data.parser.xdf.TableDefinition>): data.parser.xdf.TableDefinition? {
        fun unitMatches(def: data.parser.xdf.TableDefinition): Boolean =
            ref.unit.isNotBlank() && ref.unit.equals(def.zAxis.unit, ignoreCase = true)
        fun preferUnit(list: List<data.parser.xdf.TableDefinition>): List<data.parser.xdf.TableDefinition> =
            if (ref.unit.isBlank()) list else list.filter(::unitMatches) + list.filterNot(::unitMatches)

        val refFullText = "${ref.tableName} ${ref.tableDescription}"
        // Tier 1: exact tableName + tableDescription + unit (original behaviour)
        val t1 = tableDefs.filter { def ->
            ref.tableName == def.tableName &&
                ref.tableDescription == def.tableDescription &&
                ref.unit == def.zAxis.unit
        }
        // Tier 2: exact tableName (preferring exact unit match so KRKTE ms/% beats cc/min, MLHFM kg/h beats g/sec)
        val t2 = preferUnit(tableDefs.filter { def -> ref.tableName == def.tableName })
        // The name-prefix tiers never take a table whose name stops short of "(MAIN)" or of the
        // fuel map ("Gasoline N" / "Ethanol N") the reference names: that is another map, and
        // the slot stays empty for the user to pick.
        fun dropsQualifier(def: data.parser.xdf.TableDefinition): Boolean =
            ref.tableName.startsWith(def.tableName, ignoreCase = true) &&
                mapQualifier.containsMatchIn(ref.tableName.substring(def.tableName.length))
        // Tier 3: boundary-aware bidirectional prefix — "KFZW (16-bit load)" ↔ "KFZW",
        // or parenthesized Bosch ID "Optimal Engine Torque (KFMIOP)" → "KFMIOP".
        // '_' counts as an identifier character in Bosch map names (KFZW_UM ≠ KFZW).
        fun boundaryPrefix(longer: String, shorter: String): Boolean =
            longer.startsWith(shorter, ignoreCase = true) &&
                (longer.length == shorter.length ||
                    (!longer[shorter.length].isLetterOrDigit() && longer[shorter.length] != '_'))
        val parenIds = parenthesizedBoschId.findAll(ref.tableName).map { it.groupValues[1] }.toList()
        val t3 = preferUnit(tableDefs.filter { def ->
            val defFullText = "${def.tableName} ${def.tableDescription}"
            val prefixMatch = boundaryPrefix(def.tableName, ref.tableName) ||
                (boundaryPrefix(ref.tableName, def.tableName) && !dropsQualifier(def))
            val parenMatch = parenIds.any { id -> def.tableName.equals(id, ignoreCase = true) }
            (prefixMatch || parenMatch) && qualifiersCompatible(refFullText, defFullText)
        })
        // Tier 4: description prefix token — only match genuine Bosch calibration identifiers
        // (e.g., "KFLDRL", "InjSys_RelMCorHom1_MAP"), never ordinary prose words ("Kennfeld", "Max.").
        // Allow "Gasoline 0" to fall back to an unqualified stock map (404H/404L RKW) when no
        // map-switched variant exists, while blocking Ethanol/slot>0 cross-binds and "(MAIN)" drops.
        val refDescPrefix = ref.tableDescription.split(" ").firstOrNull()?.trim() ?: ""
        val t4 = if (isBoschSymbolToken(refDescPrefix)) {
            preferUnit(tableDefs.filter { def ->
                val defDescPrefix = def.tableDescription.split(" ").firstOrNull()?.trim() ?: ""
                val defFullText = "${def.tableName} ${def.tableDescription}"
                refDescPrefix.equals(defDescPrefix, ignoreCase = true) &&
                    qualifiersCompatible(refFullText, defFullText, allowSlot0UnqualifiedFallback = true) &&
                    (ref.unit.isEmpty() || def.zAxis.unit.isEmpty() || ref.unit.equals(def.zAxis.unit, ignoreCase = true))
            })
        } else emptyList()
        // Tier 5: legacy loose bidirectional startsWith — keeps profiles that resolved
        // before this resolver existed resolving, short of a dropped qualifier.
        val t5 = preferUnit(tableDefs.filter { def ->
            val defFullText = "${def.tableName} ${def.tableDescription}"
            (def.tableName.startsWith(ref.tableName, ignoreCase = true) ||
                (ref.tableName.startsWith(def.tableName, ignoreCase = true) && !dropsQualifier(def))) &&
                qualifiersCompatible(refFullText, defFullText)
        })
        // The variant choice at read time only moves between same-titled tables, so a
        // reference never falls through to a loose-tier map with another name
        // (KFZWOP, KFZW_UM, ...) when its own table does not fit the BIN.
        return (t1 + t2 + t3 + t4 + t5).firstOrNull()
    }

    fun applyProfile(profile: ConfigurationProfile) {
        // Apply map definitions — tiered matching; the slot shows the variant live in
        // whichever BIN is parsed (MapPreference.getSelectedMap).
        // Fuzzy fallback enables profiles to work across XDF variants that use slightly different
        // descriptions or units for the same map (e.g. MBox vs ABox XDFs, vlmspec vs Normal).
        // The same list the BIN is read with, so a KP or A2L opened without an XDF resolves too.
        val tableDefs = BinParser.mergeDefinitions(
            XdfParser.tableDefinitions.value,
            WinOlsCsvParser.definitions.value,
            KpHintParser.definitions.value,
            A2lCalibrationParser.tableDefinitions.value
        )
        val unresolved = mutableMapOf<MapPreference, MapDefinitionRef>()
        val resolvedPrefs = HashSet<MapPreference>()
        for ((key, ref) in profile.mapDefinitions) {
            val pref = mapPreferencesByKey[key] ?: continue
            val matched = resolveMapRef(ref, tableDefs)
            if (matched != null) {
                pref.setSelectedMap(matched)
                resolvedPrefs.add(pref)
                unresolved.remove(pref)
            } else if (pref !in resolvedPrefs) {
                pref.setSelectedMap(null)
                unresolved[pref] = ref
            }
        }

        applySettings(profile)

        // Apply multi-map definitions (e.g. KFZW switch maps)
        val switchRefs = profile.multiMapDefinitions["KFZW_SWITCH"]
        val unresolvedSwitch = mutableListOf<MapDefinitionRef>()
        if (switchRefs != null) {
            KfzwSwitchMapPreferences.clear()
            for (ref in switchRefs) {
                // Same tiered matching logic as single maps
                val matched = resolveMapRef(ref, tableDefs)
                if (matched != null) {
                    KfzwSwitchMapPreferences.addMap(matched)
                } else {
                    unresolvedSwitch.add(ref)
                }
            }
        }
        applied.value = UnresolvedRefs(unresolved, unresolvedSwitch)
        _profileVersion.value++
    }

    /**
     * The per-cylinder figures the bundled profiles stored before #152 made `primaryFueling.displacement` the total
     * (litres, dm3): 0.4496 (ME7 2.7T), 0.45 (ME7 1.8T), 0.496 (RS3, DAZA, MED9 2.0 TFSI), 0.4453 (Motronic 1.8T).
     * A car, a saved profile or stored preferences recorded then still hold one of them. None of the totals they
     * become (2.6976, 1.8, 2.48, 1.984, 1.7812) is in this set, so the migration runs once.
     */
    private val legacyPerCylinderDisplacements = setOf(0.4496, 0.45, 0.496, 0.4453)

    /** #183: [displacement] as the total; a legacy per-cylinder figure is multiplied by [cylinders], any other value is kept. */
    private fun totalDisplacement(displacement: Double, cylinders: Int): Double =
        if (cylinders >= 1 && displacement in legacyPerCylinderDisplacements) displacement * cylinders else displacement

    /** Sets the numeric settings and log headers of [profile]; the maps are left as they are. */
    fun applySettings(profile: ConfigurationProfile) {
        // Apply primary fueling
        profile.primaryFueling.let {
            PrimaryFuelingPreferences.airDensity = it.airDensity
            PrimaryFuelingPreferences.displacement = totalDisplacement(it.displacement, it.numCylinders)
            PrimaryFuelingPreferences.numCylinders = it.numCylinders
            PrimaryFuelingPreferences.stoichiometricAfr = it.stoichiometricAfr
            PrimaryFuelingPreferences.gasolineGramsPerCubicCentimeter = it.gasolineGramsPerCcm
            PrimaryFuelingPreferences.fuelInjectorSize = it.fuelInjectorSize
            PrimaryFuelingPreferences.e0Density = it.e0Density
            PrimaryFuelingPreferences.e0Afr = it.e0Afr
            PrimaryFuelingPreferences.e100Density = it.e100Density
            PrimaryFuelingPreferences.e100Afr = it.e100Afr
        }

        // Apply PLSOL
        profile.plsol.let {
            PlsolPreferences.barometricPressure = it.barometricPressure
            PlsolPreferences.intakeAirTemperature = it.intakeAirTemperature
            PlsolPreferences.kfurl = it.kfurl
            PlsolPreferences.pbrints = it.pbrints
            PlsolPreferences.displacement = it.displacement
            PlsolPreferences.rpm = it.rpm
        }

        // Apply KFMIOP
        profile.kfmiop.let {
            KfmiopPreferences.maxMapPressure = it.maxMapPressure
            KfmiopPreferences.maxBoostPressure = it.maxBoostPressure
        }

        // Apply KFVPDKSD
        KfvpdksdPreferences.maxWastegateCrackingPressure = profile.kfvpdksd.maxWastegateCrackingPressure

        // Apply WDKUGDN
        WdkugdnPreferences.displacement = profile.wdkugdn.displacement

        // Apply dual injection
        profile.dualInjection.let {
            DualInjectionPreferences.portInjectorFlowRateCcMin = it.portInjectorFlowRateCcMin
            DualInjectionPreferences.portInjectorFuelPressureBar = it.portInjectorFuelPressureBar
            DualInjectionPreferences.portInjectorDeadTimeMs = it.portInjectorDeadTimeMs
            DualInjectionPreferences.directInjectorFlowRateCcMin = it.directInjectorFlowRateCcMin
            DualInjectionPreferences.directInjectorFuelPressureBar = it.directInjectorFuelPressureBar
            DualInjectionPreferences.directInjectorDeadTimeMs = it.directInjectorDeadTimeMs
            DualInjectionPreferences.portSharePercentDefault = it.portSharePercentDefault
            DualInjectionPreferences.krkateAlreadyPressureCompensated = it.krkateAlreadyPressureCompensated
            DualInjectionPreferences.referencePortDifferentialPressureBar = it.referencePortDifferentialPressureBar
            DualInjectionPreferences.operatingManifoldPressureBarGauge = it.operatingManifoldPressureBarGauge
            DualInjectionPreferences.referenceDirectPressureBarAbsolute = it.referenceDirectPressureBarAbsolute
            DualInjectionPreferences.numPortInjectors = it.numPortInjectors
            DualInjectionPreferences.numDirectInjectors = it.numDirectInjectors
        }

        // Apply closed loop fueling
        profile.closedLoopFueling.let {
            ClosedLoopFuelingLogPreferences.minThrottleAngle = it.minThrottleAngle
            ClosedLoopFuelingLogPreferences.minRpm = it.minRpm
            ClosedLoopFuelingLogPreferences.maxDerivative = it.maxDerivative
            ClosedLoopFuelingLogPreferences.mlofsKgH = it.mlofsKgH
            ClosedLoopFuelingLogPreferences.useRobustEstimator = it.useRobustEstimator
        }

        // Apply open loop fueling
        profile.openLoopFueling.let {
            OpenLoopFuelingLogFilterPreferences.minThrottleAngle = it.minThrottleAngle
            OpenLoopFuelingLogFilterPreferences.minRpm = it.minRpm
            OpenLoopFuelingLogFilterPreferences.minMe7Points = it.minMe7Points
            OpenLoopFuelingLogFilterPreferences.minAfrPoints = it.minAfrPoints
            OpenLoopFuelingLogFilterPreferences.maxAfr = it.maxAfr
            OpenLoopFuelingLogFilterPreferences.fuelInjectorSize = it.fuelInjectorSize
            OpenLoopFuelingLogFilterPreferences.gasolineGramsPerCubicCentimeter = it.gasolineGramsPerCcm
            OpenLoopFuelingLogFilterPreferences.numFuelInjectors = it.numFuelInjectors
            OpenLoopFuelingLogFilterPreferences.stoichAfr = it.stoichAfr
            OpenLoopFuelingLogFilterPreferences.transportLagMs = it.transportLagMs
            OpenLoopFuelingLogFilterPreferences.mlofsKgH = it.mlofsKgH
            OpenLoopFuelingLogFilterPreferences.widebandMe75Mode = it.widebandMe75Mode
            OpenLoopFuelingLogFilterPreferences.cleanBinning = it.cleanBinning
            OpenLoopFuelingLogFilterPreferences.tvubDeadTimeMs = it.tvubDeadTimeMs
        }

        // Apply fuel trim
        profile.fuelTrim.let {
            FuelTrimPreferences.save(
                FuelTrimSettings(
                    trimThresholdPercent = it.trimThresholdPercent,
                    minimumSamples = it.minimumSamples,
                    outlierTolerancePercent = it.outlierTolerancePercent,
                    maximumRpmChangePerSecond = it.maximumRpmChangePerSecond,
                    requireClosedLoopWhenAvailable = it.requireClosedLoopWhenAvailable,
                    maximumLambdaDeviation = it.maximumLambdaDeviation,
                    includeWotWideband = it.includeWotWideband
                )
            )
        }

        // Apply optimizer
        profile.optimizer.let {
            OptimizerPreferences.mapToleranceMbar = it.mapToleranceMbar
            OptimizerPreferences.ldrxnTarget = it.ldrxnTarget
            OptimizerPreferences.kfldimxOverheadPercent = it.kfldimxOverheadPercent
            OptimizerPreferences.minThrottleAngle = it.minThrottleAngle
            OptimizerPreferences.kfurl = it.kfurl
        }

        // Apply log headers
        for ((headerName, value) in profile.logHeaders) {
            val header = Me7LogFileContract.Header.entries.firstOrNull { it.name == headerName } ?: continue
            LogHeaderPreference.setHeader(header, value)
        }

        // Apply MED17 log headers
        for ((headerName, value) in profile.med17LogHeaders) {
            val header = Med17LogFileContract.Header.entries.firstOrNull { it.name == headerName } ?: continue
            Med17LogHeaderPreference.setHeader(header, value)
        }
        _profileVersion.value++
    }

    fun saveToFile(profile: ConfigurationProfile, file: File) {
        val jsonString = json.encodeToString(ConfigurationProfile.serializer(), profile)
        file.writeText(jsonString)
    }

    fun loadFromFile(file: File): ConfigurationProfile {
        val jsonString = file.readText()
        return json.decodeFromString(ConfigurationProfile.serializer(), jsonString)
    }

    fun loadBundledProfiles(): List<ConfigurationProfile> {
        val index = ProfileManager::class.java.getResourceAsStream("/profiles/index.txt")
            ?.bufferedReader()?.readLines() ?: return emptyList()
        return index
            .filter { it.isNotBlank() && it.endsWith(".mxtprofile.json") }
            .mapNotNull { fileName ->
                ProfileManager::class.java.getResourceAsStream("/profiles/$fileName")?.let { stream ->
                    runCatching {
                        json.decodeFromString(ConfigurationProfile.serializer(), stream.bufferedReader().readText())
                    }.getOrNull()
                }
            }
    }

    fun addUserProfile(profile: ConfigurationProfile) {
        _userProfiles.value = _userProfiles.value.filter { it.name != profile.name } + profile
    }
}
