# ADR 0003: Map definitions merge from four sources by fixed priority

- Status: Accepted (recorded retroactively 2026-12-14)
- Date: 2026-03-17 (commit 46d3910f)

## Context

A BIN file carries no map names, addresses or scaling. MxT needs a definition file that says where each map lives and how to decode it. The first source was a TunerPro XDF, which the README describes as the "primary source" and as implemented in full ([README.md:258](../../README.md#xdf-format-support)). Other tools describe the same maps in other formats:

- WinOLS CSV exports,
- WinOLS `.kp` files, a proprietary binary container that was reverse engineered ([technical/me7/me7-kp-format.md](../../technical/me7/me7-kp-format.md)),
- DAMOS A2L files, which also feed the A2L to ECU generator ([technical/a2l-ecu-pipeline.md](../../technical/a2l-ecu-pipeline.md)).

## Decision

Every source is converted to the same `TableDefinition` (`src/main/kotlin/data/parser/xdf/TableDefinition.kt`) through an adapter (`KpDefinitionAdapter`, `WinOlsCsvDefinitionAdapter`, `A2lCalibrationParser`), and `BinParser.mergeDefinitions` combines them with the priority XDF > CSV > KP > A2L (`src/main/kotlin/data/parser/bin/BinParser.kt:224-269`):

- Across sources, a table is taken from the highest-priority source that has its name (compared lowercase); a lower source only fills gaps.
- Within one source, entries are deduplicated by the (name, description, z-unit) triple, so an XDF that defines several variants under one title keeps each variant (`BinParser.kt:241-262`).
- Any one source is enough to read and write a BIN. `46d3910f` made KP a source that can "serve as a standalone definition source for reading/writing BIN files without an XDF"; `0ed7273a` added A2L, whose KDoc says it "allows MED9 users to load a binary + A2L without needing an XDF file" (`BinParser.kt:226-227`).
- Calibration screens read the merged list. Before `553a8e00` five of them read XDF definitions only, so with a BIN plus a KP or A2L their map pickers were empty while the reader and writer used the merged list.
- The published map list is tied to the files it was decoded from. Choosing a different BIN or definition file drops the old maps at once and discards a parse that finishes for a file no longer selected (`BinParser.kt:66-81`, `ec8bf016`).
- A KP map whose record is not a counted v2 record is read by a heuristic scan and carries `TableDefinition.kpAddressNote = true`; maps from counted records clear it (`TableDefinition.kt`, `9cba6bb7`). The writer paths that would resample such a map refuse (`refuseUnreliableKpResample`, `src/main/kotlin/ui/screens/kfzw/KfzwScreen.kt:250`, `:740`; `src/main/kotlin/ui/screens/kfmiop/KfmiopScreen.kt:315`).

## Consequences

- Coverage differs by source, and the README records it: about 393 maps in a typical XDF against about 90 with an address in a legacy KP, with scale and byte-order caveats for the legacy KP reader ([README.md:352-388](../../README.md#kp-vs-xdf-vs-csv-coverage)). The ordering follows that coverage, but no document states that coverage was the reason for the order.
- A definition's origin changes what is safe. The write path trusts a definition only as far as its source allows ([ADR 0004](0004-staged-validated-atomic-bin-writes.md)).
- Profiles refer to maps by table name, so they survive a change of definition source if the names match ([ADR 0005](0005-mxtprofile-json-configuration-profiles.md)). Cars record which of XDF, KP, A2L and CSV they were set up with (`CarDefinitions`, `src/main/kotlin/data/project/ProjectModel.kt:20-30`).
- The XDF parser implements the format as reverse engineered, not from a specification; the README lists the unsupported features (`XDFPATCH`, `XDFFLAG`).

Rationale not recorded: why this priority order, as opposed to letting the user pick a source per map; why XDF is authoritative when sources disagree.
