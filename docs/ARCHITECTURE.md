# Architecture

How MxT is built, written from the code at `master` `0fb67cba` (2026-12-14). Rules that follow from it are in [architecture-rules.md](architecture-rules.md). Decisions and their history are in [adr/](adr/README.md). Line numbers refer to that tree; names are the durable reference.

MxT is one Gradle module (`settings.gradle.kts` sets only `rootProject.name`): a Compose Desktop application on JDK 17 with Kotlin 2.2 ([ADR 0001](adr/0001-compose-desktop-on-the-jvm.md)). It reads ECU definitions (XDF, WinOLS CSV and KP, A2L) with BIN images and logs, analyses them, and writes calibration changes into a draft copy of the BIN.

## Packages

319 Kotlin files under `src/main/kotlin`, plus nine PCAN-Basic Java files under `src/main/java/peak/can/basic/`.

| Package | Files | Holds |
|---|---|---|
| `data` | 145 | Everything that touches files, preferences, hardware or the project store: `preferences`, `parser/*`, `writer`, `project`, `profile`, `contract`, `model`, `logs`, `logger`, `sniffer`, `generator`, `diagnostics` |
| `domain` | 80 | Calibration maths and models: `math`, `math.map`, `derivative`, `util`, and `model/*` calculators (optimizer, simulator, fueling, load and boost, LDRPID, WDKUGDN, presets) |
| `ui` | 91 | Compose screens (`screens/*`, 25 directories), `components` (including the `tq` design-system kit), `navigation`, `theme` |
| `cli` | 1 | `MxTCli.kt`: a headless REPL and one-shot command runner |
| root | 2 | `Main.kt` (the app) and `ScreenshotHarness.kt` (renders screens to PNG) |

## Dependencies between packages

Counts are `import` lines in `src/main/kotlin` on 2026-12-14. `a -> b` means a file in `a` imports from `b`.

| Edge | Files | Imports |
|---|---|---|
| `ui -> data` | 49 | 379 |
| `ui -> domain` | 31 | 101 |
| `data -> domain` | 11 | 17 |
| `domain -> data` | 21 | 31 |
| `cli -> data` | 1 | 5 |
| `cli -> domain` | 1 | 8 |
| root `-> data`, root `-> ui` | 2 | 56, 43 |

`ui` sits on top. `data` and `domain` depend on each other and nothing orders them:

- `data -> domain`: `domain.math.map.Map3d` is the payload type of `BinParser.mapList` and of every write (8 files); `LogPulls` reuses the optimizer's pull rule; `ReportExporter` and `XdfPatchWriter` render optimizer and simulator results; `FuelTrimPreferences` stores `FuelTrimSettings`.
- `domain -> data`: calculators read log column names from `data.contract.*LogFileContract` (14 files), take `TableDefinition` and `AxisDefinition` as inputs (8 files), and `Kfvpdksd` calls `BinWriter.decodeRaw` and `SharedAxisBatch`. `domain` never imports `data.preferences` or `ui`.
- The cycle is concrete: `Kfvpdksd.kt` imports `data.writer.BinWriter`, and `BinWriter.kt` imports `domain.math.map.Map3d`.

Nothing in `data`, `domain` or `cli` imports `ui`, Compose, Skia or Swing. The one AWT use outside `ui` is `java.awt.EventQueue.invokeLater` in `data/project/CurrentProject.kt`, which moves a preference-change capture onto the UI thread.

## The data loop

```
file preferences ──► parser collectors ──► BinParser.mapList ──► screens
(XDF, CSV, KP, A2L,    (Xdf/A2l/Kp/Csv        (merged definitions     │
 BIN selection)         parsers, BinParser)    decoded from the BIN)   │ BinWriter.write / writeBatch
      ▲                                                                ▼
 CurrentProject ◄──────────── write event ◄─────────────── staged, checked, atomic rename
 (the open car's record)       (BinParser re-reads the BIN)
```

**Preferences.** Each file preference is a copy of one shape: an `object` over `Preferences.userRoot().node(...)` with a private `MutableStateFlow` and a read-only `file: StateFlow<File>` (`XdfFilePreferences`, `KpFilePreferences`, `A2lFilePreferences`, `WinOlsCsvFilePreferences`). `BinFilePreferences` adds a `selection` flow carrying a generation, so choosing the same path again re-triggers readers. Map slots (24 objects such as `KfzwPreferences`) extend `MapPreference` (`data/preferences/MapPreference.kt`), which persists the chosen table name and resolves it against `BinParser.mapList`; `MapPreferenceManager` registers them all. Tests replace the JDK preferences factory with `support.InMemoryPreferencesFactory` (`build.gradle.kts:84`).

**Parser collectors.** `Main.kt` calls `XdfParser.init()`, `A2lCalibrationParser.init()`, `BinParser.init()`, `KpHintParser.init()` and `WinOlsCsvParser.init()` (`Main.kt:46-50`). Each collects its preference flow in a `CoroutineScope(Dispatchers.IO + SupervisorJob())` and publishes a `StateFlow` of definitions.

