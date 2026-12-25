# UI Canonical Registry

**Law tier:** Open to amendment, except clauses marked Foundational

**Status:** ACTIVE 2026-05-02. Project-root governing document.
**Governs:** the visible surface of Vox — every Composable under `ui/screens/` and `ui/components/`, every theme token under `ui/theme/`, every canonical visual element.
**Relationship to Geometric Canon:** the Geometric Canon (`Doctrine/geometric_canon.md`) governs **dimensional sizing** (`VoxDimensions`, screen-class buckets, constraints II.1–II.6). This registry governs **component canon** — *which* canonical Composable, glyph, color, and aesthetic treatment must be used at *which* surface. The two are complementary: Geometric Canon answers "how big," this registry answers "which form."
**Audit binding:** Drift from any law in this document is a P1 finding minimum.

---

## Conventions

- **Citation form:** `registry.<section><number>` — e.g., `registry.H1`, `registry.C3`. A clause ID may carry a suffix: a letter (`registry.T1a`, `registry.B2a`), a decimal (`registry.M1.1`) or a hyphenated qualifier (`registry.H4-rm`, `registry.H4-audit`). Distinct namespace from `charter.*`, `queue.*`, `diag.*`. Retired IDs, and labels that code cites but that no longer head a clause, are listed in the ID index at the foot of this file.
- **Namespace letters:** `H` Header • `A` Aphorism • `E` Empty-state • `V` Voice • `B` Back affordance • `N` Navigation bar • `T` Track row • `C` Color tokens • `D` Dialog • `P` Chip • `S` Spacers • `M` Markers + lux underline • `O` Ornament • `L` Layout / Reflow • `K` Checkbox, switch and slider • `F` Figures.
- **Status notation per law:**
  - **CANON** — the law as written is binding. New code must comply; drift is a P1 minimum.
  - **DECLARED** — the law records what is already canonical in code; included so an audit can cite it. Same binding force as CANON.
  - **MIGRATING** — drift exists in current `main`. Audit raises drift sites as findings.
  - **PROPOSED** — a change the registry names that has not landed; the clause states what is amended when it lands.
  - **DISCHARGED** — a proposal that has landed; the clause names where it now lives (`registry.P2`).
  - **NO CANON** — the registry does not govern the named form; the clause states what would bring it under canon (`registry.E2`, `registry.T4`).
  - **Foundational** — marks a clause that is not open to amendment (see the Law tier line).

---

## §H — Headers

### registry.H1 — Single header canon (CANON, with hero-framing exception)
There is **one** header form for both screen titles and section headers within a screen. They share typography, glyph, lux underline, and back-affordance integration. The component is `VoxScreenHeader(title, floating, onBack, accent, rowTint, lockAtFloor, trailingContent)`. Reinvention (any local Composable rendering `+ $text +` outside this component) is a P1 finding **except where the hero-framing exception (below) applies**.

**Hero-framing exception (CANON):** Screens whose hero element claims the bulk of vertical canvas (album art, ambient visual, future visual-emphasis surfaces) are permitted to render an **inline header form** instead of `VoxScreenHeader`. The exception is binding ONLY to screens that meet ALL THREE criteria:

1. **Hero claim** — a hero element below the header occupies the dominant share of vertical canvas (e.g., album art whose `artworkFraction` is computed to lie within `[0.55, 1.0]` per the inset-honest budget; the ceiling raised from 0.86 by Geometric Canon Amendment IX, 2026-12-19). The `[0.55, 1.0]` width-fraction range is a portrait-canvas-only numeric proxy for the dominant claim. On the `tablet-landscape` predicate (`isTabletLandscape`, `NowPlayingBudget.kt`), ruling E12 (Geometric Canon Amendment II) suppresses the width-fraction floor entirely, and the honest height-derived solve can sit well below 0.55. The hero claim holds there by the criterion's intent (dominant canvas claim): on a landscape-shaped canvas the artwork is still the dominant VERTICAL element by construction.

2. **Affordance redundancy** — header affordances (back, menu, etc.) have a redundant invocation path elsewhere in the UI (gesture, alternative entry point), so degrading their touch-target floor is acceptable.
3. **Row-height conflict** — `VoxScreenHeader`'s row chrome (Material 48dp `IconButton` floor per `registry.B2` + `voxDims.spacerSm` internal padding) would compromise the hero's vertical canvas claim and produce visible misalignment between the title text and 48dp-tall affordance buttons in the same row.

Inline form follows `registry.H3` typography (labelLarge + SemiBold + letterSpacing=4.6.sp + shadow), `registry.H5` lux underline (`fillMaxWidth(0.3f) × 1.dp` horizontal gradient as a sibling Box), and `registry.B2` IconButton sizing **with the explicit narrow exception of `.size(28.dp)` permitted on hero-row IconButtons** to keep the row tight to the inline header's ~28dp natural height. The 28dp touch target degradation is the doctrinal cost the exception accepts. The row sits 8dp below the status bar (`HEADER_TOP_INSET_DP`) and is inset 8dp at each side of the screen, so the two 28dp buttons stand 8dp from the top and from their screen side with their whole boxes within their parents' bounds (Geometric Canon Amendment IX, extension of 2026-12-20).

**On the `tablet-landscape` predicate (Geometric Canon Amendment IV, Lever G)** the inline header ROW is not rendered at all — no wordmark, no lux, no reserved height — and the two hero-row affordances (collapse chevron, `AmbientStyleMenu`) float in the pager Box's top corners at 28dp over the `registry.H12` scrim. Criteria 1 and 2 hold there; criterion 3 is vacuous, since with no row there is no row-height conflict and a floated control reserves zero height at 28dp or at 48dp. The 28dp size is CARRIED on the predicate for continuity with the off-predicate row (one `CollapseChevron` body for both homes), not licensed by the exception's criteria.

**Canonical example:** `NowPlayingScreen` "+ VOX MACHINA +" — chevron (CenterStart) + inline `+ VOX MACHINA +` Text (Center) + `AmbientStyleMenu` (CenterEnd), all in a single `Box(fillMaxWidth)` with sibling lux underline `Box` below. Both `IconButton`s use `.size(28.dp)`. Total header height ~28dp; buttons and text glyphs vertically aligned at the same y-axis. (`AmbientStyleMenu` also hosts the Share entry first, then the Sleep Timer entry, at the top of its DropdownMenu; it is not ambient-picker-only, and the name is kept.)

**Doctrinal rule:** new hero-framing screens MUST satisfy all three criteria above before invoking the exception. Mere preference for a smaller header is NOT sufficient. The post-build audit verifies all three criteria for each invoked exception.

**Bottom-bar exception (CANON):** `VoxBottomBar` renders its selected tab's label in the `+ $label +` form (`registry.N1`). It is a navigation label, not a header: no `registry.H3` typography, no `registry.H4` tiering, no `registry.H5` underline. It is not a reinvention under this clause; it is named here so that no other surface takes the form by analogy.

### registry.H2 — Glyph form (CANON)
Header text renders as `+ $title +` — literal `+` glyphs flanking the caller-provided title with single-space gaps. Pass-through casing: caller decides upper/lower/mixed; the component does not transform.

### registry.H3 — Typography canon (CANON)
- Base family: `MaterialTheme.typography.labelLarge` (nominal 14sp)
- `fontWeight = FontWeight.SemiBold` — strengthens visual hierarchy across all buckets
- `letterSpacing = 4.6.sp` — canonical Tier 0 spacing
- `Shadow(color = MatteBlack, offset = Offset.Zero, blurRadius = 12f)` (Compose `Shadow` takes `Float` pixels, not `Dp`)
- `color = WarmWhiteAccent` (default; `accent` parameter overrides per `registry.H6`)
- `textAlign = TextAlign.Center`
- **Tier 0 fontSize is a range** `[headerFontSizeFloorSp.sp, headerFontSizeCeilingSp.sp]` bucketed per `VoxScreenClass` (Compact: 14–16sp, Regular: 14–20sp, Large: 14–22sp). The greedy-upward search selects the largest size that fits at canonical letterSpacing 4.6.sp within the available width. The floor (14sp) is fixed across all buckets; the ceiling grows with screen width. **See `registry.H4` for the full algorithm.** This range applies **only inside `VoxScreenHeader` / `resolveHeaderTypography`**; in-list `labelLarge` text (track titles, etc.) uses `labelLargeDeltaSp` — a distinct mechanism.

### registry.H4 — Universal tiered fallback with greedy-upward Tier 0 (CANON)
The component measures the rendered string and selects typography in two phases:

**Phase 1 — Intra-Tier-0 greedy-upward size search:**
A candidate list `(sizeSp, measuredWidthPx)` is built from `voxDims.headerFontSizeCeilingSp` down to `voxDims.headerFontSizeFloorSp`, strictly descending. The first (largest) candidate whose `measuredWidthPx ≤ availableWidthPx` wins at Tier 0. The discriminator is **measurement, not caller-declared kind** — the same physics governs fixed labels (`+ LIBRARY +`) and proper-noun titles (`+ ${album.albumName} +`).

**Phase 2 — Inter-tier cascade (only when all Tier 0 candidates overflow):**

| Tier | Treatment | Floor |
|---|---|---|
| **0** | Canonical typography (`letterSpacing = 4.6.sp` + `blur = 12f`), fontSize from greedy-upward search within `[headerFontSizeFloorSp.sp, headerFontSizeCeilingSp.sp]` per `registry.H3` | — |
| **1** | Long-name typography (`letterSpacing = 2.sp` + `blur = 8f`), floor size | `2.sp` is the **hard letterSpacing floor** — no further compression below this; characters collide. |
| **2** | `Modifier.basicMarquee(iterations = Int.MAX_VALUE)` at canonical typography | — |
| **3** | Caller-side restructure (title moves to its own row; chrome relayouts) | Last resort, requires doctrinal amendment |

**`lockAtFloor` parameter:** when `true`, skips both greedy search and inter-tier cascade and returns the floor size at Tier 0. Required for two doctrinal cases:

1. **In-list section dividers** — preserve uniform visual rhythm so adjacent dividers within the same screen do not vary in size based on their text length. Callsites: `LibrarySectionHeader`, `PlaylistSectionHeader`, `SettingsSectionHeader`, `PlaylistListScreen` "SMART" / "MY PLAYLISTS".
2. **Subtle-anchor headers** — screen titles whose role is to anchor the screen quietly rather than claim canvas. The header is chrome that frames a hero element (album art, ambient visual); growing the header at the expense of the hero subverts the screen's focal hierarchy. *(Reserved category — currently no `VoxScreenHeader` callsites. `NowPlayingScreen` invokes the `registry.H1` hero-framing exception instead; see the hero-framing note below.)*

**Doctrinal rule: new callsites in either category MUST pass `lockAtFloor=true`. The Grep audit is a detective check; this parameter contract is the preventive forcer.** `lockAtFloor` short-circuits before `reduceMotion` is consulted.

**Hero-framing note:** on `NowPlayingScreen`, even with `lockAtFloor=true`, the component's row chrome (Material 48dp `IconButton` floor + `voxDims.spacerSm` internal padding) compromises the hero canvas and produces visible misalignment. NowPlaying therefore invokes the **`registry.H1` hero-framing exception** and renders an inline header form (28dp `IconButton`s + inline Text + sibling lux Box). `lockAtFloor` remains correct for category 1 (in-list section dividers) and any future category-2 surface where the hero-framing criteria do NOT apply.

**Candidate-list precondition:** the candidate list must be strictly descending by `sizeSp`. A violation throws `IllegalArgumentException` at composition time — this is intentional; bucket misconfiguration must crash loudly, not silently degrade.

**Invariants:**
- No truncation, no ellipsis, no soft-wrap on any screen-class bucket at font scale 1.0, the only font scale in every window of the Engine (`registry.L8`) (except per `registry.H4-rm`).
- letterSpacing never drops below `2.sp` regardless of measurement pressure.
- The component picks the lowest tier that fits and renders deterministically — no continuous interpolation between tiers or sizes.

### registry.H4-rm — Reduce-motion fallback (CANON)
When reduce-motion is on (the signal below), Tier 2 (marquee) yields to **Tier 1 + ellipsis**. This is a documented accessibility-versus-aesthetic yield: some long titles will truncate for reduce-motion users. Audit flags reduce-motion truncations per case for surface review.

**Implementation note (canonical signal):** Android's `AccessibilityManager` exposes no reduce-motion flag on its public API. The canonical signal is three-key, any-zero: reduce-motion is on when any of `Settings.Global.WINDOW_ANIMATION_SCALE`, `TRANSITION_ANIMATION_SCALE` or `ANIMATOR_DURATION_SCALE` is `0f`. The keys do not move together on every build, so a single-key read can miss the setting. Read the signal through `rememberReduceMotion()` (`ui/util/LocalReduceMotion.kt`) or `LocalReduceMotion.current` where it is provided, never through an inline `Settings.Global.getFloat` read. `LocalAccessibilityManager.current` is not the signal.

### registry.H4-audit — Escalation flagging (CANON)
Audit adds a check: any title that escalates **past Tier 1** on any canonical screen-class bucket is **flagged for advisory review** — not a finding by itself (escalation is permitted), but a signal that says "this title is reaching marquee on Compact; is the bucket math sound, or is the label genuinely too long for this surface?" Recurrent escalations on a fixed label argue for a Tier 3 amendment; on a proper-noun title, they're expected and acceptable.

