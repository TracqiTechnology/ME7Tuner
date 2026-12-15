# Design system: components

Package `ui.components.tq`, in `src/main/kotlin/ui/components/tq/`. Every component reads its colours and
type from `TqTheme` (see [tokens.md](tokens.md)). Import each by name, for example
`import ui.components.tq.TqPrimaryButton`.

| Component | File | What it is |
|---|---|---|
| `ScreenGround` | `ScreenGround.kt` | Screen background: `bg`, a violet radial glow at the top-right, a 32 px grid of 1 px `grid` lines. `MxTApp` and the two start-up dialogs (`EulaDialog`, `AlphaBetaDisclaimer`) use it; content color defaults to `text`. |
| `Plate` | `Plate.kt` | Card. `PlateVariant` is `Normal`, `Highlighted` (violet border) or `Amber` (amber border). Pass `onClick` to make the whole plate a `Role.Button` with merged text. Default `contentPadding` is 20 dp. |
| `TqPrimaryButton` | `Buttons.kt` | Amber pill, `onAccent` label in `labelLarge` uppercase. 48 dp high, `small = true` for 38 dp. In dark, an amber glow when enabled. Optional `leadingIcon`. A `Role.Button` that carries `text` as its label. |
| `TqOutlineButton` | `Buttons.kt` | Transparent pill, 1 px `outlineBorder`, `text` label. Same sizes and parameters as the primary button. |
| `TqChip` | `Chip.kt` | Tag, 24 dp high (`small = true`: 18 dp), chamfered. `ChipKind` is `Ok`, `Warn`, `Bad`, `Info` or `Neutral`; fill and text come from the matching `ok`, `warn`, `bad`, `info` tokens. |
| `Kicker` | `Kicker.kt` | Small uppercase mono label (`labelSmall`) in `text3`; optional `trailing` slot, for example a tier chip. |
| `StatusDot` | `StatusDot.kt` | 8 dp circle (`size` parameter). `StatusKind` is `Ok` (lime), `Warn` (amber), `Bad` (coral) or `Recording` (violet). Decorative: no semantics. |
| `TqPillField` | `Fields.kt` | Text input pill, 48 dp, 1 px `fieldBorder`. `singleLine = false` grows it with a 24 dp radius. Optional `placeholder`, `leadingIcon`, `trailing`. Editable-text semantics. |
| `TqSearchField` | `Fields.kt` | `TqPillField` with a leading magnifier. |
| `TqSegmented` | `Segmented.kt` | Generic segmented control and sub-tabs: `options`, `selected`, `onSelect`, `label`. The selected pill has a 16 % violet fill. A radio group (`Role.RadioButton`); `optionTag` adds a test tag per option. |
| `TqTabStrip`, `TqTab` | `Tabs.kt` | Horizontally scrolling tab row with a `line` hairline. A tab is at least 44 dp high; the selected one is `text` with a 2 dp violet underline. `Role.Tab`; optional `trailing` badge. |
| `NavRailItem` | `NavRail.kt` | Navigation rail item: at least 40 dp, 16 dp radius, violet 15 % background when selected, optional `icon` and `trailing`. `Role.Tab`. |
| `NavRailSubItem` | `NavRail.kt` | Nested rail item (the car sub-items): mono 12 sp, indented, with a violet 35 % line at its left. |
| `TqNavDefaults` | `NavRail.kt` | `Width` (232 dp) and `ItemMinHeight` (40 dp). |
| `TqTableHeaderCell`, `TqTableCell`, `TqTableRowDivider` | `Table.kt` | Table pieces. Header in kicker style; `numeric = true` right-aligns and uses `monoNumbers`. `TqTableDefaults` holds `CellPadding`, `headerStyle`, `numberStyle`, `rowDivider`. |
| `ChamferShape`, `TqShapes` | `Shapes.kt` | The cut-corner shape (top-left and bottom-right) and the named shapes `Plate`, `Chip`, `ChipSmall`, `Pill`. `ChamferShape` is a `CornerBasedShape`, so it also serves in Material `Shapes`. |

Internal helpers: `UppercaseLabel` (`Labels.kt`) draws text in upper case while keeping the source
string as the accessibility text, so a test that looks for `hasText("Write KFZW")` still finds a button
that draws "WRITE KFZW". `pillGlow` (`Glow.kt`) draws the soft glow behind a pill.

## Semantics contract

- Buttons, tabs, segmented options and nav items expose a role (`Role.Button`, `Role.Tab`,
  `Role.RadioButton`) and carry their label, so tests select them by label text.
- Kickers, chips and button labels keep their source string as semantics text even though they draw
  upper case.
- `TqSemanticsTest` (`src/test/kotlin/ui/components/tq/`) is the executable form of this contract.

## Shared components built on the design system

| Component | File | Notes |
|---|---|---|
| `StabilityBadge` | `src/main/kotlin/ui/components/StabilityBadge.kt` | `StabilityLevel.BETA` draws `TqChip("BETA", ChipKind.Warn)`, `ALPHA` draws `TqChip("ALPHA", ChipKind.Bad)`, `STABLE` draws nothing. `compact` selects the small chip. |
| `EulaDialog`, `AlphaBetaDisclaimer` | `src/main/kotlin/ui/components/` | Dialogs composed from the tq components. |
| `MapTable`, `MapAxis` | `src/main/kotlin/ui/components/` | Map editing tables; colours through `TqTheme`. |
| `LineChart`, `ScatterPlot`, `HeatmapChart`, `ContourChart`, `TimingCharts` | `src/main/kotlin/ui/components/` | Charts; axis and grid colours come from the composition's tokens, not from process state (`ChartThemeScopeTest`). |
| `WriteStatusLine`, `BoundedWriteStatusLine` | `src/main/kotlin/ui/components/` | Status line next to a Write button; shows the writer's refusal reason on error. |
| Optimizer screen styling | `src/main/kotlin/ui/screens/optimizer/OptimizerStyle.kt` | The reference for a screen built only from the design system: it holds no token, font or component of its own and defines `OptTone` (`Ok`, `Warn`, `Bad`, `Info`, `Neutral`) over the tq tokens. |
