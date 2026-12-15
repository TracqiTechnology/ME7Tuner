# ADR 0005: Configuration profiles are `.mxtprofile.json` files that reference maps by name

- Status: Accepted (recorded retroactively 2026-12-14)
- Date: 2026-02-12 (commit 8c86ba0d; renamed from `.me7profile.json` in `7a050d5e`, 2026-03-16)

## Context

A calibration session needs per-car settings that the BIN does not hold: which definition table fills each map slot (KFMIOP, KRKTE, MLHFM and so on), engine constants such as displacement, injector size and cylinder count, and the names of the columns in the user's log files. Different XDF files for the same ECU title the same map slightly differently, and the log column names depend on the logging tool.

`8c86ba0d` introduced `ConfigurationProfile` and `ProfileManager` with a one-line bundled index. Its commit message is empty.

## Decision

A profile is one JSON document, serialized by kotlinx.serialization from the `ConfigurationProfile` data class (`src/main/kotlin/data/profile/ConfigurationProfile.kt:6-22`) and stored in a file named `<name>.mxtprofile.json`.

- **Content.** `name`, `description`, `ecuPlatform` (a string, default `"ME7"`; added in `682167e3` as "profile-level platform binding"), `ecuPartNumbers`, per-slot `mapDefinitions`, numeric settings per workflow (primary fueling, PLSOL, KFMIOP, KFVPDKSD, WDKUGDN, closed and open loop, dual injection), `logHeaders`, `med17LogHeaders` and `multiMapDefinitions`.
- **Maps are referenced by name, not by address.** A slot holds a `MapDefinitionRef(tableName, tableDescription, unit)` (`ConfigurationProfile.kt:26-30`). `ProfileManager.resolveMapRef` resolves it against the merged definitions in five tiers, from exact name, description and unit down to a loose prefix match (`src/main/kotlin/data/profile/ProfileManager.kt:267-313`). The code comment states the aim: "Fuzzy fallback enables profiles to work across XDF variants that use slightly different descriptions or units for the same map (e.g. MBox vs ABox XDFs, vlmspec vs Normal)" (`ProfileManager.kt:318-320`, introduced in `1505ee5e`). A reference that matches nothing leaves its slot empty and is kept as an unresolved reference for the Configuration screen (`UnresolvedRefs`, `ProfileManager.kt:56-59`; `f0fbda1e`).
- **Tolerant reading.** The JSON codec is built with `ignoreUnknownKeys = true` and `encodeDefaults = true`, and pretty-prints (`ProfileManager.kt:66-70`); every field has a default. There is no schema version field.
- **Bundled profiles** are classpath resources under `src/main/resources/profiles/`, listed one per line in `index.txt`; entries must end in `.mxtprofile.json` and a file that fails to decode is skipped silently (`ProfileManager.kt:453-465`). Ten profiles ship, covering the four platforms. `index.txt` also holds a stray first line, `UNKNOWN` (since `1505ee5e`), which the extension filter skips.
- **User profiles** are saved and loaded through file dialogs filtered to `.mxtprofile.json` (`src/main/kotlin/Main.kt:179`, `src/main/kotlin/ui/screens/configuration/ConfigurationScreen.kt:532`).
- **A car owns its setup.** A car records the profile name it applied (`Car.profileName`, `NO_PROFILE`) and its own `CarSetup` copy of map assignments, switch maps and settings (`src/main/kotlin/data/project/ProjectModel.kt:83-94`, `c16746f1`). With no profile recorded, a car gets the first bundled profile of its platform (`ProfileManager.kt:100-104`).

## Consequences

- Profiles are plain text that users can edit, share and attach to bug reports; the calibration data issue template lists `Profile (.mxtprofile.json)` as a contribution type (`.github/ISSUE_TEMPLATE/calibration_data.yml:32`).
- Name-based references let one profile apply to several XDFs, KPs or A2Ls ([ADR 0003](0003-definition-sources-merge-by-priority.md)), at the cost of fuzzy matching. The loose tiers can pick a wrong map, so the resolver refuses to drop a `(MAIN)` or `Gasoline N`/`Ethanol N` qualifier and never lets `KFZW` match `KFZWOP` or `KFZW_UM` (`ProfileManager.kt:279-297`). Same-titled variants, such as the 8-bit and 16-bit KFZW of the 2019 551M XDF, are decided when the slot is read, from the BIN that is loaded (`ProfileManager.kt:255-266`, `26f3645f`).
- Without a version field, the format evolves only by adding fields with defaults. A renamed or removed field is dropped silently by `ignoreUnknownKeys` and a malformed bundled profile disappears without a message.
- `ecuPlatform` is a string compared with the enum entry's name ([ADR 0002](0002-ecu-platform-enum-gates-behaviour.md)).
- The rebrand renamed the extension and the ten bundled files together. File dialogs and the bundled loader accept only the new extension, so a user's `.me7profile.json` file is not offered by either.
- Profile resolution is covered by `src/test/kotlin/data/profile/` (`ProfileResolverMatrixTest`, `ProfileResolutionGuardTest`, `ProfileResolverQualifierTest`).

Rationale not recorded: why profiles are JSON files rather than part of the XDF or the project store, why map slots use name matching rather than addresses, why bundled profiles are listed in an index file, and why there is no format version.