### registry.H5 — Lux underline (CANON)
Every header instance, at every depth (screen title or section header), renders a lux underline below the title. Underline shape:
- `Box.fillMaxWidth(0.3f).height(1.dp)`, centered horizontally
- `Brush.horizontalGradient(listOf(WarmWhiteAccent.copy(alpha = 0f), WarmWhiteAccent.copy(alpha = 0.5f), WarmWhiteAccent.copy(alpha = 0f)))`
- Spacer above: `2.dp` (sub-bucket sentinel; not bucket-driven).
The accent color of the gradient follows `registry.H6` when `accent` is non-default.

### registry.H6 — Header accent (CANON)
The header accepts `accent: HeaderAccent = Neutral` with the enumerated set:
- `Neutral` → `WarmWhiteAccent` (text and lux gradient)
- `Fidelity` → `BadgeBitPerfect` (text and lux gradient) — for sections/titles grouping bit-perfect content
- `Warning` → `WarningAmber` (text and lux gradient) — for sections/titles flagging unavailable / error / warning state

`Fidelity` and `Warning` resolve to distinct hexes — `Fidelity` paints `BadgeBitPerfect` (`0xFFFFA000`), `Warning` paints `WarningAmber` (`0xFFFF6D00`) after the alias break (`registry.C2`). The two are visually distinguishable; context (the title text itself) further disambiguates.

### registry.H7 — Floating posture (CANON)
The header is **non-floating by default** (scrolls with content). The single exception is the Codex screen, which sets `floating = true` (sticky/overlaid). No other screen sets `floating = true` without doctrinal amendment.

### registry.H8 — Back affordance integration (CANON)
The back affordance is rendered **in-line with the title** — same horizontal row, title centered, back glyph at `Alignment.CenterStart`, lux underline beneath the shared row. The back glyph is omitted when `onBack` is `null` (root destination). For the back-glyph shape, see `§B`.

**Affordance clearance:** clearance is **symmetric** whenever any affordance is present. The two cases:

| Any affordance present? | Title padding | `availableWidthPx` reduction |
|---|---|---|
| No (`onBack == null && trailingContent == null`) | none — title fills full row | 0 |
| Yes (`onBack != null` OR `trailingContent != null` OR both) | `padding(horizontal = 48.dp)` | −96.dp |

The 48.dp on each side reserves space for the back glyph (`CenterStart`) and/or trailing slot (`CenterEnd`) regardless of which side is occupied. The 48.dp on the unoccupied side is "phantom clearance" — required so the title's content area is symmetric relative to the `BoxWithConstraints` center. When the content area is symmetric, `TextAlign.Center` produces **visual** centering on the box.

Tier resolution subtracts the full 96.dp from `constraints.maxWidth` whenever any affordance is present. Caller-side Box overlay patterns for trailing affordances (AdvDiag, PlaylistDetail) migrate to the `trailingContent` slot — see `registry.H13`.

### registry.H9 — Vertical spacing (CANON)
- Top inset: caller's responsibility (typically `WindowInsets.statusBars` or a `Scaffold` padding parameter); the component itself does not add status-bar spacing.
- Below the lux underline before content begins:
  - **Screen-title header** (top-of-screen, navigation destination): `voxDims.spacerLg` — generous breathing before content begins.
  - **In-screen section divider** (in-content section header used as a list/scroll divider, e.g., `SettingsScreen.SectionHeader` for FIDELITY PATHS/OUTPUT AND VOLUME/LIBRARY/DISPLAY/SCROBBLING/ABOUT): `voxDims.spacerSm` — denser context, smaller breathing before section content. Section dividers serving the same scroll context as adjacent content read more naturally with the smaller token; `spacerLg` would create visual discontinuities that fight the scroll register.
- Inside the header (between title row and lux underline): `2.dp` per `registry.H5`.

### registry.H11 — Section row tint (specialization, CANON)
A header may opt into a **section row tint** — `DimWhite.copy(alpha = 0.05f)` background filling the header row — when the header marks the beginning of a grouped section within a list (e.g., `PlaylistSectionHeader`). The tint is parameterized as `rowTint: Boolean = false` on `VoxScreenHeader`. Default off; on for in-list section dividers grouping content.

### registry.H12 — Title-on-image contrast posture (CANON)
When a screen header renders **above an image surface that may bleed light tones into the title's bounding region** (canonical case: NowPlaying with album-art bleed-through), the canonical `Shadow(MatteBlack, blurRadius = 12f)` from `registry.H3` is insufficient — light album art produces a dark-shadow-on-light-background mush that reduces legibility.

**Resolution:** the screen renders a **structural scrim** behind the title region — a darkening gradient (`MatteBlack.copy(alpha = 0.45f)` fading to transparent over ~80.dp downward from the screen top). The shadow then plays against a known dark color regardless of underlying image content. The scrim is part of the screen's composition, not the header component — `VoxScreenHeader` is image-agnostic; callers that render over images install the scrim themselves.

**Sites bound by this law:**
- NowPlaying — large album-art surface; scrim mandatory.
- Any other screen that renders a screen header over a full-bleed image.

Sites NOT bound: any screen whose header is on a flat dark scaffold (Library, DSP, Codex, Settings, etc.) — the canonical shadow alone suffices.

### registry.H13 — Trailing affordance slot (CANON)
`VoxScreenHeader` accepts an optional `trailingContent: (@Composable () -> Unit)?` slot rendered at `Alignment.CenterEnd` of the title row. When non-null (or when `onBack` is non-null), the title text receives `Modifier.padding(horizontal = 48.dp)` per the **symmetric clearance rule** (`registry.H8`). The 48.dp on each side ensures the title's content area is centered on the `BoxWithConstraints` — `TextAlign.Center` then produces visual centering on the box, not just content-area centering. Caller-side Box overlay patterns (AdvDiag, PlaylistDetail) migrate to this slot. Trailing affordances are typically `IconButton` or `DropdownMenu` triggers; the slot's `CenterEnd` alignment guarantees they sit at the row's trailing edge regardless of title length.

---

## §A — Aphorism

### registry.A1 — VoxAphorism (CANON)
The component is `VoxAphorism(text)`. Reinvention is a P1 finding.

### registry.A2 — Glyph form (CANON)
Aphorism text renders as `+ +  $text  + +` — doubled `+` flanking, **two-space** inner gap on each side. Pass-through casing.

### registry.A3 — Typography (CANON)
- `MaterialTheme.typography.bodyMedium` — base style; `fontSize` is permitted to **auto-shrink** within the range `[bodyMedium.fontSize × 0.55, bodyMedium.fontSize]` to satisfy the single-line-fit rule below
- `color = DimWhite.copy(alpha = 0.5f)`
- `textAlign = TextAlign.Center`
- No letterSpacing override, no shadow
- **Single-line fit** — aphorism renders on ONE line. `maxLines = 1` and `softWrap = false` are mandatory. If the rendered glyph string `"+ +  $text  + +"` overflows the modifier-provided width at base `bodyMedium`, fontSize auto-shrinks in 0.5sp decrements down to the floor `bodyMedium.fontSize × 0.55`. At the floor, if overflow persists, the text clips (no ellipsis) — chosen over visible wrap-into-broken-`+`-fragment which reads as broken layout. Wrapping is forbidden in all cases. The shrink is invisible at typical pool entry lengths; only the longest aphorisms on Compact widths incur it.
- **Pool-entry soft cap** — DOCTRINAL_APHORISMS pool entries SHOULD stay under ~60 prose characters to remain clip-free at Compact 355dp / fontScale 1.0. Above this, the floor-clip path becomes reachable.

### registry.A4 — Usage (CANON)
Aphorism is **flavor text** — low-key ambient prose in a populated UI moment (e.g., NowPlaying's `the machine awaits your input` when no track is loaded; AdvancedDiagnostics's rotating mechanical thoughts). Aphorism is **not** an empty-state indicator (see `§E`); the registry distinguishes flavor in a populated moment from missing content.

---

## §E — Empty-state

### registry.E1 — Library empty-state (DECLARED, library-private)
The Library screen's empty-state composition is canonical **for Library only**. Other empty-state surfaces (search results, empty playlist, empty codex chapter, etc.) design their own treatment per surface. The Library locked shape:
- `♪` glyph (`♪`), `MaterialTheme.typography.headlineMedium`, `color = DimWhite.copy(alpha = 0.3f)`
- Spacer `voxDims.spacerMd`
- Title text `"Silence holds."` — `bodyLarge`, `SoftWhite`, centered
- Spacer `voxDims.spacerSm`
- Body text — `bodyMedium`, `DimWhite`, centered
- Optional `TextButton` CTA — `WarmWhiteAccent` text

Lives at `EmptyLibraryState` (`LibraryScreen.kt`). Other surfaces must not reuse `♪` + `"Silence holds."` — those are Library-specific signals.

### registry.E2 — Other empty surfaces (NO CANON for form; §V governs the copy)
Empty-state FORMS outside Library are not governed by this registry. Each surface picks its own treatment. The registry will be amended only if a recurring empty-state shape emerges across multiple non-Library surfaces. The COPY of every empty state, Library included, is governed by §V below (an empty-state line is explanatory text, never a navigation label).

---

## §V — Voice

The register of every user-visible line is fixed by the ROLE of the text, never by the screen it sits on.

### registry.V1 — Role rule (CANON) (Foundational)
- **Navigation is plain.** Screen headers, titles, tab labels, folder and container names, chip labels, sort keys — anything the listener navigates BY — are ordinary words. ("LIBRARY", "Playlists", "Server Playlists", "Albums".)
- **Everything else is elevated.** Explanatory prose, dialog bodies, onboarding and teaching lines, warnings that explain, and BARE FACTS — counts and existential negatives — speak in the Engine's voice. ("No rites have been inscribed." · "The Archives hold no albums." · "The Archives are empty. Tap to scan." · "No vessel has yet borne your work.")
- A line is never elevated because its screen is ceremonial, nor plain because its screen is functional. The role decides.

> **Amendment (2026-11-09):** the two group headings of the Settings fidelity section, **"The Sacred Paths"** and **"The Wayward Paths"**, are elevated by ruling. They name the Engine's two families of path, already met in the Annex and the Codex, and each is followed by a plain-fact line that says what the family requires. §V.V3 is unaffected: both are the Engine's own nouns, not borrowings from the in-world fantasy vocabulary. This is a named exception, not a precedent: every other heading stays plain.

> **Amendment (2026-11-12, R65):** the two visualizer names in the immersive picker, **"The Gilded Standard"** and **"The Great Wheel"**, are elevated by ruling. They are item names under the plain heading "Visualizer". §V.V3 is unaffected: both are plain English, not borrowings from the in-world fantasy vocabulary. This is a named exception, not a precedent.

### registry.V2 — Legibility guard (CANON) (Foundational)
Elevated is not oblique. On an empty or failed surface the FACT lands in the first clause, named in the Engine's nouns, with no metaphor standing in front of it. "The Archives hold no albums." conforms; a line the listener must decode to learn the count does not. Calls to action follow the fact, never precede it.

### registry.V3 — Noun rule (CANON) (Foundational)
In-app vocabulary is the Engine's own — the Archives, rites, vessel, the Engine — and a noun spoken in copy is the noun the listener has already met on that surface. No user-visible line borrows in-world fantasy vocabulary (standing ban). Casual or peasant register is banned in both tiers.

### registry.V4 — Audit seat and open rulings
Every gate that adds or changes a user-visible line classifies each line by role BEFORE judging register. **Ruled (2026-09-11):** status READOUTS beside a control (`StreamingLibraryContent.kt` scan strip: "No servers found" / "1 server discovered" / "Scan failed"; the Library folder-row subtitle "Empty") are navigation-adjacent and stay PLAIN — they belong to clause V1's navigation class, not to explanatory copy. Engine diagnostic strings ("No compatible tracks found. Playback halted.") are diagnostic surface, governed by `diagnostic_surface_charter.md`, not §V.

### registry.V6 — The Codex is whole, in the orthodox creed's voice (CANON) (Foundational)
The Codex is written for and by the orthodox creed: its entries profess the sacred-path disciplines in categorical terms, and the entry on the heretical path carries the confession of the exception. The categorical claims and that confession are one intended structure, not a contradiction. The Codex is judged as a whole, never entry by entry in isolation: a categorical claim about the sacred path is lawful where a sibling entry confesses the exception.


---

## §B — Back affordance

### registry.B1 — Glyph + tint (CANON)
- Glyph: `Icons.AutoMirrored.Filled.ArrowBack` (Material vector, RTL-aware)
- Tint: `SoftWhite`
- Container: `IconButton` (Material default — 48dp touch target, ~24dp visual icon)
- Content description: `"Back"` (literal until i18n doctrine; forward-compat target is `stringResource(R.string.back)`)

### registry.B2 — Touch-target floor (CANON, with two narrow exceptions)
The IconButton's default 48dp touch target is the floor per Geometric Canon constraint II.5. **No per-site `.size(...)` shrinking** of the IconButton container. Visual icon size remains Material default.

**Two narrow exceptions are permitted.** Each is criteria-gated; mere preference for a smaller button is NOT sufficient. The post-build audit verifies all criteria for each invoked exception.

**Exception 1 — Hero-row affordance (28dp).** Permitted on IconButtons living inside the `registry.H1` hero-framing exception's inline header row. Cited from `registry.H1`; the criteria (hero claim + affordance redundancy + row-height conflict) are documented there. Canonical example: `NowPlayingScreen` chevron + `AmbientStyleMenu`, whose 28dp boxes sit 8dp from the top and from their screen side (the header row's inset; on the tablet-landscape predicate, the floating pair's), whole inside their parents' bounds.

