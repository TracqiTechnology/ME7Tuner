# Architecture rules

Rules every change keeps, taken from the code at `master` `0fb67cba` (2026-12-14) and from the documents named in the Source column. Reviewers cite them by ID. The structure they describe is in [ARCHITECTURE.md](ARCHITECTURE.md); the reasons behind them are in [adr/](adr/README.md).

A rule is **checked** when a test or CI job fails on a violation, **enforced at runtime** when the code refuses the operation, and **convention** when only review catches it. A rule the code breaks is listed with its issue; none of the rules below is broken today.

## Layering

Checked by `src/test/kotlin/architecture/LayeringTest.kt`, which reads the source text of `src/main/kotlin` and runs in `./gradlew test` (every pull-request run). Each failure names the file, the line and the rule. There is no baseline.

| ID | Rule | Source | Status |
|---|---|---|---|
| L1 | `cli` is headless: it imports nothing from `ui` and no Compose, Skia, Swing or AWT. | `cli/MxTCli.kt:20-26` ("without the Compose GUI") | Checked; holds |
| L2 | `data` and `domain` do not import `ui` or any Compose, Skia or Swing type. | Observed: no such import exists. No document states it. | Checked; holds |
| L3 | `ui`, `domain` and `cli` write no bytes to a file themselves (`RandomAccessFile`, `FileOutputStream`, `FileChannel`, `ATOMIC_MOVE`, `Files.write(`, `.writeBytes(`, `.outputStream()`). BIN bytes change only inside `BinWriter`. | [ADR 0004](adr/0004-staged-validated-atomic-bin-writes.md); [doc-map.md](doc-map.md) ("BIN writes go through `BinWriter.writeBatch` only") | Checked; holds |

What is not a rule, so nothing checks it:

- **`data` and `domain` may import each other.** 21 `domain` files import 31 `data` names (log contracts, `TableDefinition`, `BinWriter`) and 11 `data` files import 17 `domain` names (`Map3d`, optimizer and simulator types). `Kfvpdksd.kt` and `BinWriter.kt` import each other's package. No document orders the two.
- **Screens use `data` and `domain` directly.** There is no ViewModel layer; a screen collects `BinParser.mapList` and the `*Preferences` objects and calls calculators and `BinWriter` itself.
- **`java.awt` outside `ui` is allowed.** `data/project/CurrentProject.kt` uses `java.awt.EventQueue.invokeLater`, and `AwtFileChooser` and the map grids use AWT inside `ui`. L1 forbids AWT only in `cli`.

## The write path

All of these hold in `BinWriter` (`data/writer/BinWriter.kt`) and are enforced at runtime; a violation is a refused write, not a corrupted file.

| ID | Rule | Source |
|---|---|---|
| W1 | Every change to a BIN's bytes goes through `BinWriter.write` or `writeBatch`. `write` is a one-table batch. Creating a BIN by copying is separate: `ProjectStore.copyVerified` (SHA-256 checked) and `Drafts.create`. | ADR 0004; `BinWriter.kt:60`, `:98` |
| W2 | R0 (the stock BIN) and finished revisions are never written; MxT writes only into the draft revision. | ADR 0004; `Drafts.lockedReason` (`Drafts.kt:410`), called at `BinWriter.kt:101` |
| W3 | A batch commits in full or changes nothing: checked and encoded, then staged in memory, decoded back and compared, then replaced by one atomic rename. | ADR 0004; `BinWriter.stageBatch`, `replaceAtomically` |
| W4 | A write that partly overlaps another table's storage, or changes an axis shared with maps outside the batch, is refused. | ADR 0004; `SharedAxisWriteRefusedException` |
| W5 | A value the axis cannot store is refused with its reason, never clamped. | ADR 0004 |
| W6 | Every refusal names its table and starts with `Refusing to write '<table>'`. | ADR 0004; `BinWriter.kt:102`, `:144` |
| W7 | The write does not depend on the ECU platform. | ADR 0002, ADR 0004; `BinWriter.isBinWriteSupported()` returns `true` |

Convention: a screen resolves its write target with `binWriteStatusToDraft` (`ui/components/DraftWriteTarget.kt`) or `Drafts.resolveWriteTarget()` and passes the draft BIN. `SignalChainView.kt` and `FuelTrimScreen.kt` call `resolveWriteTarget()` directly. W2 refuses a locked file even if a caller passes the wrong one.

## Data and state

| ID | Rule | Source | Status |
|---|---|---|---|
| D1 | Platform differences are expressed by the `EcuPlatform` enum: tab sets, label overrides, log contracts. A new family means revisiting every `when` on it (41 files reference `EcuPlatform`). | ADR 0002; `EcuPlatform.kt:3-12` | Convention |
| D2 | Definitions from XDF, CSV, KP and A2L merge with priority XDF > CSV > KP > A2L. A table is taken from the highest source that has its name. | ADR 0003; `BinParser.mergeDefinitions` | Enforced by `BinParser` |
| D3 | The published map list belongs to the files it was decoded from; choosing another BIN or definition file drops the old maps at once. | ADR 0003; `BinParser.kt:66-81`, `:91-105` | Enforced by `BinParser` |
| D4 | `BinParser.mapList` is the only source of decoded maps for screens. `setMapListForTesting` and `setTableDefinitionsForTesting` are `internal` test hooks. | `TESTING.md` "The end-to-end recipe"; `BinParser.kt:285`, `XdfParser.kt:199` | Convention; no replay test calls them |
| D5 | Profiles reference maps by name, never by address. The profile JSON is read tolerantly (`ignoreUnknownKeys`) and has no version field. | ADR 0005; `ConfigurationProfile.kt`, `ProfileManager.kt:66-70` | Convention |
| D6 | Parser collectors start once, in `Main.main()` (`XdfParser`, `A2lCalibrationParser`, `BinParser`, `KpHintParser`, `WinOlsCsvParser`). | `Main.kt:46-50` | Convention |

## Tests

Stated in [CLAUDE.md](../CLAUDE.md) and [TESTING.md](../TESTING.md); the tiers and commands are there.

| ID | Rule | Status |
|---|---|---|
| T1 | A bug-fix test fails on the pre-fix code for the bug's reason: `scripts/verify-test-catches-bug`. | Checked by the `verify-test-catches-bug` job in `pull-request.yml` |
| T2 | End-to-end tests live under `src/test/kotlin/replay/`, extend `replay.ReplayTestBase`, and load real files through the app wiring. | Convention |
| T3 | Expected values come from the spec, hand derivation or captured real data, never from MxT's own parser, writer or maths. | Convention |
| T4 | MED17 test data is private: access it only through `support.PrivateTestData` or `@RequiresPrivateTestData`, and never commit it. | Convention |
| T5 | Test-only tasks make no `src/main/` changes. | Convention |

## Changing a rule

Add or change a layering rule in `LayeringTest.kt` and here in the same commit, with a deliberate violation that shows the test failing. A new architectural decision gets an ADR that supersedes the old one ([adr/README.md](adr/README.md)).
