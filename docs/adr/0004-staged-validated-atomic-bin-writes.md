# ADR 0004: BIN writes are staged, validated, round-trip decoded and committed atomically

- Status: Accepted (recorded retroactively 2026-12-14)
- Date: 2026-07-27 (commit 00c56cf8, "transactional binary writes"); the refusal rules date from 2026-11-30 to 2026-12-08

## Context

MxT edits a customer's ECU flash image in place. A wrong byte, a half-written file, or a map edit that silently changes another map's data leaves the owner with a BIN that cannot be told apart from a good one. The history shows the rules growing out of concrete failures:

- `682167e3` blocked all MED17 writes, and `ec2b1473` removed the block: "CRC32 gate was speculative".
- `00c56cf8` made writes transactional ("Repair ... transactional binary writes").
- Bug #15 ("shared axis"): editing one map's breakpoints changes the bytes other maps read. `71636fca`, `73810041` and `5cfb6d2d` added the sharing and overlap refusals.
- `3d10c803` made R0 (the stock BIN) and finished revisions unwritable; MxT writes only into the draft revision.
- Issue #146 (`7a4e1dda`): on Windows the final rename fails while another reader holds the BIN open, so a bulk apply lost writes to the app's own background re-read.
- `9cba6bb7` and `553a8e00` made KP-only maps refuse writes that depend on axes MxT only guessed.

## Decision

All writes go through `BinWriter.writeBatch` (`src/main/kotlin/data/writer/BinWriter.kt:92-122`); `write` is a one-table batch (line 60). A batch either commits in full or changes nothing:

1. **Locked files are refused first.** `Drafts.lockedReason` returns a reason for R0 and for finished revisions (`BinWriter.kt:100-103`, `src/main/kotlin/data/project/draft/Drafts.kt:410-417`).
2. **Every table is checked and encoded** (axis and z-data sizes match the definition, values are finite, axes strictly increase). Every refusal names its table and starts with "Refusing to write '<table>'" (`BinWriter.kt:138-148`, `18f869f2`).
3. **Overlaps are refused.** A write whose changed bytes partly overlap another parsed table's storage at a different address or size is refused with no confirmation path ("there is no safe confirm for a partial overlap", `BinWriter.kt:282-296`, `:298`). A write that changes an axis shared with other maps is refused unless the batch contains every sharer (`BinWriter.kt:353-427`, `SharedAxisWriteRefusedException` at `:38-41`). Screens resolve the second case by building the full batch with `SharedAxisBatch.build` (`src/main/kotlin/data/writer/SharedAxisBatch.kt:25`), which resamples the sharers onto the new breakpoints, and fall back to refusal when a sibling cannot be resampled.
4. **The result is staged in memory** and every table in the batch is decoded back from the staged image with `BinParser.parseToList` and compared with what was requested, in engineering units within the axis quantization tolerance. The KDoc says this "validates equations, addresses, endianness, strides and multi-table interactions together" (`BinWriter.kt:171-188`, `:680-725`).
5. **One atomic rename commits.** The staged bytes go to a temp file beside the BIN, are forced to disk, and replace the BIN with `ATOMIC_MOVE`; a failed write leaves the BIN unchanged (`BinWriter.kt:728-752`, `:790-792`). On a held file the same staged image is retried for up to 5 s with backoff, then the write fails with a message that the BIN was not changed (`BinWriter.kt:760-788`, `:795`).
6. **Checks are available without writing.** `checkBatch` and `changedCellCount` run the same checks so a dialog can say before the user confirms whether the writer will accept the batch (`BinWriter.kt:69`, `:127`, `3d0b0bee`).

Values are converted back to raw integers with an algebraic inverse of the XDF equation, not a numerical solver ([README.md:304](../../README.md#write-back-equation-inversion), `BinWriter.kt:930`). A value the axis cannot store is refused with its reason, not clamped; `5cfb6d2d` removed the clamp on KFMIOP torque cells ("no longer clamped") and made the screen refuse the write. Writing is not gated by ECU platform (`BinWriter.kt:58`).

## Consequences

- Users see a refusal as text naming the table and the cause instead of a corrupted BIN. Screens must surface it; `5cfb6d2d` fixed several that threw out of `onClick`.
- A correct-looking edit can be refused. `73810041` lists a 404E KFLDIMX workflow write that the new overlap rule refused ("KNOWN OPEN ... rule intentionally not weakened"), and the rule's exemptions were adjusted afterwards (`f067aa56`, `e4c155d0`, `5cfb6d2d`), so which writes are accepted depends on the definitions loaded and on the commit.
- The shared-axis check reads the sharers from `BinParser.mapList`; when no definitions are known it is skipped (`BinWriter.kt:359-366`), so it protects only the maps the screens can see.
- KP-only maps read by the legacy heuristic scan cannot be resampled or axis-synced; the screens refuse with a reason ([ADR 0003](0003-definition-sources-merge-by-priority.md)).
- Windows behaviour differs from macOS and Linux: the retry exists because only Windows fails the rename. Its reproduction test passes on macOS and Linux without the fix and was red only on `windows-latest` (`7a4e1dda`).
- The writer does not correct or recompute ECU flash checksums. `ec2b1473` removed the MED17 block as speculative, and no checksum or CRC code exists under `src/main/kotlin/data/writer/` or elsewhere in the write path (a search of `src/main` for checksum and CRC finds only the K-line frame checksum, the project store's copy verification and the revision log store). Whether the flashing tool is expected to fix checksums is not documented.

Rationale not recorded: why the write path validates by re-decoding the written tables through the parser, and why the staged write plus atomic rename was chosen (`00c56cf8` says only "transactional binary writes"). The commits and comments that introduced the shared-axis and partial-overlap refusals call them an "Admiral rule" or "Admiral-directed contract" without saying what incident led to them.