**Exception 2 — Inline-data-row affordance (18dp).** Permitted on tertiary informational IconButtons sharing a Row with text data whose baselines must align as a data table. Binding to IconButtons that meet ALL THREE criteria:

1. **Inline data-row** — button shares a Row with text columns (hashes, status labels, monospace identifiers, etc.) whose baselines must align as a tight data table.
2. **Tertiary action** — button is informational (info dialog, expand affordance, soft helper), not primary navigation. The action it triggers has a redundant invocation path elsewhere (alternative diagnostic surface, settings entry, gesture).
3. **Compact-row constraint** — surrounding rows in the same component (sibling rows in the data table) are tight (~14–18dp natural height); enforcing the 48dp floor inflates the row beyond the visual register and offsets the button's label baseline from sibling-row baselines.

Canonical example: `RenderPipelineCard.kt` INTEGRITY stage's `(i)` info IconButton — shares a Row with `Source` / `URB Submission` / `Reconciled` / `Status` data columns; the dialog content is also discoverable via the Sealed Witness diagnostic surface in Advanced Diagnostics. Visual size 18dp + `padding(start = 2.dp)`; touch target 18dp accepted as the doctrinal cost.

**Doctrinal rule:** new callsites invoking either exception MUST satisfy all criteria documented above. The Grep audit verifies every `.size(N.dp)` modifier on an `IconButton` is paired with an inline doctrinal-exception comment citing `registry.B2` and the criteria met.

### registry.B2a — Whole-row-tap diagnostic affordance (DECLARED)
A distinct pattern from `registry.B2`'s undersized-IconButton exceptions: the **whole row is the tap target** (`Modifier.clickable`), and the `(i)` info affordance is a **decorative, non-interactive glyph** (a plain `Icon`, not an `IconButton`, with no touch handler of its own). Canonical site: `AssayReveal.kt`'s `AssayRowStatic` — the source-assay's dense Pipeline-Card-family data rows (fixed `ASSAY_LABEL_COLUMN_DP` = 92dp label column + value + 13dp glyph).

**Touch-target — accepted II.5 deviation.** The row's clickable height is content-driven (text-height + ~2dp padding, sub-48dp at fontScale 1.0), below the Canon II.5 48dp discrete-tap-target floor. This is an **explicitly accepted deviation**, structurally identical to `registry.T1a`'s (`AlbumTrackRow`): the row is full-width (a large horizontal target); a mis-tap opens the adjacent row's info dialog or lands on section whitespace (does nothing) — **non-destructive, non-navigational**. This density trade is deliberate: the assay adopts the Pipeline Card's row language so it reads as a tight table, not a 48dp-per-row list. Because the glyph is decorative (no `IconButton`), `registry.B2` Exception 2's IconButton-sizing framing does not apply — there is no undersized interactive glyph to flag; the affordance is the row. **Not to be re-flagged as a defect.**

### registry.B3 — Position (CANON)
The back glyph is rendered **in-line with the page title** (see `registry.H8`) — `Alignment.CenterStart` of the header row, title centered behind/over via `Box`. The back glyph is **not** stacked above or below the title.

### registry.B4 — System-back gesture (CANON)
`VoxScreenHeader` installs only the visible glyph. `BackHandler` for the system-back gesture is the **caller's responsibility** because nested back-stack layers (selection mode, modal overlays, folder nav) require precedence ordering the header cannot know. Both the visible glyph and the system gesture ultimately invoke the same `onBack` lambda the caller provides.

---

## §N — Navigation bar

### registry.N1 — VoxBottomBar (CANON)
The single canonical bottom-navigation surface is `VoxBottomBar` (`MainActivity.kt`), wrapping Material's `NavigationBar` + `NavigationBarItem`. It is plumbed once at the app root via `Scaffold.bottomBar`.