| Parser | Reads | Publishes |
|---|---|---|
| `XdfParser` | `XdfFilePreferences.file` | `tableDefinitions`, `xdfHeader`, `parseError` |
| `A2lCalibrationParser` | `A2lFilePreferences.file` | `tableDefinitions`, `characteristicCount`, `parseError` |
| `KpHintParser` | `KpFilePreferences.file` | `hints`, `definitions` |
| `WinOlsCsvParser` | `WinOlsCsvFilePreferences.file` | `definitions` |
| `BinParser` | `BinFilePreferences.selection`, the four definition flows, `BinWriter.writeEvents` | `mapList`, `readCommit`, `mapSource`, `xdfSource`, `parseError` |

`BinParser.mergeDefinitions` combines the sources with the priority XDF > CSV > KP > A2L ([ADR 0003](adr/0003-definition-sources-merge-by-priority.md)). `reread` takes a mutex, reads the BIN, decodes every table and publishes only if the files it read are still the selected ones. A change of selection first clears the maps of the other files, synchronously. A2L, KP and CSV parsers have no stop hook; only `XdfParser` and `BinParser` can be stopped, for tests.

**Log parsers** are not collectors. `ClosedLoopLogParser`, `OpenLoopLogParser`, `KfvpdksdLogParser` and `AfrLogParser` own an IO scope and publish `logs` as a `SharedFlow` when a screen calls them. `Me7LogParser` and `Med17LogParser` return maps; `Med17LogAdapter` translates MED17 signals into the ME7 vocabulary so the optimizer runs unchanged ([ADR 0002](adr/0002-ecu-platform-enum-gates-behaviour.md)). Log column names are the `var header` of the `Header` enums in `data/contract`, overwritten at startup by `LogHeaderPreference.loadHeaders()` (`Main.kt:51`).

**Writes.** `BinWriter.write` is a one-table `writeBatch`. A batch refuses locked files (`Drafts.lockedReason`: R0 and finished revisions), checks and encodes every table, refuses partial overlaps and unsafe shared-axis writes, stages the image in memory, decodes it back and compares, then replaces the BIN with one `ATOMIC_MOVE` ([ADR 0004](adr/0004-staged-validated-atomic-bin-writes.md)). After the commit it advances the shared-axis workspace stamps, bumps `commitCount` and emits `writeEvents`; `BinParser` is the only subscriber and re-reads the file, which refreshes every screen. All 21 call sites are under `ui/screens`; most route through `binWriteStatusToDraft` (`ui/components/DraftWriteTarget.kt`), which resolves the draft BIN with `Drafts.resolveWriteTarget()`.

**Project store.** `data/project` holds customers, cars and revisions on disk under `~/Library/Application Support/MxT` (macOS), `%APPDATA%\MxT` (Windows) or `${XDG_DATA_HOME:-~/.local/share}/mxt` (Linux); `-Dmxt.appDataDir` overrides it.

| Path under the root | Content |
|---|---|
| `projects.json`, `customers/<id>.json` | Customers |
| `cars/<id>/car.json` | `Car`: family (`EcuPlatform`), working BIN, definition paths, profile name, `CarSetup`, revisions |
| `cars/<id>/revisions/R<n>.bin` | Revision images; R0 is the read-only stock BIN |
| `cars/<id>/revisions/R<n>/logs/` | Logs per revision (`logs.json`, `RevisionLogStore`) |
| `cars/<id>/draft/` | The writable draft: `draft.json`, `R<n>.bin`, a `finished` marker (`Drafts`) |

`CurrentProject` holds the open customer, car and family. On open it applies the car's record to the preferences; afterwards it captures preference changes back into the record, so the car record and the preferences are two copies of one state. `ProjectMigration` moves a pre-project setup into a customer.

**Profiles.** `ProfileManager` loads the bundled `*.mxtprofile.json` files listed in `src/main/resources/profiles/index.txt`, saves and loads user profiles through file dialogs, and resolves map references by name through five tiers ([ADR 0005](adr/0005-mxtprofile-json-configuration-profiles.md)).

## ECU communication

`data/logger` is layered transport, session, logger, `LoggerManager`:

| Path | Chain |
|---|---|
| CAN (UDS) | `CanTransport` (`SlcanTransport` over a serial port, or `PcanTransport`) -> `IsoTpTransport` -> `UdsSession` -> `UdsNativeLogger` |
| K-line (KWP2000) | `KLineTransport` -> `Kwp2000Session` -> `Kwp2000NativeLogger` |
| External | `Me7LoggerProcess` spawns `ME7Logger.exe` and parses its CSV output |

