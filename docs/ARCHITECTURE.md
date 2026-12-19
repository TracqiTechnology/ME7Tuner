# Architecture

How MxT is built on `develop` ([ADR 0007](adr/0007-ecu-modules-and-koin-store-backed-di.md)). Rules enforced in tests live in [architecture-rules.md](architecture-rules.md); decisions and history live in [adr/](adr/README.md).

MxT is a multi-module Gradle project (`settings.gradle.kts`: root desktop/CLI/MCP app + `:core` + `:ecu-me7`, `:ecu-med17`, `:ecu-med9`, `:ecu-motronic`) built on JDK 17, Kotlin 2.2, Compose Desktop, Material 3, and Koin ([ADR 0001](adr/0001-compose-desktop-on-the-jvm.md), [ADR 0007](adr/0007-ecu-modules-and-koin-store-backed-di.md)).

## Gradle Modules

| Module | Dependencies | Holds |
|---|---|---|
| `:core` | Pure JVM (zero Compose, zero Koin) | `domain/port/*` interfaces, `domain/session/CarSession`, `domain/math/*`, `domain/model/*` calculators, `ecu/api/*` SPI & `ecu/registry/EcuModules`, stateless `data/parser/*`, `data/writer/BinWriter`, `data/project/ProjectStore`, `data/project/draft/DraftService`, `data/profile/ProfileCatalog`, `data/repository/AppProjectController` & `Store*` repositories, `data/adapter/*`, `data/logger/*`, `data/sniffer/*`, `data/preferences/AppUiPreferences` |
| `:ecu-me7`, `:ecu-med17`, `:ecu-med9`, `:ecu-motronic` | `:core` only | Family-specific `EcuModule` implementations (`physics`, `mapCatalog`, `logs`, `optimizer`, `simulator`, `workflow`, `writeTargetPolicy`, `calibrationStrategies`) registered via `META-INF/services/ecu.api.EcuModule` |
| root (`MxT`) | `:core` compile-time; `:ecu-*` runtime-only | `di/` (Koin `mxTStoreAppModule`, `MxTKoin`, Compose scope helpers), `ui/` (ViewModels + Compose screens + `components/tq`), `agent/` (`MxTAgentEngine`, MCP server & 14 tools), `cli/` (`MxTCli` + `CliContext`), `Main.kt`, PCAN-Basic JNI wrapper (`src/main/java/peak/can/basic/`); `src/screenshots/kotlin/ScreenshotHarness.kt` lives in a dedicated `screenshots` source set excluded from packaged JARs/installers |

## Data Loop and State Ownership

```
ProjectStore (car.json) ──► AppProjectController ──► StoreCalibrationRepository
        ▲                           │                 (stateless parsers on IO scope)
        │                           │                           │
        │                    StoreCarSettingsRepository         ▼
  car.json writes            StoreProjectWorkspaceRepo    CalibrationState (StateFlow)
  (synchronous, locked)             │                           │
                                    ▼                           ▼
                          Koin AppScope / CarScope ──► ViewModels & Compose Screens
                                                                │
                                                        BinWriteGateway
                                                        (FileBinWriteGateway)
                                                                │
                                                        BinWriter.writeBatch
                                                        (staged, validated, atomic)
                                                                │
                                                        commitCount++ ──► re-parse BIN
```

- **Single source of truth (`ProjectStore`):** All customers, cars, revisions (`R0.bin`..`Rn.bin`), drafts (`draft/R<n>.bin`), definition libraries, map assignments, KFZW switch lists, confirmed calibration strategy (`CarSetup.calibrationStrategy`), numeric settings (`CarSetup.settings`), and ME7/MED17 log header mappings live in `car.json` under the app data directory (`-Dmxt.appDataDir` overrides it in tests).
- **Zero legacy singletons:** All 55 per-car/map/settings `data/preferences/*` singletons, `CurrentProject`, `Drafts`, `ProfileManager`, `LdrpidOptimizerBridge`, and stateful parser collectors are retired. Only `AppUiPreferences` (EULA, disclaimer, file-chooser last directories) and read-only `LegacyPreferencesMigration` (first-start v1/v2 upgrade) touch `java.util.prefs`.
- **Stateless parsers:** `XdfParser`, `BinParser`, `KpHintParser`, `WinOlsCsvParser`, and `A2lParser` expose pure functions. `StoreCalibrationRepository` observes `AppProjectController.openCar`, `cars`, `binSelectVersion`, and `BinWriteGateway.commitCount`, merges definitions with priority `XDF > CSV > KP > A2L` ([ADR 0003](adr/0003-definition-sources-merge-by-priority.md)), and parses on a cancellable per-repository coroutine scope.
- **Per-car ViewModels and Koin scopes:** Every screen resolves dependencies through `di/MxTKoinBootstrap.kt` (`LocalMxTKoin`, `ProvideCarScope`, `remember*ViewModel()`, `remember*Repository()`). `CarScope` owns per-car `CarSession`, `CarSharedAxisWorkspace`, `ParserLogSessionRepository`, and ViewModel lifecycles.
- **Writes:** All BIN mutations route through `BinWriteGateway` -> `BinWriter.writeBatch` ([ADR 0004](adr/0004-staged-validated-atomic-bin-writes.md)), refusing locked files (R0 and finished revisions), partial overlaps, and unsafe shared-axis edits, updating ME7 checksums atomically in-memory during staging, and returning `ChecksumWriteStatus` directly to the gateway.
- **Headless Agent & CLI:** `MxTAgentEngine` owns its own isolated `ProjectStore`, `DraftService`, `RevisionLogStore`, and `FileBinWriteGateway` and enforces the same `SharedAxisWritePlanner` + `EcuModule.writeTargetPolicy` rules as the desktop UI. `MxTCli` is a thin instance-scoped (`CliContext`) frontend over `MxTAgentEngine`.

## ECU Communication

| Path | Chain |
|---|---|
| CAN (UDS / MED17) | `CanTransport` (`SlcanTransport` or `PcanTransport`) -> `IsoTpTransport` -> `UdsSession` -> `UdsNativeLogger` |
| K-line (KWP2000 / ME7) | `KLineTransport` -> `Kwp2000Session` -> `Kwp2000NativeLogger` |
| External | `Me7LoggerProcess` spawns `ME7Logger.exe` and parses its CSV output |

Screens interact strictly via `LoggerGateway` and `RecordingCoordinator` (which keeps per-car `LoggerManager` instances alive across navigation and guards quit/car-switch while recording).

## Entry Points

| Entry | What it does |
|---|---|
| `Main.kt` | Creates `ProjectStore` + `AppProjectController`, starts Koin with `mxTStoreAppModule`, runs `LegacyPreferencesMigration` on first start, then launches Compose Desktop (`MxTApp`) |
| `agent/MxTMcpMain.kt` | `./gradlew mcp`: stdio JSON-RPC 2.0 MCP server backed by an isolated `MxTAgentEngine` |
| `cli/MxTCli.kt` | `./gradlew cli` / `bin/mxtcli`: one-shot & REPL CLI over `CliContext` + `MxTAgentEngine` |
| `src/screenshots/kotlin/ScreenshotHarness.kt` | `./gradlew screenshots`: renders `MxTApp` into `ImageComposeScene` over a throwaway `ProjectStore` (excluded from production builds) |
