# ADR 0007: Plug-in ECU modules, pure store-backed persistence, and Koin DI

- Status: Accepted (supersedes [ADR 0002](0002-ecu-platform-enum-gates-behaviour.md))
- Date: 2026-12-14 (commits `4a7fc956`, `4f6d5b43`, `c18090d3`–`5a0098f5`)

## Context

Under [ADR 0002](0002-ecu-platform-enum-gates-behaviour.md), platform differences lived in scattered `when (EcuPlatform)` branches across a single Gradle module, and runtime state was split across 55 process-wide `java.util.prefs` singletons (`*Preferences`), global mutable objects (`CurrentProject`, `Drafts`, `ProfileManager`, `LdrpidOptimizerBridge`), and global parser `StateFlow` collectors (`XdfParser`, `BinParser`, `KpHintParser`, `WinOlsCsvParser`, `A2lCalibrationParser`).

That layout produced cross-family math leakage (e.g., ME7 assumptions running on MED17/MED9/Motronic), cross-car setting leakage, Swing EDT preference-capture races, and tests that required process-wide `GlobalTestStateSnapshot` resets.

## Decision

1. **Multi-module Gradle build with ServiceLoader `EcuModule` SPI (`settings.gradle.kts`):**
   - `:core` holds shared domain models, stateless parsers, `BinWriter`, `ProjectStore`, `DraftService`, `AppProjectController`, `Store*` repositories, `domain.port.*` interfaces, and the `ecu.api.EcuModule` SPI.
   - `:ecu-me7`, `:ecu-med17`, `:ecu-med9`, and `:ecu-motronic` each implement `EcuModule` (`physics`, `mapCatalog`, `logs`, `optimizer`, `simulator`, `workflow`, `writeTargetPolicy`) and register via `META-INF/services/ecu.api.EcuModule`.
   - Each `:ecu-*` module depends only on `:core` (never on sibling ECU modules, Koin, or Compose UI). Root compiles only against `:core` and loads ECU modules at runtime via `EcuModules.forPlatform(platform)` (enforced by `ecu.EcuModuleArchitectureTest`).
2. **Single source of truth in `ProjectStore` (`car.json`) with zero legacy singletons:**
   - All 55 per-car/map/settings `data/preferences/*` singletons, `CurrentProject`, `Drafts`, `ProfileManager`, `LdrpidOptimizerBridge`, `PrefsBridge`, `Legacy*` adapters, and stateful parser collectors are deleted.
   - `XdfParser`, `BinParser`, `KpHintParser`, `WinOlsCsvParser`, and `A2lParser` are purely stateless parsers invoked by `StoreCalibrationRepository` on a cancellable coroutine scope.
   - `java.util.prefs` is restricted strictly to `AppUiPreferences` (app-wide EULA, disclaimer, file-chooser last directories) and read-only `LegacyPreferencesMigration` (first-start v1/v2 upgrade).
3. **Explicit constructor DI in `:core`/`:ecu-*` and Koin `AppScope`/`CarScope` in root (`src/main/kotlin/di/`):**
   - All UI screens, ViewModels, and `Main.kt` talk exclusively through Koin-injected `domain.port.*` interfaces (`mxTStoreAppModule`).
   - `MxTAgentEngine` (MCP & CLI) is fully instance-scoped (`ProjectStore`, `DraftService`, `FileBinWriteGateway`, `EcuModule`) with zero global mutable state (`agent.AgentArchitectureGuardTest`, `di.KoinArchitectureAndCarScopeTest`).

## Consequences

- Adding or evolving an ECU family is isolated inside its `:ecu-*` subproject behind typed `EcuModule` contracts (`EcuPhysicsModel`, `MapWriteTargetPolicy`, `EcuMapCatalog`).
- Every per-car setting, map assignment, KFZW switch list, and log header persists synchronously in `car.json` without EDT capture loops or cross-car leakage.
- Headless tests (`TestCarFixture`, `FakeDomainPorts`) and `MxTAgentEngine`/`MxTCli` run in isolated Koin/store graphs without `GlobalTestStateSnapshot` or `setMapListForTesting`.
- Remaining historical constraint: `Me7LogFileContract.Header.*.header` and `Med17LogFileContract.Header.*.header` are still mutable enum fields synced by `StoreProjectWorkspaceRepository` (and restored on `close()`), slated for removal in favor of immutable header maps passed to log parsers.