Screens call the `LoggerManager` interface (`LoggerModel.kt`); `LoggerScreen` builds the implementation from `LoggerMode` and `LoggerHolder` keeps it alive per car. Serial access goes through `SerialPortProvider` (jSerialComm in production, fakes in `src/main`). PCAN goes through the Peak JNI wrapper in `src/main/java/peak/can/basic/`, which loads `PCANBasic_JNI`; the driver and the native bridge are not bundled. Each native logger starts its own `CoroutineScope(Dispatchers.IO)` for the poll loop and keepalive. Samples are emitted on a `SharedFlow`; `LoggerRecorder` saves a finished recording to the revision's `logs/` through `CsvExporter`.

`data/sniffer` finds RAM addresses offline by matching byte signatures between a reference image and a target BIN (`RamSnifferEngine`). `data/generator` writes a TunerPro XDF from A2L tables (`A2lToXdfGenerator`, MED9). `data/diagnostics` builds the Markdown for Help, Report Issue.

## Domain

`domain` is calculators: 54 top-level `object` declarations and about 50 classes, with no `StateFlow` and no Compose state. The exceptions are `LdrpidOptimizerBridge`, a singleton with two replaying `SharedFlow<Map3d>`s that carry KFLDRL and KFLDIMX from the LDRPID screen to the optimizer, three per-use manager classes that accumulate logs (`AirflowEstimationManager`, `ClosedLoopFuelingCorrectionManager`, `OpenLoopMlhfmCorrectionManager`), and `Debouncer`. `Map2d` and `Map3d` are mutable array-backed value types used across all layers.

## UI

`MxTApp` switches on `AppScreen` (`ChooseCustomer`, `CustomerHome`, `NewCar`, `Car(section)`). `NavigationState` is Compose state; `CalibrationTab`, `ToolsTab` and `CarSection` are enums and sealed interfaces, and `CalibrationContent`, `ToolsContent` and `CarSectionContent` map each to a screen with an exhaustive `when`. Tabs are filtered by `EcuPlatform` (`CalibrationTab.platforms`). Calibration and Optimizer need a BIN and a definition source; otherwise `ConfigurationRequiredPlaceholder` shows.

A screen is one `@Composable fun XxxScreen()` with local `remember` state. There are no ViewModels: screens collect `data` singletons (`BinParser.mapList`, `*Preferences`) with `collectAsState` and call `domain` calculators and `BinWriter` directly. Shared pieces are `MapTable` and `MapAxis` (the editable grids), the chart components, the write-status and draft-target helpers, and `components/tq/` (the design system, [design-system/overview.md](design-system/overview.md)). `theme/` holds `TqTokens` and `MxTTheme`, which maps the tokens onto Material 3.

## Entry points and build

| Entry | What it does |
|---|---|
| `Main.kt` | Starts the five parser collectors, loads log headers, starts `CurrentProject`, then shows the EULA and disclaimer windows and the main window with its menus |
| `ScreenshotHarness.kt` | `./gradlew screenshots`: runs the real `MxTApp` in an `ImageComposeScene` over a throwaway project store and writes PNGs |
| `cli/MxTCli.kt` | `./gradlew cli` and `bin/mxtcli`: loads an XDF and BIN with `XdfParser.parseToList` and `BinParser.parseToList`, runs calculators, never writes a BIN |

`build.gradle.kts` registers `test` (excludes the `replay`, `internal-fixture`, `contributed-fixture` and `bin-sweep` tags), `replayTest`, `binSweepTest`, `internalFixtureTest`, `contributedFixtureTest`, `screenshots`, `cli`, `installPrivateTestData` and `generateVersionFile`, and configures PIT (`domain.*`, `data.*`, `cli.*` by default) and the Compose packaging (Dmg, Msi, Deb). [TESTING.md](../TESTING.md) describes the tiers; CI runs them from `.github/workflows/pull-request.yml` (`test`, `replay`, `contributed-fixtures`, `verify-test-catches-bug`) and `real-files.yml` (`binSweepTest` and single-class replay jobs).

## Where documents and code disagree

Found while writing this file; nothing was changed to hide them.

- [ADR 0004](adr/0004-staged-validated-atomic-bin-writes.md) cites `BinWriter.kt:92-122` for `writeBatch` and `:100-103` for the lock check; they are now `:98-119` and `:101`. ADRs are not edited for line drift (their README says the SHAs are the durable reference).
- ADR 0004 says all writes go through `writeBatch`. That holds for changing bytes. BIN files are also created by copying: `ProjectStore.copyVerified` (R0 and imports) and `Drafts.create` (the draft from its parent).
- `LoggerModel.kt:136-137` calls `Kwp2000NativeLogger` "Track 2 (future)"; it exists and `LoggerScreen` builds it.
- `cli/MxTCli.kt:20` still names the tool "ME7Tuner".
- No caller in `src/main`: `OlsParser` (`data/parser/ols`), `MlhfmScreen` (tests only), `Med17LogHeaderPreference.loadHeaders()`.
- The directory `data/parser/afrLog` holds package `data.parser.afrlog`.
