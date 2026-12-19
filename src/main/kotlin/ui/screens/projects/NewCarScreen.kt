package ui.screens.projects

import androidx.compose.foundation.layout.PaddingValues
import data.project.CarSetup
import ecu.api.CalibrationStrategy
import ui.components.CalibrationStrategyPicker
import ui.components.tq.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import data.model.EcuPlatform
import data.profile.ConfigurationProfile
import data.project.Car
import data.project.CarDefinitions
import data.project.Detection
import di.rememberAppProjectRepository
import di.rememberCalibrationRepository
import di.rememberRecordingCoordinator
import domain.port.RecordingCoordinator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import ui.components.LocalFileChooser
import ui.navigation.CarSection
import ui.navigation.NavigationState
import ui.navigation.familyOrder
import java.io.File

/** "1.0 MB" / "496 KB": the size shown under the chosen BIN. */
internal fun fileSizeText(bytes: Long): String =
    if (bytes >= 1_048_576L) "%.1f MB".format(java.util.Locale.ROOT, bytes / 1_048_576.0) else "${(bytes + 1023) / 1024} KB"

/**
 * New car: start from the stock BIN. MxT detects the family and profile and finds definitions next
 * to the BIN; "Change" overrides any of it. Nothing is chosen for the user when the evidence is
 * ambiguous: with several matching profiles none is preselected, with no family the user picks one.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun NewCarScreen(navState: NavigationState) {
    val c = projectColors()
    val chooser = LocalFileChooser.current
    val projectRepo = rememberAppProjectRepository()
    val calibration = rememberCalibrationRepository()
    val recordingCoordinator = rememberRecordingCoordinator()
    val customer by projectRepo.openCustomer.collectAsState()
    val defaults by projectRepo.defaultProfiles.collectAsState()
    val users by projectRepo.userProfiles.collectAsState()

    var bin by remember { mutableStateOf<File?>(null) }
    var detection by remember(bin) { mutableStateOf<Detection?>(null) }
    var initialStrategy by remember(bin) { mutableStateOf<CalibrationStrategy?>(null) }
    var family by remember { mutableStateOf<EcuPlatform?>(null) }
    var profileName by remember { mutableStateOf<String?>(null) }   // chosen profile
    var noProfile by remember { mutableStateOf(false) }             // "No profile" chosen explicitly
    var xdf by remember { mutableStateOf<File?>(null) }
    var kp by remember { mutableStateOf<File?>(null) }
    var a2l by remember { mutableStateOf<File?>(null) }
    var changing by remember { mutableStateOf(false) }
    var carName by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }

    // Detection reads the BIN and the XDFs next to it: off the UI thread.
    LaunchedEffect(bin) {
        val picked = bin ?: return@LaunchedEffect
        detection = null
        val result = withContext(Dispatchers.Default) { projectRepo.detectEcuForBin(picked) }
        initialStrategy = result.family?.let { calibration.recommendStrategy(it, result.definitions.picked) }
        detection = result
        family = result.family
        profileName = result.preselectedProfile?.name
        noProfile = false
        xdf = result.definitions.pickedXdf
        kp = result.definitions.pickedKp
        a2l = result.definitions.pickedA2l
        changing = result.family == null
    }

    val det = detection
    val platform = family
    val hasStrategy = platform != null && calibration.supportsCalibrationStrategies(platform)
    val definitions = CarDefinitions(xdf = xdf?.absolutePath, kp = kp?.absolutePath, a2l = a2l?.absolutePath)
    val original = det != null && platform == det.family && definitions == det.definitions.picked
    var strategy by remember(bin, platform) { mutableStateOf<CalibrationStrategy?>(null) }
    var recommendation by remember(det, platform, definitions) {
        mutableStateOf(if (original) initialStrategy else null)
    }
    var reading by remember(det, platform, definitions) {
        mutableStateOf(hasStrategy && !original && definitions.hasDefinitionSource)
    }
    LaunchedEffect(det, platform, definitions) {
        if (reading && platform != null) {
            recommendation = calibration.recommendStrategy(platform, definitions)
            reading = false
        }
    }
    val confirmed = if (hasStrategy) strategy ?: recommendation else null
    val nativeOnly = confirmed == CalibrationStrategy.OEM
    val familyProfiles: List<ConfigurationProfile> = family?.let { f -> (defaults + users).filter { it.ecuPlatform == f.name } }.orEmpty()
    // The profiles offered: those that matched the BIN when the family is the detected one, else the family's.
    val profileOptions = if (det != null && family != null && family in det.families && det.profiles.isNotEmpty())
        det.profiles.filter { it.ecuPlatform == family!!.name } else familyProfiles
    val profileChosen = nativeOnly || profileName != null || noProfile
    val canCreate = if (bin != null) {
        det != null && family != null && carName.isNotBlank() && profileChosen && customer != null &&
            (!hasStrategy || (!reading && confirmed != null))
    } else {
        family != null && carName.isNotBlank() && customer != null
    }

    fun pickBin() {
        chooser.open("Choose stock BIN", { it.endsWith(".bin", ignoreCase = true) })?.let { bin = it }
    }

    Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), contentAlignment = Alignment.TopCenter) {
        Column(
            modifier = Modifier.widthIn(max = 600.dp).fillMaxWidth().padding(vertical = 48.dp, horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            LinkText("← ${customer?.name.orEmpty()}", onClick = { navState.navigateToCustomerHome() }, modifier = Modifier.testTag("new-car-back"))
            Text("New car", style = ProjectType.h1(), color = c.text)
            Text(
                "Start from the stock BIN. MxT copies it in and never changes it.",
                style = ProjectType.body(), color = c.text2, modifier = Modifier.testTag("new-car-lead"),
            )

            // Drop zone
            Plate(
                variant = PlateVariant.Amber, contentPadding = PaddingValues(0.dp),
                modifier = Modifier.fillMaxWidth().testTag("new-car-dropzone"),
            ) {
                Row(
                    Modifier.padding(20.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(Modifier.weight(1f)) {
                        val picked = bin
                        if (picked == null) {
                            Text("Choose the stock BIN (optional)", style = ProjectType.body(), color = c.text2)
                            Text(
                                "Skip this if you just want to log right now — you can import a BIN later.",
                                style = ProjectType.small(), color = c.text3,
                            )
                        } else {
                            Text(
                                picked.name, style = ProjectType.mono(), color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.testTag("new-car-file-name"),
                            )
                            Text(fileSizeText(picked.length()), style = ProjectType.small(), color = c.text2, modifier = Modifier.testTag("new-car-file-size"))
                        }
                    }
                    if (bin == null) TqPrimaryButton("Choose BIN", onClick = ::pickBin, modifier = Modifier.testTag("new-car-choose-bin"))
                    else TqOutlineButton("Replace", onClick = ::pickBin, modifier = Modifier.testTag("new-car-replace-bin"))
                }
            }

            if (bin == null) {
                Plate(Modifier.fillMaxWidth().testTag("new-car-without-bin"), contentPadding = PaddingValues(0.dp)) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Or start without a BIN", style = ProjectType.title(), color = c.text)
                        Text(
                            "Pick the ECU family and name the car to jump straight into the Logger.",
                            style = ProjectType.small(), color = c.text2,
                        )
                        Kicker("ECU family")
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            for (f in familyOrder) {
                                ChoiceRow(
                                    selected = family == f, label = f.displayName,
                                    onClick = { family = f },
                                    modifier = Modifier.testTag("new-car-family-${f.name}"),
                                )
                            }
                        }
                    }
                }

                TqPillField(
                    value = carName, onValueChange = { carName = it }, placeholder = "Car (e.g. 2016 Audi S6)",
                    modifier = Modifier.fillMaxWidth().testTag("new-car-name"),
                )
                family?.let {
                    Text(
                        "It will show under ${it.shortName} for ${customer?.name.orEmpty()} and open Logger right away.",
                        style = ProjectType.small(), color = c.text2, modifier = Modifier.testTag("new-car-note"),
                    )
                }
            }

            if (bin != null && det == null) {
                Text("Detecting…", style = ProjectType.body(), color = c.text2, modifier = Modifier.testTag("new-car-detecting"))
            }

            if (det != null) {
                Plate(Modifier.fillMaxWidth().testTag("new-car-detection"), contentPadding = PaddingValues(0.dp)) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            val f = family
                            if (f != null) {
                                Box(Modifier.testTag("new-car-family-chip")) { TqChip(f.shortName, ChipKind.Neutral) }
                                TierChip(f, Modifier.testTag("new-car-tier-chip"))
                            } else {
                                Text("ECU family not detected", style = ProjectType.body(), color = c.text, modifier = Modifier.testTag("new-car-no-family"))
                            }
                            Box(Modifier.weight(1f))
                            LinkText(if (changing) "Done" else "Change", onClick = { changing = !changing }, modifier = Modifier.testTag("new-car-change"))
                        }

                        val selected = profileName?.takeUnless { nativeOnly }?.let { n -> familyProfiles.firstOrNull { it.name == n } }
                        val xdfName = xdf?.name
                        val defsLine = when {
                            det.definitions.none -> "No definitions found next to the BIN"
                            xdfName != null -> "$xdfName found next to the BIN"
                            det.definitions.xdf.size > 1 -> "${det.definitions.xdf.size} XDFs next to the BIN: pick one under Change"
                            else -> "No XDF picked"
                        }
                        val profileLine = when {
                            nativeOnly -> "Manual map assignments"
                            selected != null && xdfName != null -> "${selected.name} profile, with $xdfName found next to the BIN"
                            selected != null -> "${selected.name} profile"
                            noProfile -> "No profile"
                            profileOptions.size > 1 -> "${profileOptions.size} profiles match — choose one"
                            family == null -> "Choose the family under Change"
                            else -> "No profile chosen"
                        }
                        Text(profileLine, style = ProjectType.body(), color = c.text, modifier = Modifier.testTag("new-car-profile-line"))
                        if (!(selected != null && xdfName != null)) {
                            Text(defsLine, style = ProjectType.body(), color = c.text2, modifier = Modifier.testTag("new-car-definitions-line"))
                        }
                        det.reasons.forEach { Text(it, style = ProjectType.small(), color = c.text3, modifier = Modifier.testTag("new-car-reason")) }

                        // The profiles to choose from: always when several match, else under Change.
                        if (!nativeOnly && family != null && (profileOptions.size > 1 || changing)) {
                            Kicker("Profile")
                            Column {
                                profileOptions.forEachIndexed { i, p ->
                                    ChoiceRow(
                                        selected = !noProfile && profileName == p.name, label = p.name,
                                        onClick = { profileName = p.name; noProfile = false },
                                        modifier = Modifier.testTag("new-car-profile-option-$i"),
                                    )
                                }
                                ChoiceRow(
                                    selected = noProfile, label = "No profile",
                                    onClick = { noProfile = true; profileName = null },
                                    modifier = Modifier.testTag("new-car-profile-none"),
                                )
                            }
                        }

                        if (changing) {
                            Kicker("ECU family")
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                for (f in familyOrder) {
                                    ChoiceRow(
                                        selected = family == f, label = f.displayName,
                                        onClick = {
                                            if (family != f) { family = f; profileName = null; noProfile = false }
                                        },
                                        modifier = Modifier.testTag("new-car-family-${f.name}"),
                                    )
                                }
                            }
                            DefinitionPicker("XDF", "xdf", det.definitions.xdf, xdf, ".xdf", chooser) { xdf = it }
                            DefinitionPicker("KP", "kp", det.definitions.kp, kp, ".kp", chooser) { kp = it }
                            DefinitionPicker("A2L", "a2l", det.definitions.a2l, a2l, ".a2l", chooser) { a2l = it }
                        }
                    }
                }

                TqPillField(
                    value = carName, onValueChange = { carName = it }, placeholder = "Car",
                    modifier = Modifier.fillMaxWidth().testTag("new-car-name"),
                )
                family?.let {
                    Text(
                        "It will show under ${it.shortName} for ${customer?.name.orEmpty()}.",
                        style = ProjectType.small(), color = c.text2, modifier = Modifier.testTag("new-car-note"),
                    )
                }
            }

            if (hasStrategy && (bin == null || det != null)) {
                CalibrationStrategyPicker(
                    selection = strategy, recommendation = recommendation, onSelect = { strategy = it },
                    reading = reading, loggerOnly = bin == null,
                )
            }

            error?.let { Text(it, style = ProjectType.body(), color = c.bad, modifier = Modifier.testTag("new-car-error")) }

            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                TqOutlineButton("Cancel", onClick = { navState.navigateToCustomerHome() }, modifier = Modifier.testTag("new-car-cancel"))
                TqPrimaryButton(
                    "Create",
                    enabled = canCreate, modifier = Modifier.testTag("new-car-create"),
                    onClick = {
                        val chosenFamily = family ?: return@TqPrimaryButton
                        val owner = customer ?: return@TqPrimaryButton
                        val picked = bin
                        try {
                            val car = if (picked != null) {
                                projectRepo.createCar(
                                    customerId = owner.id, name = carName, family = chosenFamily, stockBin = picked,
                                    definitions = definitions,
                                    setup = CarSetup(calibrationStrategy = confirmed),
                                    profileName = if (noProfile || nativeOnly) Car.NO_PROFILE else profileName,
                                    partNumber = det?.matchedPartNumber?.takeIf { chosenFamily in (det.families) },
                                    workingBin = picked,
                                )
                            } else {
                                projectRepo.createCarWithoutBin(
                                    customerId = owner.id, name = carName, family = chosenFamily,
                                    workingBin = null,
                                    definitions = CarDefinitions(),
                                    setup = CarSetup(calibrationStrategy = confirmed),
                                    profileName = Car.NO_PROFILE,
                                    partNumber = null,
                                )
                            }
                            recordingCoordinator.request(RecordingCoordinator.Reason.SWITCH) {
                                projectRepo.openCar(car.id)
                                navState.navigateToCar(if (picked != null) CarSection.Revisions else CarSection.Logger)
                            }
                        } catch (e: Exception) {
                            error = "Could not create the car: ${e.message}"
                        }
                    },
                )
            }
        }
    }
}

/** The definition files of one kind: the ones found next to the BIN, "None", and "Browse…". */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DefinitionPicker(
    label: String, tagKey: String, found: List<File>, picked: File?, extension: String,
    chooser: ui.components.FileChooser, onPick: (File?) -> Unit,
) {
    Kicker(label)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        found.forEach { f ->
            ChoiceRow(picked?.absolutePath == f.absolutePath, f.name, { onPick(f) }, Modifier.testTag("new-car-$tagKey-${f.name}"))
        }
        if (picked != null && found.none { it.absolutePath == picked.absolutePath }) {
            ChoiceRow(true, picked.name, { }, Modifier.testTag("new-car-$tagKey-${picked.name}"))
        }
        ChoiceRow(picked == null, "None", { onPick(null) }, Modifier.testTag("new-car-$tagKey-none"))
        LinkText(
            "Browse…",
            onClick = { chooser.open("Choose $label file", { it.endsWith(extension, ignoreCase = true) })?.let(onPick) },
            modifier = Modifier.testTag("new-car-$tagKey-browse"),
        )
    }
}