Its form:
- **Geometry.** The five items sit in one inner `Row` that fills the `NavigationBar`, so each takes a fifth of the width with no gap between items. The bar's reserved height (1dp horizon + 80dp) is unchanged (`registry.L7`).
- **No pill, no ripple.** The indicator is transparent. The press ripple is disabled on the bar's items (`LocalRippleConfiguration provides null`): Material clips that ripple to the indicator's shape, so it would draw the removed pill on every press.
- **Icons.** Library, DSP, Playlists and Settings are solid chamfered vector drawables (`ic_nav_*`) at 26dp; Player is `ic_player_emblem`. Selected icons are `WarmWhiteAccent`; unselected icons are `DimWhite` at alpha 0.62. Behind the selected icon a static radial glow is drawn, never measured: `WarmWhiteAccent` at alpha 0.26 at the centre, 0.08 at 55 %, clear at the edge, 46dp across.
- **Labels.** Tracked capitals in Outfit Regular, from `labelSmall` (lineHeight inherited), sized and tracked per bucket by `VoxDimensions.barLabelSizeSp` / `barLabelTrackingEm` (Compact 8sp / 0.09em, Regular 8sp / 0.18em, Large and up 8.9sp / 0.20em). Unselected labels are `DimWhite` at alpha 0.72. The selected label is `WarmWhiteAccent` in the `+ $label +` form (`registry.H1`, bottom-bar exception). Every label is one line, never wrapped: unbounded in width and centred over its icon, a wide selected label spills evenly into its neighbours' space, and the bucket values keep it 2dp clear of the screen edge and of its neighbours from 320dp up (`registry.L9`). A start padding of one tracking step cancels the trailing letter-spacing. The label slot's content description is the plain tab name.
- **Hairline.** Under the selected label sits the bar form of the lux shape (`registry.M1.3`).
- **EQ active** (`registry.N3`'s `isEqActive`): a 4dp `WarmWhiteAccent` dot sits at the top end of the DSP icon, and an unselected DSP tab's icon and label are tinted `WarmWhiteAccent` at alpha 0.7.

### registry.N2 — Single-source discipline (CANON)
No second `bottomBar = { ... }` site may build its own nav surface. Any future Scaffold that needs a bottom nav must use `VoxBottomBar` or extend it via amendment. Reinvention is a P1 finding.

### registry.N3 — Contextual flags (DECLARED)
`VoxBottomBar` accepts `isEqActive: Boolean = false` and `isPlayerCollapsed: Boolean = false` for context-driven appearance changes. These flags are implementation detail of the single source; the registry does not enshrine them as required behavior. Future shape evolution stays inside the component.

---

## §T — Track row

### registry.T1 — SongItem (DECLARED)
The single canonical track row for catalog browsing (Library / Artist / Playlist) is `SongItem` (`components/SongItem.kt`). All catalog track rows on those surfaces must use it. Reinvention is a P1 finding.

**Album Detail is not a `SongItem` surface:** `AlbumDetailScreen`'s track list is governed by `registry.T1a` (`AlbumTrackRow`, the album-internal index row), because an album-internal index is structurally distinct (ruled 2026-07-02). `SongItem` and `AlbumTrackRow` are the two canonical track-row forms; reinvention of a track row outside these two is a P1 finding.

### registry.T1a — AlbumTrackRow (DECLARED)
The canonical **album-internal index row** is `AlbumTrackRow` (`components/AlbumTrackRow.kt`), shared by the Cantor Obscura panel (ALBUM mode) and `AlbumDetailScreen`'s track list. It is the second canonical track-row form alongside `registry.T1`'s `SongItem`: a track-number-led row (ordinal / marquee title / optional fidelity stamp / duration) **without** the thumbnail + artist columns, which are inappropriate for an album-internal index. Reinvention of an album-index row outside `AlbumTrackRow` is a P1 finding.

**Column zones (single overflow strategy per zone, per `registry.L1`):**
- **Track number** — `Modifier.width(IntrinsicSize.Min)` + `widthIn(min = 20.dp)`, `labelSmall` + `FontFamily.Monospace`, faint (`SoftWhite` α0.5). Fixed monospace width, so multi-digit ordinals (1 / 10 / 148) align without title-column drift. Null `trackNumber` renders blank (no dash).
- **Title** — `Modifier.weight(1f)` + `basicMarquee(Int.MAX_VALUE)`, `bodyLarge`; `SoftWhite` non-playing / `WarmWhiteAccent` playing.
- **Fidelity stamp** (optional, `trackFidelity` param) — intrinsic-width `FidelityStamp`, inline before duration; the `AlbumDetailScreen` source-fidelity use per `registry.C6`. Absent on the Cantor.
- **Duration** — `Modifier.width(IntrinsicSize.Min)` + `widthIn(min = 32.dp)`, `labelSmall`, right-aligned.

**Currently-playing affordance:** color-only (WarmWhiteAccent title via `animateColorAsState`, 150 ms EaseInOutCubic). **No** 3dp accent bar, **no** lux underline (`registry.M1` reserves lux for headers). A deliberate departure from `SongItem`'s 3dp bar.

**`contrastShadow` contract:** the `contrastShadow: Boolean = false` param, when true, applies `Shadow(MatteBlack, Offset.Zero, blurRadius = 12f)` to all text (the veiled-art-scrim contrast floor). The Cantor passes `true`; `AlbumDetailScreen` (flat MatteBlack surface) passes `false`. Callers must **not** combine `contrastShadow = true` with a non-null `trackFidelity` (an unshadowed stamp inside a scrim row); no current caller does.

**Marquee-gate contract:** `marqueeActive: Boolean = true`. Default `true` preserves the Cantor's always-on marquee; `AlbumDetailScreen` passes the debounced `rememberDebouncedMarqueeActive` gate (`registry.T2b`).

**Touch-target — accepted II.5 deviation:** the row's clickable height is content-driven (~34–42 dp at fontScale 1.0 — worst case 34 dp at short-screen Compact/Regular where `spacerXs = 6 dp`), below the Canon II.5 48 dp discrete-tap-target floor. This is an **explicitly accepted deviation** for the album-index row class, consistent with the Cantor `ObscuraTrackRow` precedent that shipped this geometry: the row is full-width (a large horizontal target) in a list of same-type play-track neighbors (a mis-tap selects an adjacent track — non-destructive), and enforcing the floor on the shared row would break the Cantor's byte-behavior parity. Not to be re-flagged as a defect.

### registry.T2 — GhostSongItem (DECLARED)
The single canonical skeleton/loading row is `GhostSongItem` (`components/GhostSongItem.kt`). Loading states for catalog track lists must use it.

### registry.T2b — Track title overflow canon (DECLARED)
The `SongItem` track title uses `Modifier.basicMarquee(iterations = Int.MAX_VALUE)` at canonical typography — infinite horizontal marquee. This is the **catalog-row title fallback**, distinct from `§H` screen-title tiering: catalog rows do not have a Tier 0/1 typography fallback (single typography across all rows for visual rhythm); they go straight from "fits at canonical row width" to "marquees indefinitely." `maxLines = 1`, `overflow = TextOverflow.Ellipsis` is set as the reduce-motion fallback behavior automatically applied by `basicMarquee` when motion is reduced. This self-yield is the catalog-row form; Pipeline / metadata rows gate the marquee explicitly (`registry.L2`, Pipeline / metadata sub-case).

**Scroll-gating:** catalog rows inside a scrollable list MUST gate the marquee on a *debounced* scroll state — suppressed during motion AND for a settle window after the list stops — via `rememberDebouncedMarqueeActive` (`ui/util/MarqueeGate.kt`). This is the sole marquee-gating convention for every catalog-row-bearing scrollable list, across **both** catalog-row forms (`SongItem` and `AlbumTrackRow`, `registry.T1a`): `LibraryScreen`, `ArtistDetailScreen`, `AlbumDetailScreen`, `PlaylistDetailScreen` and `AuguryDetailScreen` call the same shared helper (no hand-rolled copy). The raw `!listState.isScrollInProgress` gate is INSUFFICIENT and forbidden on catalog lists — it must not be reintroduced on any screen: re-arming the marquee on the settle frame swaps `Modifier.basicMarquee` into every visible row simultaneously, a synchronized relayout that preempts the platform stretch-overscroll recede and freezes it — displacing drawn rows from their hit-test rects (tap-decouple defect, field-confirmed Android 12 + 15).

**The `marqueeActive` parameter:** the gate is passed as `marqueeActive: Boolean = true` on `SongItem` and on `AlbumTrackRow`; the default `true` preserves always-on marquee for callers outside a scroll context. Suppression during scroll is a performance discipline, NOT a marquee removal — the at-rest affordance is unchanged. The Cantor's ALBUM-mode `AlbumTrackRow` list remains on the raw always-on default (`marqueeActive` unset) — a latent candidate carried as an obligation.

**Root Playlists tab:** `PlaylistListScreen` derives one shared `rememberDebouncedMarqueeActive` gate from its actual root list state and passes it to manual/folder playlist titles, the Augury disclosure subtitle, and expanded Augury titles/subtitles. These consumers keep `basicMarquee` attached and gate its iterations between `Int.MAX_VALUE` and `0`, preserving text/card measurement and gesture-carrier identity while stopping motion. The settle window is the shared 750 ms. Phase restart is permitted after ordinary scrolling and reorder auto-scroll; export-mode-only changes and non-scrolling reorder retain continuity.

### registry.T3 — Permitted composition wrappers (DECLARED)
A wrapper that delegates to `SongItem` underneath is permitted (e.g., `SwipeToDismissSongItem` in `PlaylistDetailScreen.kt`). The wrapper must call `SongItem`; it must not reinvent the row.

### registry.T4 — Queue-rail row excluded (NO CANON)
`QueueRail` rows are a distinct visual register (queue management) and are **not** governed by `§T`. The queue-rail row form is single-site to `components/QueueRail.kt`; no general reuse expected. If a second queue-like surface emerges, this section is amended.

---

## §C — Color tokens (semantic registry)

### registry.C1 — Semantic categories (CANON)
Every theme color token belongs to **exactly one** semantic category. Cross-category use is forbidden.

| Category | Tokens | Allowed surfaces | Forbidden surfaces |
|---|---|---|---|
| **Background / surface** | `MatteBlack`, `DarkGraphite`, `CharcoalGray` | screen background, surface containers, shadow color | text body, accent, badge |
| **Text** | `SoftWhite` (primary), `DimWhite` (secondary / tertiary / quaternary read-text, drawn on `SoftWhite` at the top two Text Contrast stops — see `registry.C8`; the converted opaque `DimWhite` read-text paired with them reads the C8 lead tier; + interaction-state-conditional & disabled, role-static), `WarmWhiteAccent` (accent / primary affordance) | text, primary affordance | warning, fidelity badge, ornament |
| **Fidelity state** | `BadgeBitPerfect`, `BadgeLosslessProcessing`, `BadgeDspActive` | fidelity badges + fidelity-context surfaces (e.g., `HeaderAccent.Fidelity`) | canonical pills, generic accents, non-fidelity headers |
| **Status** | `WarningAmber`, `DarkError` | warning / error states; `HeaderAccent.Warning` | general accent, fidelity surfaces, ornament |
| **Ornament** | `Auramite`, `AuramiteDim`, `GraphiteMetal` | dialog borders (`auramiteBorder`), sleeve placeholder, metallic chrome | text body, warnings, fidelity |

### registry.C2 — Cross-category aliases broken (CANON)
The two cross-category aliases below are broken.

- **`BadgeBitPerfect` and `WarningAmber`.** `BadgeBitPerfect` keeps `0xFFFFA000`, the amber listeners know as the bit-perfect badge. `WarningAmber` is `0xFFFF6D00`. The bit-perfect badge and a warning no longer share a color, and `HeaderAccent.Fidelity` and `HeaderAccent.Warning` paint distinct hexes (`registry.H6`).
- **`BadgeLosslessProcessing` and `WarmWhiteAccent`.** `BadgeLosslessProcessing` is `0xFFE8D8C0`, adjacent to `WarmWhiteAccent` (`0xFFF2E8D8`) but distinct, so the text accent can be tuned without moving the Lossless Processing badge.
- A fidelity-state token is used only on fidelity-context surfaces. A non-fidelity use is recolored at the call site, per the `registry.C4` posture.

### registry.C3 — Token fold: MetallicSilver → DimWhite (DECLARED)
`DimWhite` (`0xFFC0C0C0`) is the one token for that hex; `MetallicSilver`, the same hex under another name, is folded into it and is not used.

### registry.C4 — Manage Duplicates CANONICAL pill color (DECLARED)
The Manage Duplicates `CANONICAL` pill (`ui/screens/ManageDuplicatesScreen.kt`) is painted with a non-fidelity text-category token (`WarmWhiteAccent`), never a fidelity-state token: a fidelity-state token there would violate `registry.C1`. This is independent of `registry.C2`.

### registry.C5 — Material 3 dark scheme mapping (DECLARED)
The Material 3 `darkColorScheme(...)` mappings in `ui/theme/Theme.kt` are derived from the core palette tokens. Direct callers of `MaterialTheme.colorScheme.*` are honoring the canon transitively. Composables that bypass `MaterialTheme.colorScheme` and reach for raw tokens are subject to `registry.C1` directly.

### registry.C6 — Source-fidelity tier on browse surfaces (DECLARED)
The **Fidelity state** tokens (`BadgeBitPerfect`, `BadgeLosslessProcessing`, `BadgeDspActive`) are additionally authorized on **album / track browse surfaces** — the Library Albums tab (`AlbumListContent`), `ArtistDetailScreen` album rows, and `AlbumDetailScreen` **track rows** — where they encode the **source-fidelity tier** of the file(s) *at rest*: lossy → `BadgeDspActive`, standard-lossless (16/24-bit @ 44.1/48 kHz) → `BadgeLosslessProcessing`, hi-res-or-DSD → `BadgeBitPerfect`. (The `AlbumDetailScreen` track-row stamp is carried by `AlbumTrackRow`'s `trackFidelity` param — see `registry.T1a` — not `SongItem`.)

This is a **distinct semantic axis** from the playback signal-path verdict the same tokens carry on Now Playing / Pipeline surfaces; the two never co-occur on a single view (browsing vs. playing), so no ambiguity arises. The deviation chevron that may accompany an album-level stamp uses a **neutral text-category tone** (`SoftWhite.copy(alpha=…)`), **NOT** a fidelity-state token.

This entry **extends** the C1 "Fidelity state" row's *allowed* surfaces; it relaxes **no** forbidden-surface rule — canonical pills, generic accents, and non-fidelity headers remain forbidden.

### registry.C7 — Verdict / confidence tier tokens (DECLARED)
The `Tier*` family (`TierConfirmed`, `TierNoMatch`, `TierNeedsDecision`, `TierPossibleMatch`, `TierWeakMatch` — `ui/theme/Color.kt`) marks match-confidence pills on review-queue surfaces (the AcoustID verdict tiers; the Discogs confidence pills) — a **distinct semantic axis** from `registry.C1`'s fidelity-state/status categories: `TierConfirmed` aliases `WarmWhiteAccent`, `TierNoMatch` aliases `DimWhite`, `TierNeedsDecision` aliases `WarningAmber` (deliberate reuse of the Text/Status tones); `TierPossibleMatch`/`TierWeakMatch` are genuinely new hexes with no C1 category home. `TierWeakMatch` (`0xFF9C9284`) gives Discogs' own "Possible" and "Weak" match tiers distinct colors: it is a desaturated grayish-taupe, deliberately muted relative to `TierPossibleMatch`'s warm amber-gold (a weaker signal reads visually quieter), distinct from `DimWhite`/`TierNoMatch` (a weak match WAS checked, unlike disabled/no-match).

**`MismatchMarker`** (`0xFF6E8FB0`, `ui/theme/Color.kt`) is the standalone pressing/recording-year mismatch marker's own `MarkerPill` color (`DiscogsVerdictDetailScreen.MismatchMarkerRow`). A DISTINCT semantic axis from this same `Tier*` family it renders alongside on the same screen — a dusty slate-blue, deliberately outside the warm amber→taupe Exact/Possible/Weak confidence range, so a "this candidate's pressing may not match your file" caution never visually reads as just another (fourth) confidence band; it is a standing, non-interactive disclosure about the MATCHED release's own internal consistency, not a judgment on how confident the match itself is.

### registry.C8 — Read-text contrast tier taxonomy (DECLARED)
The **always-dim read-text** on `DimWhite` (`0xFFC0C0C0`) clusters trimodally by composited alpha into three tiers — **secondary `0.60f`**, **tertiary `0.50f`**, **quaternary `0.40f`** — the converted reads the **Text Contrast** feature lifts, together with a fourth tier, **lead**: the opaque `DimWhite` read-text (titles, labels and plain lines) paired with those tiers, which lifts at the top two stops so a title never reads dimmer than the text beneath it. These are the only `DimWhite` reads that read `LocalTextContrastColors` (`ui/theme/TextContrastColors.kt`): an opt-in, OS-decoupled composition local carrying a hand-authored 5-stop ladder of (base, α) pairs (hue held, no new hex; **no runtime colour-math beyond `.copy(alpha=)`**). Stops 0–2 draw on `DimWhite`; stops 3–4 draw on `SoftWhite` (`0xFFF5F5F5`), because `DimWhite` at full opacity cannot reach the Maximum. The stops rise evenly in composited brightness on `CharcoalGray`, and every tier at Maximum stays below primary text (`SoftWhite` opaque). Raw α is not monotonic across stops; composited brightness is. The lead tier is opaque `DimWhite` at stops 0–2 (Standard is byte-identical to the literal it replaced) and drawn on `SoftWhite` at stops 3–4; at every stop it composites at or above secondary and below primary text. The ladder is driven by the persisted `text_contrast_level` and surfaced at **Settings → DISPLAY → Text Contrast**. Stop 0 = **Standard = current appearance, byte-identical** (permitted below AA by artisan identity; the ladder is the remedy, not a mandated floor); higher stops clear AA on the binding host.

**Tier membership** (ruled 2026-09-25): the seven `α=0.65` tier-carry sites fold into secondary (Standard 0.60, lifting with the secondary ladder, clearing AA at stop 2), and the one `α=0.45` site (`SubThresholdFooter.kt`) folds into tertiary (Standard 0.50, lifting with the tertiary ladder). `EqBandListContent.kt`'s gain-sign readout is **PERMANENTLY EXCLUDED, role-gated**: it is the dim half of a `gainDb >= 0f` ternary (negative/cut-gain signal), not a plain always-dim read-text site, so it belongs to the interaction-state-conditional exclusion class below rather than the converted set. The fourth tier is **lead** (ruled 2026-12-07): the opaque `DimWhite` read-text paired with the lifted tiers, never a fourth α cluster.

**EXCLUDED — role-static, does NOT lift:** any `DimWhite` read whose **colour OR alpha is conditioned on an `enabled`/`interactable`/`active`/`selected`/state predicate** (the `if (enabled) <full> else DimWhite.copy(α)` idiom, α observed `0.3–0.65`, including the `EqBandListContent.kt` gain-sign site above) — lifting it would brighten a *disabled* (or otherwise state-signaling) control toward "looks active," a false affordance worst for the very cohort the feature serves. **One exception, the lead tier:** `lead` may sit on the *inactive* arm of a state ternary whose active arm is `SoftWhite` or `WarmWhiteAccent` (a lockout with no colour arm of its own, which the title renders as it renders off, takes the inactive arm; its disabled signal stays on the control); it never sits on a disabled or gated arm, which keeps its literal. Where a site applies its own alpha on top of a tier colour, it multiplies the tier's alpha, never replaces it. Likewise decorative/structural reads: `.border(`/`HorizontalDivider`/`…TrackColor`/`…ThumbColor`/`…BorderColor`/`disabled*Color` (Material3-defaults family, e.g. `disabledContentColor=`/`disabledLabelColor=`)/`tint =`/`DrawScope` (Canvas) text. **Call-site scope = inline `@Composable` `color=` always-dim read-text only.** Exported artifacts (share cards) render at canonical Standard, decoupled from the viewer's setting (`SanctumShareCard.kt`).

---

## §D — Dialog

### registry.D1 — Dialog shell (DECLARED)
The canonical dialog shell is:
- `AlertDialog` (Material 3)
- `auramiteBorder` modifier (golden ornament border)
- `VoxDialogTitle(text)` for the title slot — renders `+ $text +` with `titleMedium` typography (distinct from screen-header `labelLarge` per `registry.H3`; dialog typography is its own canon and does not adopt screen-header treatment)
- `MatteBlack` background

Reinvention (a stock `AlertDialog` without `auramiteBorder`, or a custom `Dialog` containing dialog-shaped content) is a P1 finding, **except where `registry.D3` activation criteria are met** — see `registry.D3` for the sectioned-tickbox-list variant.

### registry.D2 — Confirm/dismiss button labeling (NO CANON)
Confirm/dismiss buttons currently use literal labels (e.g., `"Understood"`, `"Cancel"`). The registry does not lock specific label words. When i18n doctrine is authored, labels migrate to `stringResource(...)`.

### registry.D3 — Sectioned tickbox-list dialog with sticky action row (CANON)

A `registry.D3` dialog uses a custom `Dialog { … }` surface rather than Material 3 `AlertDialog`. This variant is **legitimate only when both of the following activation criteria are simultaneously satisfied**:

1. **Unbounded body at design time** — the dialog body's content count (number of sections or options) is derived from user-library state or other runtime data such that vertical overflow cannot be ruled out across all library sizes.
2. **Sticky action row required** — the dialog requires an action row that must remain accessible regardless of scroll position (i.e., the action row cannot be allowed to scroll off-screen).

Cosmetic preference for the custom shell on dialogs that do not meet both criteria is **not** a valid invocation. A dialog whose body is bounded by design to fit the screen on all screen classes remains `registry.D1` whatever the OS font-scale setting, since the font scale is pinned at 1.0 (`registry.L8`).

**Structural form:**
```kotlin
Dialog(onDismissRequest = …) {
    Surface(/* auramiteBorder, MatteBlack, … */) {
        Column {
            VoxDialogTitle(…)
            // lux underline
            Box(Modifier.weight(1f)) {  // scrollable middle
                LazyColumn(…) { /* sections */ }
                // single-edge scroll-fade scrim above action row
            }
            ActionRow(…)  // sticky — does not scroll with content
        }
    }
}
```

**Retained canon from `registry.D1`:** `auramiteBorder` modifier is retained. `VoxDialogTitle` is retained. `MatteBlack` background is retained.

**Scrim:** a single-edge scroll-fade overlay at the bottom of the scrollable column, drawn above the section content but beneath the sticky action row. Activation is conditional via `LazyListState.canScrollForward` — the scrim renders only when content remains below the visible area and dissolves at bottom-of-scroll to avoid false-affordance cue.

**Inaugural instance:** the Tracks-tab filter dialog (format, bit depth, sample rate, year, duration, date-added facets). Body count is library-derived; action row (`Apply` + `Clear all`) must always be reachable.

---

## §P — Chip

### registry.P1 — VoxChip is the chip (CANON)
The canonical selectable chip across the app is `VoxChip` at `ui/components/VoxChip.kt`, a machined frame wrapping Material 3 `FilterChip`. Direct `FilterChip` use outside `VoxChip` is a P1 finding (the debug verse harness excepted), as are local reinventions (rounded or chamfered Boxes passing as chips, custom chip Composables).

Visual identity: `CutCornerShape(4.dp)`, 1dp border. Selected: border `WarmWhiteAccent` 0.8, container `WarmWhiteAccent` 0.06. Unselected: border `#3A3A3A`, no fill (a quiet outline by ruling; selection is carried by the warm outline, fill and label). Disabled-selected: border `WarmWhiteAccent` 0.35, container 0.04, so a greyed chip still shows its choice. Disabled-unselected: border `#3A3A3A` at 0.8 (greyed in place, still legible). Default labels `WarmWhiteAccent` (selected) and `DimWhite` 0.6 (unselected); disabled labels `WarmWhiteAccent` 0.38 (selected) and `DimWhite` 0.38 (unselected). A site's own label colour, set in its label `Text`, is kept. The cut, stroke and colours are bucket-invariant sentinels (`registry.S1`). `VoxChip` adds no touch-size floor of its own: Material's 48dp floor (Canon II.5) stays, and a site that suppresses it keeps doing so.

An unselected `VoxChip` is also the action form. A lone link or section action in a screen body (a link under a section's text, a section's single action, or a fixed row of section actions such as the Playlists header row, `registry.L2`) is an unselected `VoxChip`, its label `Text` setting its own colour and style. These stay text actions: dialog buttons and links inside dialogs; selection-bar actions (the export selection header's Export and Cancel among them); per-row list actions; footer button pairs; the retry or regrant action under a status line (`StatusMessageWithAction`, the verdict screens' `RetryStatusLine`); the dismiss ("OK") of an inline result panel; `registry.E1`'s optional `TextButton` CTA in `EmptyLibraryState`; and plain text links in prose (About, legal, licence and email links).

### registry.P2 — VoxPill extraction (DISCHARGED)
The proposed `VoxPill` landed under the name `VoxChip` (`registry.P1`), migrating every chip site.

---

## §S — Spacers + sizing tokens

### registry.S1 — VoxDimensions is the source (DECLARED)
Every structural `dp` and `sp` literal at a UI surface either reads from `LocalVoxDimensions.current` / `voxDims.*` or is justified as a sub-bucket visual sentinel (1.dp divider, 2.dp stroke, etc.). Hardcoded structural sizing is a P1 finding. This is the binding from Geometric Canon constraint binding into the registry.

### registry.S2 — Canonical spacer tokens (DECLARED)
`voxDims.spacerXs`, `voxDims.spacerSm`, `voxDims.spacerMd`, `voxDims.spacerLg` are the canonical spacers. `Spacer(Modifier.height(N.dp))` with hardcoded `N` at a UI surface is drift; migrate to the bucket-aware token. **Named exception:** the Now Playing artwork gap, `ResolvedBudget.artGap` (`ART_GAP_DP`, 8dp, Geometric Canon Amendment IX), is a budget field read from the resolved budget, not a spacer token; its fixed value is ruled, not drift.

### registry.S3 — Canonical structural fields (DECLARED)
The Geometric Canon's named structural fields on `VoxDimensions` (`playButtonSize`, `innerRingSize`, `cogOrnamentSize`, `progressRingSize`, `playIconSize`, `skipButtonSize`, `skipIconSize`, `horizontalPadding`, `scrubberHeight`, `queueThumbnailWidth`, `trackTitleDeltaSp`, `artistNameDeltaSp`, `labelLargeDeltaSp`, `dspChartHeight`, `eqCurveHeight`, `barLabelSizeSp`, `barLabelTrackingEm`) are the canonical sizing source for the surfaces they name. Direct hex sizing at those surfaces is a **P0 finding** — distinguished from generic structural-sizing drift (`registry.S1`, P1) by the presence of a named token whose explicit purpose is the surface in question. The P0 escalation reflects cross-bucket regression risk: a hardcoded `playButtonSize` literal collapses Compact/Regular/Large variation back into a single value and produces visible regression on the bucket the literal doesn't match.

`artworkFraction` is not a `VoxDimensions` field and is not in this enumeration: it is computed per-composition by `resolveNowPlayingBudget(...)` (`ui/util/NowPlayingBudget.kt`). Hardcoded `Float` literals at the canonical artwork call sites — `NowPlayingScreen.kt` artwork modifier `.fillMaxWidth(fraction)` invocations — remain a P0 finding under the spirit of `§S3`, with the citation form "computed structural value bypassed" rather than "named field hardcoded".

**Spacer tokens (`spacerXs/Sm/Md/Lg`) are covered by `registry.S2`, not `registry.S3`.** `§S3` enumerates the non-spacer structural fields. A hardcoded spacer literal is `registry.S2` drift (P1); a hardcoded literal at a named structural-field surface is `registry.S3` drift (P0).

`screenClass` (the bucket discriminator field on `VoxDimensions`) is not a sizing token and is excluded from `§S3`. `scrubberHeight` is a continuous-control container height, exempt from the 48dp tap-target floor per Geometric Canon II.5 footnote.

---

## §M — Markers + lux underline

### registry.M1 — Lux underline shape (DECLARED)
The lux underline (used by every header instance per `registry.H5`) has a single canonical shape. See `registry.H5` for the full specification. The shape is reusable in non-header contexts only by amendment.

### registry.M1.1 — Body-level lux underline section divider (CANON)
The lux underline shape is reused as a **body-level section divider** between control surfaces within a scrollable content area (an amendment to `registry.M1`). Distinct from `registry.H5` header-lux in two parameters:
- **Width**: `fillMaxWidth()` (full bleed) vs header-lux `fillMaxWidth(0.3f)` (30% centered).
- **Peak alpha**: `0.35f` (subdued, reads as separator not accent) vs header-lux `0.50f`.

Gradient: `Brush.horizontalGradient(WarmWhiteAccent.copy(0f), WarmWhiteAccent.copy(0.35f), WarmWhiteAccent.copy(0f))` on a `Box.fillMaxWidth().height(1.dp)`. Vertical spacing: `Spacer(voxDims.spacerSm)` above and below.

The shape lives ONCE, as `LuxBodyDivider` (`ui/components/LuxBodyDivider.kt`); every site below calls it, and a hand-rolled copy is a P1.

Precedent sites:
1. `SanctumScreen.kt` — chapter boundaries in the Sanctum scroll body.
2. `CodexAeternaContent.kt` — section divider in Codex content.
3. `ManageDuplicatesScreen.kt` — separator between action stack and sort/search row.
4. `ModulatedRatePicker.kt` — `ModulatedDsdPolicyBlock`: the divider between the sacred three and the `MODULATED_DSD` creed's row in the Settings Sacred Paths list. The lesser form on purpose: the creed is a witnessed departure on the Engine's own transport, not a crossing of the `registry.M1.2` threshold.
5. `SettingsPlaybackSection.kt` — the divider after the Wayward Paths group, above the section-wide "Transition Policy" heading, so that heading reads as governing every path.

### registry.M1.2 — Heresy-containment threshold lux rule (CANON)
A **third** lux form (an amendment to `registry.M1`), the **only** purpose of which is to demarcate the **Heretical** fidelity policy from the bit-perfect-family policies (the "sacred three") in the Settings fidelity section. It is deliberately **more pronounced** than both `registry.H5` (header) and `registry.M1.1` (body divider) — the emphasis IS the doctrine: it marks the threshold a listener crosses to leave the sovereign path. The deviation is approved (2026-06-17) for that purpose alone.

Distinct from both prior lux forms in three parameters:
- **Width**: `fillMaxWidth(0.45f)` (between header-lux `0.3f` and body-divider full-bleed).
- **Height**: `2.dp` (vs `1.dp` for both H5 and M1.1) — doubled visual weight.
- **Peak alpha**: `0.85f` (vs header `0.50f`, body-divider `0.35f`) — assertive, not subdued.

Gradient: `Brush.horizontalGradient(WarmWhiteAccent.copy(0f), WarmWhiteAccent.copy(0.85f), WarmWhiteAccent.copy(0f))` on a centered `Box.fillMaxWidth(0.45f).height(2.dp)`. Vertical spacing: `padding(top = voxDims.spacerMd, bottom = (voxDims.spacerMd - 14.dp).coerceAtLeast(0.dp))` — **ASYMMETRIC** to *optically* center the rule. The element above (the caption Text) has zero bottom inset; the element below (the Heretical `PolicyOption`) carries a fixed `14.dp` top inset (Row `padding(vertical=6)` + Column `padding(top=8)`) before its visible content. That sibling inset is constant-dp, not bucket-scaled, so it must be cancelled by a constant-dp term — a symmetric bucket token cannot. The `14.dp` is a sub-bucket sentinel justified under registry.S1 (it cancels a constant, not an unregistered adaptive value); `coerceAtLeast(0.dp)` is a forward guard for any future bucket with `spacerMd < 14`.

Sole site: `SettingsPlaybackSection.kt` — `HereticalThresholdLuxRule` (a single divider above the Heretical `PolicyOption`; NOT a bracket — there is no rule below Heretical). This pronounced form is permitted in **no other context**; any reuse requires a further amendment. `registry.M1.3` shares only its peak alpha, on a short bar hairline, and is not a reuse of this form.

**The Modulated DSD creed:** the fourth USB-engine policy, `MODULATED_DSD`, does not alter this rule — the threshold marks only the boundary of the wayward pair and stays the SOLE M1.2 site. The creed's row is placed BELOW the sacred three, separated from them by a `registry.M1.1` body-level divider (site 4 of `registry.M1.1`; the lesser form — the creed is a witnessed departure on the Engine's own transport, not a crossing of this threshold), with the "Changes take effect at the next track." caption below the creed's row and this rule following it. `HereticalThresholdLuxRule` is called exactly once and is pinned so by `ModulatedRatePickerTest`.

### registry.M1.3 — Bottom-bar selected-tab lux hairline (CANON)
A **fourth** lux form (an amendment to `registry.M1`), after `registry.H5`, `registry.M1.1` and `registry.M1.2`. It marks the selected tab in `VoxBottomBar` (`registry.N1`) and nothing else.
- **Width**: 34dp, centred under the label.
- **Height**: 1dp.
- **Peak alpha**: `0.85f`, the figure of `registry.M1.2` on a short, thin line. `registry.M1.2` remains the sole *threshold* rule; this form shares its peak, not its purpose.
- **Placement**: 7dp below the label's baseline, drawn in the label slot and never measured.

Gradient: `Brush.horizontalGradient(Color.Transparent, WarmWhiteAccent.copy(0.85f), Color.Transparent)`.

### registry.M2 — MarkerPill (CANON)
The canonical marker pill is `MarkerPill` at `ui/components/MarkerPill.kt`. Reinventions (a `Box` with rounded corners passing as a marker) are P1 findings.

Visual identity: `color.copy(alpha=0.18f)` tinted background, `RoundedCornerShape(voxDims.spacerXs)` scaled corners, `labelSmall` + `FontWeight.SemiBold` text at full `color`, `horizontal=voxDims.spacerXs` + `vertical=2.dp` inset (2dp is a sub-bucket visual sentinel).

Usage: marks **membership / policy state** within a list row (e.g., `[CANONICAL]` gold, `[SPLIT]` amber in Manage Duplicates). Distinct from `StatusBadge` (`registry.M3`) which marks operational / DSP pipeline state.

### registry.M3 — StatusBadge (CANON)
The canonical read-only status badge is `StatusBadge` at `ui/components/StatusBadge.kt`. Reinventions of the outlined-badge pattern are P1 findings.

Visual identity: `Color.Transparent` fill, a 1dp outline drawn through the same `CutCornerShape(3.dp)` as its shape, in the badge colour at 0.7 of its own alpha (an on badge in `WarmWhiteAccent` strokes at 0.7, an off badge in `DimWhite` 0.4 at 0.28: bright when on, dark when off) (a machined frame; the cut is a bucket-invariant sentinel), `labelSmall` + `letterSpacing=0.8.sp` text at full `color`, `horizontal=8.dp` + `vertical=2.dp` inset (sub-bucket micro-padding sentinels).

Usage: marks **operational / DSP pipeline state** (e.g., "DSP ACTIVE", "EQ OFF", "BIT PERFECT", "RESAMPLING", "IDLE", "CONVOLVING"). Distinct from `MarkerPill` (`registry.M2`) which marks list-row membership / policy state. The two components differ in shape (rounded filled tinted vs. chamfered outlined transparent) and usage context (pipeline status displays vs. list rows).

Call sites: `EqDialogs.kt` (DSP status row), `ResamplerSubSection.kt` (resampler status strip), `ConvolverSubSection.kt` (convolver status strip).

### registry.M4 — Occurrence-count tally marker (DECLARED)

A folded-occurrence tally renders as a bare `Text("×N")` at `labelSmall`, using the host surface's own text color at reduced alpha (0.6f) — no background, no border, no `MarkerPill`/`StatusBadge` invocation. Distinct from `registry.M2` (membership / policy state) and `registry.M3` (operational / pipeline state): this marks **repetition count of an identical fact**. Canonical example: `DismissibleErrorBubble`'s error-repeat tally (`NowPlayingScreen.kt`). Do not retrofit `MarkerPill` onto count-tally surfaces, and do not invent a new pill component for this role — a raw `Text` reusing the host surface's conventions is CANON for this usage.

---

## §O — Ornament tokens

### registry.O1 — auramiteBorder modifier (DECLARED)
The canonical golden ornament border is the `auramiteBorder` modifier (location: `ui/components/` or `ui/theme/`). It is the only canonical ornament border. Reinvention via raw `border(...)` calls with auramite tokens is drift.

### registry.O2 — Auramite family scope (DECLARED)
The Auramite family (`Auramite`, `AuramiteDim`, `GraphiteMetal` per `registry.C1`) is restricted to ornament surfaces — dialog borders, sleeve placeholder, metallic chrome. Use on text body, warnings, or fidelity badges is forbidden by `registry.C1`.

---

## §L — Layout / Reflow strategy

### registry.L1 — Single declared overflow strategy per row (CANON)
Every linear container that holds **two or more siblings whose collective natural width may exceed available width on any `VoxScreenClass` bucket** must declare an overflow strategy. **In-scope containers:** `Row`, `LazyRow`, `FlowRow`, `Layout` (custom), and any composable that places horizontally-arranged children. Drift = a container with no declared strategy (`Row(Arrangement.Center) { ... }` and a hope the children fit). Audit checks this by walking each in-scope container in the diff and confirming it adopts one of the strategies named in `registry.L2`.

**`FlowRow` is not a canonical strategy for chip-row zones.** `FlowRow` wraps to multiple rows when content overflows — that is precisely the mismatched-height chip-row failure mode. The chip-row zone (`registry.L2`) mandates `LazyRow` for horizontal scroll; `FlowRow` is acceptable only for surfaces where multi-row wrapping is the intended visual register (e.g., a tag cloud, if one is ever introduced) and requires explicit doctrinal blessing per `registry.L4`.

### registry.L2 — Per-zone fallback table (CANON)
Different row zones have different right-answer fallback strategies. The canon names which strategy each zone uses; UI work selects from this list rather than reinventing.

| Zone | Strategy | Mechanism | Why this and not marquee |
|---|---|---|---|
| **Title row** (screen / section header) | Tiered typography → marquee | `registry.H4` Tier 0 → 1 → 2 → 3 | Single child; typography tiering is the natural axis. Marquee at Tier 2 when typography won't fit. |
| NowPlaying hero track title (center page) | Typography | `headlineSmall.copy(fontFamily = OutfitFontFamily, fontWeight = FontWeight.Normal, fontSize = (23 + voxDims.trackTitleDeltaSp).sp, letterSpacing = 0.035.em)` in `WarmWhiteAccent`; the budget's title line height reads the same `headlineSmall` source (`registry.L7`). A named exception to Geometric Canon II.2. Overflow follows the next row. | — |
| **Bottom-bar labels** (`VoxBottomBar`, `registry.N1`) | Tiered typography by bucket | Size and tracking stepped per `VoxScreenClass` by `VoxDimensions`; flanks and capitals held at every bucket; one line, unbounded, centred. Not a `registry.L5` case: the values are fixed per bucket at design time, never chosen at runtime by measuring width pressure. | The five labels are fixed static copy; the selected label's flanks are part of the ruled form, so neither marquee nor ellipsis may touch it. |
| NowPlaying hero track title (center page, overflowing) | Drag-to-scroll with alpha-only edge fade | `ScrollableTitleText` (private, `NowPlayingScreen.kt`) — `Modifier.fadingEdges` **OUTER** + `Modifier.horizontalScroll` **INNER** (order is semantically load-bearing: `fadingEdges` must be outer so its `drawWithContent` `size` resolves to the viewport, not the content width); `drawWithContent` DstIn alpha-mask; `Box.fillMaxWidth()` provides the bounded measure constraint for `onTextLayout.hasVisualOverflow` detection; `NestedScrollConnection` absorber consumes `onPostFling` residual only (drag-delta callbacks untouched so deliberate drag-past-end bubbles to pager); `enabled = false` on edge pages. **Reduce-motion exemption (`registry.L3`):** drag is user-initiated gesture response, not auto-motion; fling-decay is absorbed by the NestedScroll absorber as a side effect of pager-protection — no separate yield required. | Ruled 2026-06-07: drag affordance required for the intent to read the title right now; marquee auto-scrolls without user gesture. Residual fling absorbed so the pager cannot snap to next/prev track from a hard title-read fling. |
| **Vacated transport zone — bounded reading band** (Now Playing ambient with the verse shown; Geometric Canon Amendment VII) | Vertically centred lazy column, per-item distance alpha, per-pixel fade of a CUT line at the window's edge | `ui/verse/VerseBand.kt` — `LazyColumn` with half-viewport `contentPadding`, draw-phase `graphicsLayer { alpha }` per item from `layoutInfo`; the T1 cut-edge mask: `CompositingStrategy.Offscreen` + `drawWithContent` `DstIn` vertical gradient on a CUT NON-ACTIVE item only (`VerseAlpha.edgeZones`, depth ≤ `EDGE_FADE_DP` = 16dp, zone grows with the cut) — the hero-title `fadingEdges` order inside the item's own layer; the host and scrim stay `ModulateAlpha`; the active line keeps its hard cut. **Reduce-motion (`registry.L3`):** every glide is `scrollToItem`, fades snap; drag remains a user gesture. | A lyric column is read, not skimmed: marquee and ellipsis both destroy lines, and the column's only movers are the listener's thumb and the track's position. A hard glyph sliver at the band's edge reads as a cut-off, a no-go by the cut-off law; the per-pixel fade keeps the cut legible as a cut without hiding a word of a line that is not cut. |
| **Filter chip row** (dynamic filter pills — add/remove pills, optional refinements) | Horizontal scroll, natural-width chips | `LazyRow` with `horizontalArrangement = Arrangement.spacedBy(...)`; chips size to natural content widths | Filter pills are unbounded (variable count, variable label length). Scrolling-the-row preserves natural widths; equal-width sizing would distort short labels into oversized chips and waste space. A row that scrolls may carry the side gutters with decorative chevrons (the shared `StripGutter`), shown per frame from `canScrollBackward` / `canScrollForward`, the gutter width kept whether or not a chevron shows; the scroll is the zone's overflow strategy (`registry.L1`) and the chevrons show where the row is clipped; no `registry.L9` exception is claimed. The review queue tier rows are the instances. |
| **Playlist detail sort-chip row** (five fixed sorts: manual order, Title, Artist, Album, Folder; manual and folder playlist pages alike) | Horizontal scroll, natural-width chips. **RULED EXCEPTION** to the cut-off law: below about 354dp the last chip is partly off-screen at rest | `LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp))` of five `VoxChip`s, `PlaylistDetailScreen`; unchanged. | The five chips are a fixed static set, yet at their natural widths they measure about 314.1dp at fontScale 1.0 against the 280dp a Compact 320dp screen leaves (about 34dp over), so the row clips below about 354.1dp and the scroll is what reaches the last chip. The scroll is kept and the clip is accepted as a named exception to the rule that no content is cut off. **`registry.L4` blessing:** 2026-10-29; limited to this zone. Reopen by ruling. |
| **Mode-selector tab strip** (fixed N peer options, semantically equivalent — e.g., LibraryScreen ViewModeSelector Tracks/Artists/Albums/Folders) | Equal-width chips filling screen | `Row` + `Modifier.weight(1f)` on each `VoxChip`; label `Text` enforces `maxLines = 1` + `overflow = TextOverflow.Ellipsis`; `horizontalArrangement = Arrangement.spacedBy(voxDims.spacerXs)` | Mode-selector strip semantically equivalent to a tab bar — peer options of equal weight. Visual coherence demands equal widths; ellipsis on the narrowest bucket is the canonical fallback per the same anti-truncation discipline as `registry.H4` (Tier 1 + ellipsis under reduce-motion). Use **only** when the option set is fixed at design time and small (3-5 entries); larger sets escalate to filter chip row. |
| **DSP section strip** (five fixed DSP sections: Equalizer, BassPrint, Crossfeed, Resampler, Convolver; `DspScreen`) | Horizontal scroll, natural-width chips between two fixed gutters holding decorative chevrons. **RULED EXCEPTION** to the cut-off law: in portrait on Compact, Regular and Large a chip is partly off-screen at rest (hand-figured, about 376–484dp of chips against a 268–370dp viewport; landscape and tablet widths fit all five and both chevrons hide) | `LazyRow` of five natural-width `VoxChip`s (spacing `spacerXs`; the BassPrint chip carries `ic_cog_static` as its leading icon) between a left and a right gutter of fixed width. Each gutter shows a muted chevron (`ChevronLeft` / `ChevronRight`) derived per frame from `canScrollBackward` / `canScrollForward`; the chevrons are decorative (no touch target, no content description), and the gutters keep their width with or without an arrow, so the strip never shifts. The selected chip is brought wholly into view on every page change (tap, pager swipe, the BassPrint return path). The pager below is untouched. **`registry.L3`:** the strip's drag is a user gesture (exempt). Its one programmatic motion, the bring-into-view `animateScrollToItem`, is a single bounded scroll answering the listener's own tap, swipe or Back, never an auto-motion fallback; it runs once per page change and does not loop. No reduce-motion yield is built (an OS accessibility lever is accommodated only by ruling). | The equal-width mode-selector strip truncated five labels at Compact (about 41dp per label at 320dp). Natural widths keep every label whole; the chevrons say what the clip hides, and the selected chip is never the clipped one. **`registry.L4` blessing:** 2026-11-14, covering the scrollable strip, the gutters with their chevrons, and the chevrons' standing as decorative. Limited to this zone; reopen by ruling. |
| **Vertical peer-option picker** (fixed N single-choice peers, ≥1 label too wide to survive the equal-width strip at the Compact bucket without truncation) | Vertical stack, full-width rows | `Column(fillMaxWidth)` of `PolicyOption`-idiom rows — `Row(RadioButton-in-48dp-Box + label)`, labels at natural width, **never** `weight`-forced and **never** ellipsized | The vertical sibling of the Mode-selector tab strip: the SAME fixed small peer set (3-5), chosen when a **load-bearing** label (e.g. Subsonic "Legacy password") would truncate under equal-width — verticality buys full legibility at the cost of height. The strip stays canonical when every label fits; the author picks strip-vs-stack by whether a load-bearing label would truncate. Ruled for the Sign-in method picker (2026-09-14). Precedent: `PolicyOption` (`SettingsPlaybackSection.kt`), the shipped vertical single-choice idiom. |
| **Action row** (selection chrome, transport siblings) | Icon + optional label degradation | Compact bucket drops labels and renders icon-only; Regular/Large keeps both | Action affordances are recognised by glyph; marquee on a button's label would be hostile. |
| **Search + sibling row** (search input + dropdown + filter chips on one line) | Fixed-priority weight | `Modifier.weight(1f)` on the search input; siblings have natural widths | Search is the user's primary affordance; it consumes remaining space, never compresses. |
| **Pipeline / metadata rows** (RenderPipelineCard rows) | Per-bucket layout switch **OR** intra-cell marquee (see sub-cases below, and the sub-case note under this table) | **≥4 peers, no primary:** bucket-driven `if (voxDims.screenClass == Compact) Column else Row`. **Single `weight(1f)` primary value cell:** `Modifier.weight(1f).basicMarquee(...)` on the value, `maxLines = 1`, with `registry.L3` reduce-motion yield to `TextOverflow.Ellipsis`. | When ≥4 siblings of similar weight share the row, no single sibling is "primary" → layout-switching is cleaner than degrading any of them. When the row is `label + weight(1f) value + auxiliary tag/affordance`, the value **is** the primary → intra-cell marquee on that cell is cleaner than restructuring per bucket. |
| **Catalog list row** (track row, album row, artist row) | Title marquees per row at canonical typography | `Modifier.basicMarquee(iterations = Int.MAX_VALUE)` on the title text; `maxLines = 1` | List rows share a strict typography rhythm — no per-row typography tier. Marquee is the only fallback that preserves rhythm. |
| **Parametric control row** (EQ band header, multi-field control rows with ≥4 fixed-natural-width siblings) | Fixed-width column discipline + Compact-specific narrowing | Each field gets a declared width or `weight(...)` distribution; on Compact, narrow per-column widths or fall back to horizontal scroll via `Modifier.horizontalScroll(rememberScrollState())` on the row. **No marquee** (control rows are interactive — motion competes with manipulation). **No `FlowRow` wrap** (parametric controls have semantic field order; wrapping breaks reading flow). The parametric EQ band header (`ParametricBandCard`) holds the chevron, band label, type, frequency, gain and enable switch in fixed cells that sum to 264dp (12 + 40 + 64 + 56 + 56 + 36), the row width on a 320dp Compact screen, so it never overflows; Q is not in the header: it is read, dragged and entered (tap the figure) in the expanded band. | Multi-field control rows differ from chip rows: the fields are **named parameters** (frequency / gain / Q / type / enable), not interchangeable filter affordances. Order is semantically load-bearing. The right answer is column discipline with horizontal scroll on the narrowest bucket, not chip-style scattering or label degradation. |
| **Edition/candidate art-grid** (bounded ≤6 tappable cover-art tiles) | Fixed, bucket-driven grid (chunked rows) | `voxDims.editionArtTileSize` (tile size) + `voxDims.editionPickerColumns` (column count), rendered as chunked `Row`s inside a `Column` — never `LazyRow`/`LazyVerticalGrid`/`FlowRow`. `EnrichmentEditionPicker.kt`. | The candidate set is BOUNDED (the eager-seal cap = 6), unlike the unbounded filter-chip zone, so a scrolling strategy is unneeded; a 2-D grid reads more naturally for at-a-glance edition COMPARISON than a horizontal-scroll chip strip. `registry.L4` blessing: documented here. |
| **Header action row** (a fixed small set of action chips above a list — the Playlists tab's New · From Folder · Import · Export) | Pair-wrap | `FlowRow` of fixed PAIRS: `FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(voxDims.spacerSm, Alignment.CenterHorizontally), verticalArrangement = Arrangement.spacedBy(0.dp))` whose children are two `Row(Arrangement.spacedBy(voxDims.spacerSm))`, each holding two unselected `VoxChip`s (`labelSmall`, `registry.P1`'s action form; a null member shrinks its pair, an empty pair is not composed). `PlaylistListScreen.HeaderRowChip`. | The chips are fixed static copy of a fixed count, so no label is unbounded. Measured at fontScale 1.0: New 53.0, From Folder 89.5, Import 63.2, Export 63.6dp (269.3dp of chips), each in a 48dp touch box. At Compact (`spacerSm` 8dp, 20dp side padding) the four need 293.3dp, so the row is a centred 2 + 2 below about 334dp, Compact 320 and the 300dp `HeaderRowNarrow` preview included, and one row from about 334 to 359dp; the wider pair is 150.5dp, so a pair never clips. At Regular (`spacerSm` steps to 12dp at 360, 8dp on a short screen; 24dp side padding) the four take 305.3dp of the 312dp a 360dp screen leaves, one row with about 6.7dp to spare (the label font is bundled and font scale is pinned, so only sub-pixel text shaping can move it); every wider width is one row. Fixed pairs wrap whole, so a plain `FlowRow` never strands the last chip alone. The chip form is the ruled action form of `registry.P1`, not a width fallback; neither a width fallback by icons or a changed component, nor `LazyRow` (hides a control, a cut-off), nor dropping the spacers is lawful here. **`registry.L4` blessing:** 2026-12-13, renewing that of 2026-10-29: a width-threshold wrap (a centred 2 + 2 below about 334dp, one row at and above it) intended by ruling when the row took the action-chip form; a doctrinal exception to the `FlowRow` rule above, limited to this zone. |

**Pipeline / metadata rows — intra-cell marquee sub-case (CANON, blessed per `registry.L4`, 2026-06-28).** Per-bucket layout switch is the strategy for rows that hold ≥4 similar-weight siblings with **no primary**. A row shaped as `label + weight(1f) value + auxiliary tag/affordance` has a primary: the value cell. The canonical instance is the penitent `SignalPathVerdict` claim rows in `RenderPipelineCard.HereticalPipelineCard` (Sharing / Transport / Mixer): each is `[fixed-width label] · [weight(1f) claim value] · [confidence tag] · [18dp ⓘ]`. These use intra-cell marquee on the value — `Modifier.weight(1f).then(if (reduceMotion) Modifier else Modifier.basicMarquee(iterations = Int.MAX_VALUE))`, `maxLines = 1`, `overflow = TextOverflow.Ellipsis` — with the mandatory `registry.L3` yield (reduce-motion drops the marquee and the static ellipsis governs; the gate reads the OS signal via `rememberReduceMotion()` directly — the `registry.H4-rm` three-key pattern, as `VoxScreenHeader` does — rather than relying on `basicMarquee` self-yielding (which the catalog rows of `registry.T2b` rely on) or on the `LocalReduceMotion` composition local, which is not provided above this subtree). Marquee is **not** extended to the measured `PipelineRow` rows (Device/Rate/Dither/Burst), which wrap rather than clip. Per-bucket layout switch remains the strategy for ≥4-peer no-primary rows.

### registry.L3 — Reduce-motion fallback (CANON)
Every zone whose primary fallback is **auto-motion** (Title row Tier 2, Catalog list row marquee) must yield to a static treatment when reduce-motion is on (the three-key signal of `registry.H4-rm`). The static yield is documented per zone (Tier 1 + ellipsis for screen titles per `registry.H4-rm`; `TextOverflow.Ellipsis` for catalog rows per `registry.T2b`). Reduce-motion yields are surfaced at audit per case for surface review.

**User-initiated motion is exempt.** Drag-to-scroll fallbacks (e.g., NowPlaying hero track title per `registry.L2`) do not require a reduce-motion yield because the motion is gesture-driven, not animated. Where fling-decay is part of the gesture-response chain, the change must demonstrate that the decay either does not reach the user (e.g., the `ScrollableTitleText` NestedScroll absorber consumes residual fling for pager-protection reasons, which simultaneously eliminates the decay-motion pathway) or that the decay is bounded by viewport and short enough to be doctrinally lawful. Auditors cite this exemption explicitly in any new `registry.L2` row whose strategy includes gesture-driven motion.

**Ambient background auto-motion — accepted app-level yield.** The image-based ambient backgrounds carry continuous auto-motion (the shared Lissajous pan/breath in `rememberLissajousMotion`, plus Prismatic's chroma drift) — a `registry.L3` auto-motion class. The three image styles wired through that shared source — Blur, DualParallax, Prismatic — gate their motion to a static rest field under `rememberReduceMotion()` (the `registry.H4-rm` three-key signal). The remaining ambient styles, the filmed Cinematic styles (Singularity, Glass Vigil, Vesper Smoke, Noospherica, Aetheric Motes, Lightfall) among them, are **not** individually gated: their `registry.L3` yield is satisfied at the **app level** by the ambient **None** option, a full static treatment the listener selects directly. Per-style gating of every ambient variant is **not** required — the None option is the sanctioned reduce-motion escape for the ambient-background surface. Not to be re-flagged as a defect.

### registry.L4 — Bucket layout switches require doctrinal blessing (CANON) (Foundational)
Layer-4 / Tier-3 / per-bucket layout switches (e.g., a row that's horizontal on Regular and stacked on Compact, or a title that occupies its own row on Compact instead of competing with chrome) are **gated behind explicit doctrinal blessing per case**. They are not a default pick. Each layout switch is documented where it is introduced, named as a `registry.<section>` amendment, and reviewed. Reasoning: per-bucket layout is where most apps create maintenance debt; the canon prefers a single layout that scales via tiered typography / scroll / icon-degradation across buckets, and only switches when none of those will hold.

### registry.L5 — Aesthetic preservation as binding rule (CANON) (Foundational)
None of the fallback strategies in `registry.L2` change typography canon (`registry.H3`), color tokens (`registry.C1`), or canonical-component identity (`registry.D1`, `registry.P1`, `registry.M2`, `registry.T1`). They change **layout under width pressure**. Aesthetic identity is preserved because the canon already locks the visual identity at the component layer; scaling discipline only governs how that identity holds up under width pressure. A scaling fix that recolors, retypographies, or reinvents a component is a violation of this rule.

### registry.L7 — Inset-honest calibration (CANON)

All `NowPlayingScreen` layout budgeting honors **post-inset canvas**, not bucket-nominal `heightDp`. Calibration that satisfies a bucket × inset matrix only at inset = 0 (i.e., what Compose Preview's `@Preview(heightDp = ...)` shows at face value) is a **P0 doctrinal violation** — production runtime always consumes some part of the screen for status bar, navigation bar, gesture pill, or app-level chrome (`Scaffold.innerPadding` etc.), and a budget calibrated against pre-inset heightDp will clip on real devices.

**Current platform inset values (advisory, verified against Samsung One UI 6.x + stock Android 14):**
- Gesture nav: ~48dp (status 24 + bottom inset 24)
- 3-button nav: ~72dp (status 24 + nav 48)

These values are **calibration data subject to platform re-verification** — the principle (worst-case-inset coverage) is canonical, the specific dp values may shift on future Android amendments. The screenshot regression test renders at `heightDp − 72` (worst case 3-button-nav); if a future Android version changes the worst-case inset, the test deepens accordingly without amending this law.

**App chrome on a tablet.** The two advisory figures above model OS-only status + navigation-bar insets; they omit the app's OWN chrome. `NowPlayingScreen`'s standalone route composes inside `MainActivity`'s `Scaffold(bottomBar = { VoxBottomBar(...) })`, and `VoxBottomBar` (a 1dp horizon line + Material3 `NavigationBar`, 80dp — itself absorbing the system nav inset — always space-reserving; collapse changes only its alpha, never its layout height) consumes MORE than the OS-only figures alone. True tablet Scaffold chrome is **137dp under gesture nav, 161dp under 3-button nav** (`TABLET_CHROME_GESTURE_DP` / `TABLET_CHROME_3BUTTON_DP`, `NowPlayingBudget.kt` — status 24 + horizon 1 + `NavigationBar` 80 + gesture/nav inset 32/56; device-measured on a 1280×800 @ 160dpi tablet). The committed `heightDp − 72` goldens (portrait included) under-model the real canvas by ~89dp on a tablet — a pre-existing debt (portrait is ruled no-touch per Geometric Canon Amendment IV's R4). Tablet-landscape goldens render at the TRUE 137/161dp depths instead of the OS-only 72dp figure.

**Font scale:** the layout budget arithmetic assumes Material3 Typography defaults at fontScale 1.0, the only font scale in every window of the Engine (`registry.L8`). Vox's aesthetic arrangement scales per `voxDims` buckets (Compact / Regular / Large) while preserving fidelity to the visual canon. Inset-honest layout budgeting (`resolveNowPlayingBudget(...)`) is fontScale-blind: it consumes the measured text heights (`NowPlayingTextHeights`: the title, the artist line, the readout's lines and badge, and the times row) and, while the sleep-timer countdown row shows, that row's height (which reduces the cover alone, never the tier or control-scale decision), and under the pin every measured height is the 1.0 height.

### registry.L8 — fontScale carve-out (CANON)

**Vox does not accommodate user-set OS fontScale variation as a project-wide policy.** The bucket-table aesthetic (`voxDims` Compact / Regular / Large) is calibrated at fontScale 1.0; layout budgeting, row geometry, overflow strategies, and rail / pill / header dimensions are computed against Material3 Typography defaults at fontScale 1.0. Users requiring larger UI elements use the system magnifier or display zoom — text-size-driven layout breakage is not a supported failure mode.

**Font scale is PINNED to 1.0 app-wide (Geometric Canon Amendment V).** The pin stands by ruling. `MainActivity.attachBaseContext` — the one Engine-authored Activity (library-merged activities draw no Engine text; Amendment V), whose context every window of the Engine inherits — applies an override `Configuration` with `fontScale = 1f`, so the root window, every Compose `Dialog` and every `Popup` compose at 1.0 (a theme-root `LocalDensity` provider does not reach a Dialog's own window — Geometric Canon Amendment V); `sp` remains `sp` in source and resolves at the design-time size on every OS "Font size" setting. The Sanctum share renderer provides its own `LocalDensity` (a render parameter) on its own `ComposeView` and is unaffected. The home-screen widget inflates as `RemoteViews` in the launcher's process, beyond any composition local, so its layouts declare text in dp — the unit the OS setting cannot scale (`LesserWitnessWidgetTextSizePinTest`). Pinned on-device by `EngineFontScalePinComposeTest` (root, Dialog and Popup windows, with the OS setting raised to 2.0 by the test itself). **Outside the Engine's windows, stated:** for apps targeting Android 11+ the framework hands text toasts to the system to draw (the Engine targets 36), and the media notification is SystemUI chrome — the pin does not reach either; the ruling's reach ends at the Engine's windows (Geometric Canon Amendment V names both; replacing toasts with an in-window notice is not done). On API 29, where a toast inflates in-process, every toast site passes a pinned context — the Activity's, or the application context re-based by `FontScalePin.pinned` at the three sites that outlive the Activity (the Shared Witness `ShareWitnessCraft.toast` among them) (`FontScalePinSourceTest`; the re-based context's 1.0 witnessed on-device by `EngineFontScalePinComposeTest`; the API 29 inflation itself traced against the platform source, not witnessed — no API 29 image is held). The override is defined once, in `FontScalePin`. No other OS-administered text or display setting (bold text, display size and the like) is accommodated or pinned: the Engine renders as the OS renders it, and a finding whose premise is that such a setting breaks a layout is not a defect.

**Audit binding:** in every window of the Engine there is no font scale but 1.0; audit is at 1.0 and raises nothing for OS font-scale settings. A surface that provides its own density (today: the share renderer only) must state it in code and is audited at that density. Layouts that break at fontScale 1.0 remain P-class defects.

**Relationship to `registry.L7`:** L7 binds `NowPlayingScreen`'s inset-budget arithmetic, which is fontScale-blind under the pin; L8 binds the rest.

**Two scaling axes:** bucket scaling is Vox's; fontScale is the OS's; the two do not compose, and only Vox's axis reaches the composition. The pin shuts out listeners who rely on the OS large-text setting; the ruling stands.

### registry.L9 — No content is cut off (CANON)
No layout, at any window shape, may cut off content: the title, the artist line, the fidelity readout, a badge or any other. A cut-off is never accepted as a disclosed limit, however rare the window shape that causes it; rarity sets the priority of a cure, never the lawfulness of the defect. The only exceptions are the ruled exceptions this registry names in the `registry.L2` zone table. On `NowPlayingScreen` the clearance for the title block and the fidelity readout is held by measurement outside the Tier 3 deficit cells (where the canvas cannot hold the block even at the minimum control scale, and the block can still clip): the budget reads the real rendered height of each line, measured with the styles the line draws with, takes the sleep-timer countdown row's height from the cover alone while it shows (the controls are unchanged by it), and no fixed safety margin stands in for text overhang (Geometric Canon Amendment IX, extension of 2026-12-20).

### registry.L10 — Gated controls stay in place (CANON) (Foundational)
When a feature is gated off (by edition, by policy or by any other lock), its controls stay where they are, greyed and inert. They are never removed or hidden, and no row, spacing or reason line is added or removed to gate them: the layout is identical gated or not. Hiding is never a gate shape.

### registry.L11 — Vertical-list cardinality overflow (CANON)

Where `registry.L1` governs a **row's** horizontal overflow, this entry governs a **column's** vertical overflow — the axis `registry.L1`–`L5` do not name. Every vertical container whose child count is **unbounded in practice** — its cardinality grows with user data, enrolled resources, or discovered peers rather than being a fixed small constant — MUST be a scrolling container (`LazyColumn`, or `Column(Modifier.verticalScroll(...))` for a small-but-unbounded list), never a bare non-scrolling `Column { items.forEach { ... } }`. A non-scrolling column of unbounded-in-practice cardinality is drift: its tail rows clip off-screen below the fold, unreachable by gesture, on the smallest bucket × largest realistic content.

**"Unbounded in practice" test.** A container is in-scope when a realistic maximum content set on Compact-Short (≈320×600) plus insets exceeds the viewport — even if the *typical* set fits. The canonical instance: the streaming/server list (`StreamingLibraryContent.kt`), which holds SSDP DLNA rows and enrolled Subsonic/Jellyfin/Plex rows in the same list (4 DLNA + 3 enrolled lanes ≈ 564dp+ before insets); it is a `LazyColumn(weight(1f))` keyed by `serverId`.

**Fixed-small exemption.** A vertical container whose child count is a fixed small constant known at authorship (a three-item settings group, a two-button dialog footer) is exempt — it is not unbounded-in-practice. The test is whether the count can grow with data / enrollment / discovery; if yes, it is in-scope regardless of the typical case.

Audit checks this by walking each vertical container in the diff whose child source is a collection (`forEach` / `map` over a data list) and confirming a scrolling strategy, or an explicit fixed-small justification.

### registry.L12 — One lock base (CANON)
A policy change takes effect at the next track. The policy a control is locked against is the policy the playing session was built under, as `sessionPolicyOf` derives it (architecture, "The witness of the playing session"); it is null when no session renders.
- **The Settings lock base** is that policy while the USB pipeline is active. Otherwise (no render, or a Heretical session) the live selection stands in, so a selection there greys at once, which touches no audio. The Digital Volume switch's lockout and the Settings Playback transition heading ("Crossfade", or "Seamless" with the skip clause) both read this base, and the heading never reads a scan-stamped policy. With Heretical selected and a transition length above zero, the heading reads "Crossfade" from the selection.
- **The processor lockouts** (`deriveSessionConditions`) read `sessionPolicyOf` directly, with no USB-pipeline gate: the chain is locked while that policy refuses the processor chain (Bit Perfect or the Modulated DSD creed), and it is never locked when no session renders.
- **The crossfade sliders and the Wide pickers** are shown or absent by the selected policy, never greyed.
- **BassPrint's gate** is not a fidelity-policy lockout and is not on this base. It is keyed on the normalisation source in force and on Penitent, it greys at once, and its change reaches the audio at once through the stage's Apply Now route (arch.DSP.1(d)(i), (iii)). Under Bit Perfect the policy lockout governs the BassPrint surface and the gate's line is not shown.

---

## §K — Checkbox, switch and slider

### registry.K1 — VoxCheckbox canon (CANON)

`VoxCheckbox` is the canonical checkbox component for Vox. Direct use of Material 3 `Checkbox` without the Vox-specified token overrides is a P1 finding at any UI surface.

**Tick color:** `WarmWhiteAccent`. This is the primary-affordance text token per `registry.C1` — interactive affordances that carry selection state use this token. **`Auramite` is explicitly forbidden as the tick color** — Auramite lives in the ornament category per `registry.C1`; applying it to an interactive affordance is a cross-category violation.

**Touch target:** 48dp minimum interactive area in all cases, even when the visual checkbox glyph is smaller. Enforced via `Modifier.minimumInteractiveComponentSize()`. This satisfies Geometric Canon §II.5 and Android Material accessibility guidance.

**Glyph size:** varies per `VoxScreenClass` via `LocalVoxDimensions.current`. Compact receives the smallest glyph; Large receives the largest. Specific dp values are declared in `VoxDimensions` or as sub-bucket sentinels per `registry.S1`.

**Font scaling:** label `sp` values are anchored at fontScale 1.0, the only font scale in every window of the Engine (`registry.L8`).

**Theme conformance:** all color tokens are drawn from the Vox theme (no hardcoded hex values). Background is `MatteBlack` or transparent over `MatteBlack` parent; never a local hardcoded surface.

**Pressed state:** explicit visual on finger-down (color shift, scale pulse, or equivalent). `MatteBlack` mutes the Material 3 default ripple; an explicit pressed indicator is required so the affordance remains legible on dark surfaces.

**Focus state:** visible highlight for d-pad and accessibility traversal (e.g., focus ring in `WarmWhiteAccent.copy(alpha=0.5f)` or equivalent token). Vox's dark palette can swallow system default focus indicators; an explicit override is required.

**Disabled state:** `DimWhite.copy(alpha = 0.3f)` for zero-count or otherwise non-interactive options. The component is non-interactive when disabled; tap is a no-op with no state transition.

**RTL handling:** glyph + label + count flow with text direction. No hardcoded `Alignment.Start` or equivalent LTR-only alignment. Compose `CompositionLocalProvider(LocalLayoutDirection ...)` tests must pass.

**Tick-on / tick-off animation:** ~100ms duration (Material 3 default curve, `FastOutSlowInEasing`). Respects the canonical reduce-motion signal via the codebase helper **`rememberReduceMotion()`** (`ui/util/LocalReduceMotion.kt`) — returns `true` if **any** of `Settings.Global.WINDOW_ANIMATION_SCALE`, `TRANSITION_ANIMATION_SCALE`, or `ANIMATOR_DURATION_SCALE` is `0f` (the three-key any-zero signal of `registry.H4-rm`). When reduce-motion is active, animate via `tween(durationMillis = 0)` (instant snap to final state). Implementations must use `rememberReduceMotion()` or `LocalReduceMotion.current` — **NOT** a raw `Settings.Global.getFloat(...)` inline read.

**Reduce-motion partial-compliance acknowledgment:** the `VoxCheckbox` is built on Material3's `Checkbox`, reusing existing animation, accessibility, and focus semantics. Material3 `Checkbox` drives an internal checkmark-draw animation (~150ms) that is not exposed to the call site for `animationSpec` override. The Vox-authored outer animations (pressed scale pulse, focus ring transitions) are correctly suppressed under reduce-motion via `rememberReduceMotion()`. The Material3 internal checkmark draw animation runs regardless, but is suppressed at the platform level when `ANIMATOR_DURATION_SCALE == 0f` (one of the three keys `rememberReduceMotion()` reads). This constitutes partial reduce-motion compliance — Vox-layer animations honor the helper directly; Material3-internal animations rely on platform-level scale propagation. Subthreshold for vestibular risk (short, bounded, content-driven, not looping). Forking Material3 `Checkbox` to suppress the checkmark animation independently is disproportionate; the partial gap is recorded doctrine, not a violation.

**Inaugural instance:** tickbox rows inside the sectioned filter dialog (`registry.D3`). Each row is `Row(label, Spacer(Modifier.weight(1f)), count)` with the `VoxCheckbox` as the leading affordance.

### registry.K2 — VoxSwitch canon (CANON)

`VoxSwitch` at `ui/components/VoxSwitch.kt` is the canonical on/off switch: a machined drawing, not Material 3's `Switch`. Direct `Switch` use outside it is a P1 finding (the debug verse harness and a screenshot preview excepted), as is a local palette.

**Drawing:** track 48 × 20dp, `CutCornerShape(3.5.dp)`, 1dp outline; thumb 16 × 12dp, `CutCornerShape(2.5.dp)`, inset 4dp, 24dp travel. Off: outline `#4A4A4A`, no fill, thumb `#8A8A8A`. On: outline `WarmWhiteAccent` 0.8, fill `WarmWhiteAccent` 0.14, thumb `WarmWhiteAccent`. Disabled-off: outline `#4A4A4A` 0.5, thumb `#8A8A8A` 0.38. Disabled-on: outline 0.35, fill 0.06, thumb 0.38 of `WarmWhiteAccent`. A switch locked off by bit-perfect may dim its off thumb to 0.4. The figures are bucket-invariant sentinels (`registry.S1`).

**Behaviour:** draws only from `checked`, holds no state of its own. With a callback it is a `Role.Switch` toggle with a 48dp touch target (Geometric Canon §II.5), the 20dp track centred in it; its press ripple is drawn on the track, clipped to the track's chamfer, never as a rectangle over the target. One named exception: the parametric EQ band header holds the switch in a 36dp box so the header keeps its height; the drawing overhangs the box and the space it overhangs is not clickable, so a tap on the visible switch never lands on a neighbour. With no callback it draws only, and the enclosing row owns the toggle and its semantics. The thumb slides, and snaps under `rememberReduceMotion()`.

### registry.K3 — Hairline slider canon (CANON)

Every slider draws a hairline track and a tick thumb. Hand-drawn sliders call `drawHairlineSlider` (`ui/components/HairlineSlider.kt`); Material 3 sliders go through `VoxFader` (`ui/components/VoxFader.kt`). Direct `Slider` use outside `VoxFader`, or a slider drawing of its own, is a P1 finding (the debug verse harness excepted). The player's seek bar draws through `drawHairlineSlider` as well; its tick and fill take the cover's colour (the colour the Luminous thread draws from), lifted to a lightness of at least 0.62 and eased to the new cover's colour on a track change, while its unplayed hairline stays neutral. A cover with no colour of its own falls back to the Ambient accent, as the thread does.

**Drawing:** track 1dp `#2E2E2E`; fill 1dp in the slider's colour at 0.55, from centre zero on a bipolar slider (with a 0.6 × 7dp `#555555` centre mark) or from the start; tick thumb 3.5dp wide, 15dp tall (20dp on the EQ preamp), `CutCornerShape(1.dp)`, in the slider's colour; step marks 1 × 5dp `#555555` at every step position on a stepped slider (a fine grid passes no steps and so shows none). A slider whose input is locked or disabled (bit-perfect, an inactive stage, seeking unavailable) is greyed in place: track `#3A3A3A`, fill 0.25, tick 0.4, step marks 0.5. `VoxFader` draws in `WarmWhiteAccent`; a hand-drawn slider passes its own colour. Sentinels per `registry.S1`.

**Touch:** sliders keep their container heights and the continuous-control exemption of Geometric Canon §II.5; the tick is visual only.

---

## §F — Figures

### registry.F1 — Signed decibels and steady figures (CANON)

A decibel value shown on screen uses a true minus (U+2212), never a hyphen, and is formatted under `Locale.ROOT` through `formatSignedDb` or `formatDb` (`ui/util/DecibelFormat.kt`), or the EQ's `formatGain` (`ui/screens/eq/EqFormatUtils.kt`), one decimal separator per block: `formatSignedDb` always carries a sign and prints a value that rounds to zero as `+0.0`; `formatGain` prints zero bare; `formatDb` signs only negatives. The Advanced Diagnostics screen and export files keep ASCII. Figure readouts (gain cells, preamp, headroom, reference level, range labels, the band counts) set `fontFeatureSettings = "tnum"` so their digits keep one width as values change; prose sentences do not. A fixed-width figure cell sets `maxLines = 1` and `softWrap = false`. A typed value in a numeric entry field keeps the keyboard's hyphen.

---

## ID index

Retired IDs, and cited labels that no longer head a clause of their own, and where their rule now stands.

| Legacy ID or label | Now |
|---|---|
| `registry.H10` — Drift inventory (CLOSED) | Retired. Every site it listed migrated to the canon; it held no rule. |
| `registry.A5` — Drift inventory (CLOSED) | Retired. Every site it listed migrated to the canon; it held no rule. The aphorism canon is `registry.A1`–`registry.A4`. |
| `registry.B5` — Drift inventory (CLOSED) | Retired. Every site it listed migrated to the canon; it held no rule. |
| `registry.L6` — Drift inventory (MIGRATING) | Retired from the law; the inventory held no rule of its own. Its entries are judged under `registry.L1`, `registry.L2`, `registry.S1` and Geometric Canon II.5. |
| `TM-001` (`PD-1`), `TM-007`, `TM-008`, `TM-009` — entries of `registry.L6` | Retired with `registry.L6`. By the zone each entry named: TM-001 (PD-1), chip / pill row; TM-007, search + sibling row; TM-008, token drift (see `registry.S1`) and touch-target inheritance (Canon II.5); TM-009, action row. |
| `registry.L7` as vertical-list cardinality (2026-09-13) | `registry.L11`. `registry.L7` is inset-honest calibration. |
| `registry.H1` tablet-landscape addenda (Geometric Canon Amendment IV, Lever G) | `registry.H1`, criterion 1 and the tablet-landscape paragraph. |
