---
name: Geometric Canon
description: Portrait-invariant adaptive sizing across all Vox screens. VoxDimensions system, NowPlayingScreen controls, DSP/EQ, Library/Settings/Codex. Project-root governing document.
type: project
---

# The Geometric Canon

**Law tier:** Open to amendment, except clauses marked Foundational

**Citation form:** `geometric.II.1`, `geometric.II.4`, etc. — distinct namespace from `charter.*`, `queue.*`, `diag.*`, `registry.*`.

---

### Amendment I (2026-07-12)

- **II.1 (portrait-only) is narrowed:** landscape enters doctrinal scope **for
  tablet-class devices (sw600dp+) only**, expressed as the two-pane
  `[current screen | context pane]` pattern. Phones
  (sw<600dp) remain portrait-locked — for them II.1 stands unmodified. Multi-column
  layouts remain forbidden INSIDE a pane; the pane split itself is the sanctioned
  structure.
- **II.4 (no tablet) is narrowed:** `XLarge` (600–839dp) and `XXLarge` (≥840dp) width
  buckets exist in `VoxScreenClass`, **initialized as identity copies of `Large`** and
  stepped up per-token only on visual evidence (F2).
- **New axis:** `VoxOrientation { Portrait, Landscape }` on `VoxDimensions.from(...)`.
  The short-screen spacer collapse (`heightDp < 700`) fires in Portrait only (D2).
- **Three-width doctrine (binding):** device sw600dp+ grants rotation; WINDOW width
  drives the pane branch; PANE width drives component scaling via pane-scoped
  `LocalVoxDimensions` re-provision (F4, with envelope ceiling per its F4 bound).
- II.2 (aesthetic preservation), II.3 (font scale), II.5 (48dp floor), II.6 stand
  unmodified and bind landscape surfaces equally.

### Amendment II — The Enthroned Procession (E1, 2026-07-13)

- **`ARTWORK_FLOOR` (0.55, doctrinal) becomes AXIS-AWARE:** the
  floor is a WIDTH fraction and remains doctrinal for **portrait-shaped canvases**
  (canvas aspect `contentWidth ≤ height × 1.3`, classified by the canvas's OWN
  measurement — `isLandscapeShaped()`, `NowPlayingBudget.kt` — never by device
  orientation, per the three-width doctrine). On **landscape-shaped canvases** the
  width-anchored floor is SUPPRESSED: artwork renders at the maximum the
  height-derived Tier-1/Tier-2 solve honestly permits, ceiling-clamped
  (`ARTWORK_CEILING` unmodified). Rationale: a width floor on a height-constrained
  canvas manufactures overflow by construction (the `LayoutBudgetTabS9Landscape`
  occlusion, witnessed 2026-07-12).
- **Interaction floor (II.5 extension into deficit canvases):** on landscape-shaped
  canvases the resolved artwork never falls below a **48dp square** (`TOUCH_FLOOR_DP`,
  = the II.5 tap-target floor) — deficit-class canvases (chrome exceeds canvas even
  at control scale floor) pin to 48dp with `deficitWarning = true`, to preserve the
  artwork-anchored interaction surfaces (Cantor/Charta/Pipeline-Peek). Any overflow that
  results is a cut-off under `registry.L9`, never accepted. Cohort: OS-forced squat windows (phone split-screen — Android does
  not honor the portrait request in multi-window). Phones in normal (non-multi-window)
  operation are unaffected; II.1's phone portrait-lock stands unmodified.
- **Envelope note:** portrait-classified panes WIDER than the F4 envelope
  (>720dp) retain the pre-amendment width-anchored floor and its overflow potential
  on squat heights **when standalone** (aspect band ~1.0–1.3, witnessed counterexample
  850×680 ≈ 126dp overflow; an EMBEDDED pane of that width derives to fit at Tier 3
  since Amendment VI — the two notes overlap there and VI governs) — that overflow is a cut-off under `registry.L9`, never accepted. These widths lie
  **outside this amendment's F4 envelope** by that envelope's own terms ("a pane beyond ~720dp is NOT covered and needs re-tuning"). Any change that widens pane envelopes past 720dp must disposition
  this corridor at that time.
- **Narrowed by Amendment VI (2026-09-29):** the portrait-shaped
  "unamended" pin above carries ONE structural exception — the embedded Library pane
  (`embedded = true`) at Tier 3 derives to fit instead of pinning. Every other
  portrait-shaped canvas keeps this amendment's arithmetic verbatim. See Amendment VI.

### Amendment III — Tuning Studio (RATIFIED 2026-07-15)

- **II.1 (portrait-only) gains a narrow force-rotation exception:** a phone (sw<600dp)
  MAY be forced to `SCREEN_ORIENTATION_LANDSCAPE` **solely** while the bounded, opt-in
  **Tuning Studio** full-attention surface is open — entered by explicit user tap on the
  inline EQ curve strip, released on Studio exit. This is the **first sanctioned
  *force*-rotation** in the canon: Amendment I only *unlocked* rotation for tablets, never
  *forced* a phone. Outside this one surface, II.1's phone portrait-lock stands wholly
  unmodified.
- **Mechanism (binding):** held by a dedicated
  `studioOrientationPinActive` guard, distinct from `weldOrientationPinActive`.
  `applyOrientationGate`'s own short-circuit MUST become
  `if (weldOrientationPinActive || studioOrientationPinActive) return` — a guard field alone
  is insufficient. The guard MUST be armed **synchronously at the entry trigger**, not solely
  in `DisposableEffect`, closing the sub-frame pre-arm race already fixed for Veil-Welding
  (`MainActivity.kt:1669`). Release MUST re-invoke `applyOrientationGate`, never write a
  hardcoded constant.
- **Re-entrancy:** the Studio pin is long-lived and re-entrant (unlike Veil-Welding's
  10.15s once-per-install pin). The fold-during-session case resolves on exit re-evaluation
  and MUST be enumerated at the pre-merge audit.
- **II.2, II.3, II.5, II.6 stand unmodified** and bind the landscape Studio equally —
  aesthetic character preserved, `sp` typography honored, the 48dp point-target floor
  enforced on every palette control and corner glyph.
- **Rationale:** a paint-on-curve editor's usable resolution *is* its log-frequency
  (horizontal) width; portrait cannot supply it. The surface is bounded, opt-in, and fully
  reversible — the exception is contained to the exact moment of deliberate use.

### Amendment IV (2026-09-28)

Amends **Amendment II (E1, ruling E12)** for a narrower canvas class:
**tablet-landscape.** E12 suppressed `ARTWORK_FLOOR` on every landscape-shaped
canvas but left `TOUCH_FLOOR_DP` (~48dp-equivalent) as the only floor, so a
~300dp honest solve always cleared it and the Tier-2 control co-scale loop
never ran — the play button stayed 120dp and the scrubber 40dp while artwork
starved (`NowPlayingBudget.kt`'s Tier-1 early return firing unconditionally on
this cohort; field complaint, 2026-09-27).

- **Predicate (composite, three terms — `isTabletLandscape`,
  `NowPlayingBudget.kt`):** `isLandscapeShaped(canvasHeightDp, contentWidthDp)`
  (Amendment II's own aspect classification, unchanged) **AND**
  `dims.screenClass ∈ {XLarge, XXLarge}` (a WIDTH bucket, not orientation — E8
  honored) **AND `!embedded`.** All three are required. Off this predicate —
  every portrait-shaped canvas (phone and tablet), the phone split-screen squat
  cohort, sub-600dp landscape windows, and the embedded Library two-pane
  player — this amendment changes nothing: the function's output is
  byte-identical to Amendment II/pre-Amendment-IV behavior (INV-RT-1, the hard
  portrait/non-tablet-landscape no-touch constraint which binds
  this amendment).
- **The `!embedded` term is STRUCTURAL, not geometric (F5).** A geometry-only
  predicate (the first two terms alone) is breakable: a sufficiently wide-short
  two-pane Library window (e.g. a ~720dp right pane under deep tablet-chrome
  insets) satisfies BOTH geometric halves while composing inside the SAME
  `Scaffold`/`innerPadding` as the standalone route — disclosed by device measurement rather than suppressed by a false rationale. The embedded pane's exclusion from tablet-landscape
  treatment therefore rests on the explicit `embedded` flag threaded from
  `NowPlayingScreen(embedded = true)` (the Library two-pane call site,
  `MainActivity.kt`), not on any aspect/width computation — proven by
  INV-RT-7, a byte-identity grid driven with `embedded = true` across both the
  portrait-shaped embedded band AND the wide-short geometric-hole cells.
  **Declared:** the Library two-pane is the SOLE two-pane host of
  `NowPlayingScreen` (exactly two call sites in `MainActivity.kt` — the Library
  right pane, `embedded = true`; the standalone route, default `false`). A
  future host that embeds the screen must pass `embedded = true`, or it
  inherits the standalone tablet-landscape budget.
- **Lever A — fixed tablet-landscape control co-scale.** A NEW branch inside
  `resolveNowPlayingBudget`, tried BEFORE the (unamended) Tier-1 early return,
  fires only when the composite predicate is true: it solves at a single fixed
  `LANDSCAPE_CONTROL_SCALE` (**0.60**, F2 — ruled after on-device
  side-by-sides of 0.70 / 0.65 / 0.60; it equals the existing `SCALE_FLOOR`, so
  controls never go below what the Tier-2 cascade already permits on any bucket;
  play 120→72dp, scrubber box 40→24dp) co-scaling the play cluster and scrubber, and returns
  that solve directly, ceiling-clamped (`ARTWORK_CEILING` unmodified), if it
  clears `effectiveFloor`. A deficit canvas (the fixed scale does not clear the
  floor) falls through UNCHANGED to the existing Tier-2 chase loop and Tier-3
  deficit fallback — one added branch in the one function, not a second
  cascade. **Lever-A monotonicity:** shrinking controls only ever subtracts
  chrome from the vertical budget, so the recovered artwork fraction can only
  be **≥** what the pre-amendment cascade would have solved for the same
  canvas — never a regression, never a new overflow (INV-RT-2).
- **Lever B — NowPlaying-local tablet-landscape spacer trim.** On the SAME
  composite predicate, the two spacer terms the budget's own vertical solve
  consumes (`spacerSm` 16→12dp, `spacerXs` 10→6dp) are trimmed; off the
  predicate they are `VoxDimensions`' own values, VERBATIM. This trim is
  **NowPlaying-local** — `VoxDimensions` itself is NOT amended (a landscape
  override inside `VoxDimensions.from` would silently reach all 85 files that
  read `spacerSm`/`spacerXs` under `app/src/main`, far outside this
  amendment's surface). The six physical `Spacer()` sites in
  `NowPlayingScreen.kt` (header→pager, center/edge-page artwork→title ×2,
  pager→scrubber, scrubber→transport, transport→bottom) read the RESOLVED
  spacer fields (`ResolvedBudget.spacerSm`/`spacerXs`) instead of
  `voxDims.spacerSm`/`spacerXs` directly; every other spacer read in that
  screen is untouched.
- **Lever C — tablet-landscape budget slack (F2, 2026-09-28).** On the SAME composite predicate the artwork solve
  subtracts `LANDSCAPE_SAFETY_MARGIN_DP` (8dp) instead of `SAFETY_MARGIN_DP`
  (20dp). The 20dp figure absorbs Material3 `Trim.None` text-padding drift and
  was calibrated on Compact-Short phones; on the tablet-landscape canvas the
  drift is near zero (VoxTablet 1280×800 at 20dp: 26dp of unused pager slack
  below the badge; at 8dp, 14dp remains). Off the predicate `SAFETY_MARGIN_DP`
  applies verbatim. Result at the ruled tuning (VoxTablet, gesture nav): art
  ~230→326dp at 1280×800, ~68→166dp at 1024×640.
- **Lever D — tablet-landscape queue-open floor (rulings 2026-09-28: a 24dp minimum on the device visual).** The E3 queue-open clamp (`queueOpenArtScale`,
  `ProcessionLogic.kt`) derives the art's shrink so the freed gap clears the
  queue rail + margin, but its fixed floor (`QUEUE_OPEN_ART_SCALE_FLOOR`, 0.35)
  overrode that derivation on squat canvases and left the rail 8–24dp INTO the
  art at 1024×640. On `ResolvedBudget.tabletLandscape` (the same composite
  predicate, now surfaced on the budget because the UI reads it) the floor is
  DERIVED — `LANDSCAPE_QUEUE_OPEN_ART_MIN_DP (24) / honestArtDp`, capped at the
  old 0.35 so it only ever releases — and the art concedes exactly what the rail
  needs (1024×640: 50dp of art under gesture nav, 26dp under 3-button, rail
  clear at both; 1280×800 unchanged). Off the predicate the old constant passes
  verbatim; portrait never calls the function. Stated boundary: a canvas so
  squat that `honestArtDp − 116 < 24` lands on the minimum and overlaps again
  — no matrix cell does at font scale 1.0, and in every window of the Engine
  font scale IS 1.0 (Amendment V — the font-scale pin).
- **Lever G — the header strip yielded on tablet landscape (ruled 2026-09-29).** On
  `ResolvedBudget.tabletLandscape` the Now Playing screen reserves NO header
  strip: the outer top padding (16), the inline header row (28) with its
  wordmark, the lux underline (1) and the header→pager spacer (12) are neither
  drawn nor budgeted — `headerStripDp` (`NowPlayingBudget.kt`) resolves to the
  breathing band alone, `LANDSCAPE_TOP_BREATH_DP` (8; ruled the same day), and the other 49dp
  goes to the
  artwork (1024×600: 126→175dp; 1024×640: 166→215dp; 1280×800: 326→375dp).
  The collapse chevron and the overflow button
  (`AmbientStyleMenu`) REMAIN, floated in the top corners of the pager Box at
  zero reserved height over the registry.H12 top scrim, 28dp each
  (registry.B2 exception 1 unchanged). Off the predicate the strip is the
  pre-change sum verbatim and the header row renders as before (INV-RT-1, R4).
  This is the registry.H1 hero-framing exception carried to its end on the
  one posture where the canvas is shortest: the hero keeps the row's height,
  the affordances keep their corners.
- **The Now Playing fidelity readout is two lines on every route.** The conditional third line once drawn there ("ReplayGain not
  applied — native DSD", copy never ruled) was STRUCK by ruling 2026-09-28, and the Pipeline Card's matching NATIVE DSD row was STRUCK by a second ruling the same day: ReplayGain has never been a
  fidelity-surface fact; the yield to native DSD is engine behaviour, recorded
  in the diagnostics snapshot and drawn nowhere. The layout budget's diag-panel
  formula models two lines and the panel draws two.
- **Font scale (ruling 2026-09-29):** the font-scale cure (Levers E and F, the drag arbiter, the L7/L8 amendment, INV-RT-11/12/13)
  is RULED OUT WHOLE and is not in force — the ruling is stated in Amendment V below. Font scale is PINNED
  to 1.0 at the Activity context, app-wide — Amendment V. No Now Playing cohort is
  font-scale-sensitive because no surface is.
- **The centre page's swipe-down reads the active overlay LIVE** (accepted 2026-09-29; the one survivor of the font-scale cure): pre-change
  the branch read a stale `activeOverlay` captured at the handler's last
  restart, so long-press (Pipeline card) then swipe-down past 80dp opened the
  Charta OVER the card. `rememberUpdatedState` cures it; the handler's keys,
  node and shape are the literal pre-change ones.
- **Nav-mode classification is honest about chrome, not just insets
  (folded into this amendment's own predicate
  arithmetic — no change to the predicate's SHAPE, only to what canvas height
  it is evaluated against).** The standalone Now Playing route does not sit
  directly on the raw window: it composes inside `MainActivity`'s
  `Scaffold(bottomBar = VoxBottomBar)`, and `VoxBottomBar`'s Material3
  `NavigationBar` (80dp, absorbing the system nav inset, always
  space-reserving) is chrome the OS-only inset figures (registry.L7's
  advisory 48dp gesture / 72dp 3-button) never modeled. Device-measured true
  tablet chrome (`VoxTablet` 1280×800 @ 160dpi, 2026-09-28):
  **137dp gesture-nav, 161dp 3-button-nav** — `TABLET_CHROME_GESTURE_DP` /
  `TABLET_CHROME_3BUTTON_DP`, `NowPlayingBudget.kt`. A real listener's nav-mode
  *setting alone* can flip a near-boundary canvas's classification (e.g. a
  nominal 850×750 canvas classifies portrait-shaped under gesture-nav chrome
  but tablet-landscape under 3-button-nav chrome) — disclosed, not hidden;
  every classification claim in the test suite is evaluated at BOTH the
  OS-only advisory depths and the true Scaffold-chrome depths.
- **Invariants added:** INV-RT-1 (portrait/non-tablet-landscape byte-identity,
  R4), INV-RT-2 (no forced overflow / Lever-A monotonicity), INV-RT-3 (touch
  floor: the play control keeps a ≥48dp point target — 72dp at the ruled scale;
  the scrubber, a full-width continuous control, is exempt from the point-target
  floor per footnote ² and stays at or above its existing Tier-2 floor), INV-RT-4
  (structure untouched — no composable added/removed/reordered, every gesture
  handler attaches to the same node; the centre page's swipe-down branch reads
  the active overlay live — a value read, not a structural change; **amended for Lever G, 2026-09-29: on `tabletLandscape` only,
  the inline header row, lux and
  header→pager spacer are not composed and the collapse chevron and
  `AmbientStyleMenu` are composed last in the pager container Box — the one
  sanctioned structural change of the amendment; every gesture handler still attaches
  to its pre-change node, and off the predicate INV-RT-4 stands whole**; **amended again by name for Amendment VII, 2026-10-20: ONE unconditional wrapper Box around the transport Box, the verse band a LATER SIBLING of the pointer-swallow Box, composed only while the verse is shown; every gesture handler on its pre-change node; pixel-, semantics- and gesture-identical off the verse, witnessed by the collapsed-zone baseline rows**; **amended again by name for Amendment VIII, 2026-11-12: the entry chevron, hosted at the screen's `BoxWithConstraints` level after the Column and placed over the pager container's bottom with no layout space (COLLAPSED and LUMINOUS; R36, R43), and, in LUMINOUS only, the stage a root sibling under the content column over the whole screen with its gestures on a layer over the pager container (R35; **amended again by name for R77, 2026-11-15: on three sibling hosts, the pager container's layer, the header row's host and the lower zone, Amendment VIII**), the lit background a later sibling of `VerseSubstrateLayer`, the summoned controls being the existing transport (its swallow Box raised over `VerseOverlay` while summoned, R17), the bottom bar inert and the content reaching the screen's bottom (R40), the pager's vertical gestures gated off, and the fade layers attached only while fading; NORMAL, COLLAPSED and the embedded pane identical in pixels, semantics and gestures, carrying six layout observers (a seventh, on the verse host, wherever that host composes: R77) and the bottom bar's one size observer (Amendment VIII, "What is and is not identical outside LUMINOUS")**), INV-RT-5 (queue-open: `queueOpenArtScale`
  derives from `honestArtDp` and adapts; the squat-canvas overlap this line
  once carried is CURED by Lever D — see INV-RT-8), INV-RT-6 (queue-open
  whole-canvas fit measured at every matrix size, not worsened), INV-RT-7
  (embedded-pane byte-identity at every geometry, including the geometric-hole
  cells, via the structural `!embedded` lock), **INV-RT-8** (tablet-landscape
  queue-open: the freed gap clears rail + margin wherever
  `honestArtDp − (rail + margin) ≥ LANDSCAPE_QUEUE_OPEN_ART_MIN_DP`; device-
  witnessed at 1024×640 under both nav modes), **INV-RT-9** (off
  `tabletLandscape` the queue-open call passes `QUEUE_OPEN_ART_SCALE_FLOOR`
  verbatim; portrait keeps its literal 0.55), **INV-RT-10** (the fidelity
  readout draws at most two `labelSmall` lines above the badge on every route;
  pinned by `UndecimatedVoiceWitnessTest`), **INV-RT-11** (font scale is 1.0 in every window of the Engine, root
  and Dialog alike — Amendment V; `EngineFontScalePinComposeTest`).
- **Out of scope (unchanged):** sideways reflow of any
  row, side-by-side art/controls, header/metadata/fidelity-line/times-row/
  outer-padding, `ARTWORK_FLOOR`/`ARTWORK_CEILING`/`LANDSCAPE_ASPECT_THRESHOLD`/
  `TOUCH_FLOOR_DP` values, `VoxDimensions` tables themselves, every
  portrait-shaped canvas, every screen other than Now Playing.

### Amendment V — The Font-Scale Pin (2026-09-29) (Foundational)

**Reverses the former constraint II.3.**
Ruled: the Engine never scales its fonts and never follows
the OS "Font size" setting; its text keeps its designed size.

- **Mechanism:** `MainActivity.attachBaseContext` — the one Engine-authored Activity
  (library-merged activities, such as Play Core's unlaunched dialog wrapper, draw no Engine
  text and stand outside the pin), hence the one context every window of the Engine
  inherits — applies an override `Configuration` whose only set
  field is `fontScale = 1f`, defined once in `FontScalePin` (`overrideConfiguration()`;
  `pinned(context)` re-bases any other context on the same override). `resources.configuration.fontScale` reads 1.0 on every OS
  setting; Compose derives each window's `LocalDensity` from that window's context, so the
  root window, every `Dialog` and every `Popup` compose at 1.0 and every `sp` resolves at the
  design-time size. The numpad's refusal and the Sanctum
  tables' 1.3 caps (`SanctumScreen.kt`, 2026-05-21) were absorbed — dead beneath
  the pin, gone (no dormant code).
- **Why the context and not the theme:** the pin was first placed as a
  `LocalDensity` provider at `VoxMachinaSecundusTheme`. The device witness of the EQ numpad at
  OS 2.0 showed its text scaling: a Compose `Dialog` is its own window on its
  own `AndroidComposeView`, whose root re-provides `LocalDensity` from the window's context, so
  a theme-root provider stops at the window boundary. The context lies beneath every window;
  the theme provider was withdrawn as dead beneath it.
- **Outside the Engine's windows — stated, not silent:** two transient text surfaces carry
  Engine-authored copy but are drawn by the system, where no context the Engine passes reaches
  (the first of this amendment's two poses — ruled 2026-09-29, the stated wall stands; the second — Bold
  text / Display size — ends the "Outside the Compose root" bullet below; further bullets follow it).
  **Toast** text (`Toast.makeText`, 46 sites — `FontScalePinSourceTest` counts them): for apps
  targeting Android 11 or higher the framework hands a text toast to the system to draw
  (`getView()` returns null; gravity and margins are no-ops — Android 11 behavior changes, "Text
  toast API changes"); the Engine targets 36, so on API 30+ every toast follows the OS setting
  whatever context is passed. On API 29, the one supported level below, a toast inflates
  in-process from the context passed — and every site passes a pinned one: the Activity's at 43
  sites, and at the three sites that must outlive the Activity (`PlaybackViewModel`'s
  regrant-denied toast; the share craft's toast, `ShareWitnessCraft.toast`, process-lived;
  `CodexScreen`'s frontispiece summons) the application context re-based
  by `FontScalePin.pinned`. That the re-based context reports 1.0 is witnessed on-device
  (`EngineFontScalePinComposeTest`); that an API 29 toast inflates its text from the context
  passed is traced against the platform source (AOSP `android10-release` `Toast.java`: the
  inflater is the passed context's), NOT witnessed — no API 29 image is held. Stated as such. The **media notification** (`PlaybackService`, `MediaStyle`, no
  custom `RemoteViews`) is SystemUI chrome. Neither the API 30+ toast nor the notification is an
  Engine window; the pin's reach ends there. Extending the ruling past that wall would mean
  replacing toasts with an in-window notice — a separate decision, NOT taken here.
- **Outside the Compose root — all three accounted for:** the Sanctum share renderer
  (`SanctumShareRenderer.kt`) composes its card on its OWN `ComposeView` and provides its own
  `LocalDensity` (`CARD_DENSITY` / `CARD_FONT_SCALE`, a render parameter that overrides the
  inherited 1.0 by design). The Shared Witness card (`ShareWitnessRenderer.kt`) composes through the same `composeOffscreen` on its own `ComposeView`
  with its own fixed `LocalDensity` (`SHARE_CARD_DENSITY` 2 / `SHARE_CARD_FONT_SCALE` 1.15, screen
  class Regular; the 1.15 is the image's own typographic scale, a ruled value, not an OS lever): a fixed-canvas render parameter, so the image is layout-stable whatever the
  device's font setting. Its backdrop (G2, the Great Wheel as a still) is painted after the capture, off the main thread, and
  laid under the card; every exported pixel is opaque.
  The Sanctum card is restyled in the Shared Witness card's look: a transparent card
  root, its lifted tokens and translucent panels (panel scale k = 2.981; the section headers on their own k), and a
  per-page frame (hairline, filigree marks, footer numeral) drawn by the renderer, not the card. The
  Great Wheel lies behind it as a gear train down the card (below). Every page is opaque; its fixed-canvas parameters are
  render parameters, not an OS lever, on the same footing as the Shared Witness card's.
  The home-screen widget (`LesserWitnessRemoteViewsBuilder.kt`) inflates as
  `RemoteViews` in the LAUNCHER's process, beyond any composition local — so its three
  layouts (`res/layout/widget_lesser_witness*.xml`) declare every text size in **dp**, the
  one unit the OS "Font size" setting cannot scale (`tools:ignore="SpUsage"` marks each site
  deliberate; pinned by `LesserWitnessWidgetTextSizePinTest`, a JVM source pin). The ruling
  is unscoped and so is the pin: no Engine text surface
  follows the OS "Font size" setting. Two other OS text levers — Bold text
  (`fontWeightAdjustment`, API 31+) and Display size (`densityDpi`) — are neither pinned nor
  named by the ruling as read; posed and **ruled
  2026-09-29** — left as the OS renders them,
  neither pinned nor accommodated; no change follows. The Toast pose was ruled
  the same day, the same way: the stated wall stands as the record. Both of this amendment's
  poses are CLOSED.
- **Doctrine retrued:** `registry.L8` ("`sp` units remain `sp` — Vox does not suppress,
  override, or replace the system fontScale mechanism") REVERSED; `registry.L7`'s
  "fontScale-blind by construction" — found FALSE in code at the reopen (the budget consumes
  measured text heights) — is now TRUE by construction, the measured heights being the 1.0
  heights. Audit is at 1.0 only; there is no other scale beneath the root.
- **Invariant:** **INV-RT-11** — with the OS "Font size" at its largest (2.0), the Activity's
  `resources.configuration.fontScale == 1f`, and `LocalDensity.current.fontScale == 1f` in the
  Activity's root window, inside a Compose `Dialog` and inside a Compose `Popup` (the primitive
  beneath every `DropdownMenu`) opened from it; pinned on-device by
  `EngineFontScalePinComposeTest` (instrumented — it raises the OS setting itself through
  `UiAutomation` and restores it; the JVM has no Compose harness). The widget's layouts carry
  no `sp` text size — `LesserWitnessWidgetTextSizePinTest` (JVM). Device-witnessed 2026-09-29
  on `VoxTablet` at OS font scale 2.0 vs 1.0: Now Playing (1024×640 3-button and 1280×800
  gesture), the EQ numpad Dialog and the Library sort `DropdownMenu` (a Popup) — identical
  accessibility trees Each window class is witnessed, not
  inferred: the Dialog inference was wrong once.
- **Dissent on record (one sentence):** the pin shuts out listeners who rely on the
  OS large-text setting; the ruling stands.
- **What was excised with the ruling:**
  Lever E (queue-rail label-line shedding), Lever F (deficit scroll + minimum whole + the
  explicit pager-box height), `ProcessionDragArbiter` and its 19 pins, the instrumented rail
  height test, INV-RT-11/12/13 as first written, the INV-RT-4 amendment, the L7/L8 amendment.
- **Retired with the ruling:** every screenshot-preview cell that
  rendered an OS font scale above 1.0 (`AssayRevealPreviews`, `CantorObscuraPanelPreviews`,
  `SelectAllClearAllHeaderRowPreviews`, `EnrichmentSourceProgressSectionPreviews`,
  `HvcSliderRangePreviews`, `CodexAeternaPreviews`, `TextContrastScreenPreviews`) — they
  witnessed a state the Engine can no longer reach; their 1.0 siblings stand.

### Amendment VI — The Whole Pane (2026-09-29)

Narrows **Amendment II's INV-E1a** ("portrait-shaped canvases execute the exact
pre-amendment arithmetic") by ONE structural exception, and nothing else. Ruled: the clipping of the embedded pane is to be cured;
the cure may change nothing else, and it reaches
no further than that pane.

- **The defect:** the embedded Library-pane Now Playing (`NowPlayingScreen(embedded = true)`) is portrait-shaped by aspect, so on a squat window it kept the
  width-anchored `ARTWORK_FLOOR` and Amendment II's Tier 3 pin. Witnessed on VoxTablet
  at 1024×600 (pane canvas 463dp × 394dp, Large): the pin demanded 217dp of art on a
  canvas with 94dp to give; the column overflowed by ~123dp, the art's top slid under
  the pane, the artist and format lines slid under the scrubber. Also at 1024×640
  (503dp canvas, 134dp to give), and — hand-figured and pinned in test, not device-
  witnessed — at the house 1280×800 under 3-BUTTON chrome (639dp canvas, 507dp
  content: 279dp demanded, 270dp to give, a 9dp overflow).
- **The rule:** on `embedded == true` ONLY, at Tier 3 ONLY, `artworkFraction` is the
  largest art that FITS with every control at `SCALE_FLOOR` (the figure Tier 2's last
  step computed and rejected), raised to the 48dp-equivalent `touchFloorFraction`
  where even that is under the touch floor — Amendment II's own landscape-shaped Tier 3
  rule, applied through the structural `embedded` predicate instead of the aspect one.
  `deficitWarning` stays `true`; control sizes stay at `SCALE_FLOOR`.
- **What does not move (R2):** Tier 1 and Tier 2 are untouched, so
  the pane still tries for 0.55 first and every embedded cell that fits today is
  byte-identical (INV-WP-3; INV-RT-7 narrowed by name to "identical outside Tier 3;
  identical in every field but `artworkFraction` at Tier 3"). Off `embedded` the Tier 3
  expression is verbatim (INV-WP-2): standalone portrait keeps the 0.55 pin (INV-E1a
  holds there unchanged), standalone landscape keeps the touch-floor raise, tablet-
  landscape (Amendment IV) is not read by the clause at all (R4 orthogonal).
- **Rejected wider clause (on record):** classifying the embedded pane landscape-shaped
  throughout would shrink the ART at full controls on panes where Tier 2 today shrinks
  the controls — a visible change on panes that fit. Chrome trimming is a pane redesign,
  and the fidelity readout beneath the artist line (format line + badge) is **never cut**
  (`geometric.VI.1`).
  The fit is the whole remedy; the art yields, the truth does not.
  *(The floating chevron (R36) takes no layout space and anchors below the
  readout's last line, never over it (R38).)*
- **geometric.VI.1 — The fidelity readout is never cut (Foundational).** The format line and the fidelity badge beneath the artist line on Now Playing are the fidelity readout. It is never cut, on any pane or window shape, to recover height; space is recovered from the artwork, the controls, the spacing or the header strip. The one exception is the LUMINOUS state, where the readout fades out with the rest of the player apparatus. In every other state the readout is never cut.
- **Envelope note amended:** Amendment II's note covers panes WIDER than 720dp
  standalone; this amendment covers the SQUAT embedded pane of any width the two-pane
  host admits (≥ 320dp). The two overlap on a wide squat EMBEDDED pane, where this
  amendment governs at Tier 3 — II's note now carries that qualifier.

---

### Amendment VII — The Vacated-Zone Host (2026-10-19)

Adds ONE ambient-only surface to Now Playing and records the bottom-extension doctrine
that until now lived only in code comments (D-AMB). The placement ruling,
2026-10-19: the verse lives in the space the hidden transport controls vacate — not on
the artwork tile, not in the pager's flanks. Entry is by the listener's tap on one
stationary control (Fork A → A2); nothing changes for a lyricless track.

- **The bottom-extension doctrine (recorded, not amended):** when the transport collapses
  (ambient mode) the transport Box fades to `transportAlpha = 0` but STAYS IN LAYOUT, so
  nothing above it moves; the ambient substrate is rendered at 1.1× pivoted at its top and
  never translates, so the zone it already covers becomes visible (`AmbientStyleAuramiteShimmer`
  render structure); `AmbientBackground`'s scrim stops ease toward transparent as
  `bottomExtension → 1` so the substrate fills the exposed zone (**amended 2026-12-05:** the
  filmed styles, those `categoryOf` calls Cinematic, keep the scrim's last stop at `MatteBlack`
  alpha 1 at every `bottomExtension`, since a film cannot paint past its box; the film dissolves
  into the tab row's slot instead of ending on a hard edge; `ambientScrimFloor` is the one rule,
  and the Luminous veil takes the same floor); the Closing Vigil countdown
  stays inside the transport's alpha wrapper so it fades with the controls. The rule those
  comments state — **nothing floats over the bottom-extension zone** — stands.
- **The exception, by name:** while the controls are collapsed AND the listener has
  shown the verse (`isVerseShown`, sticky across tracks, overlay round trips and controls
  restores — it ends only with the process; POSE-7, 2026-10-21), the verse band is composed in the transport's vacated footprint: a
  bottom-anchored host of height `2·resolved.spacerXs + resolved.playButtonSize` read from
  `ResolvedBudget`, excluding the Closing Vigil row (left as invisible dead space when a timer
  runs, so the band never changes height mid-lyric); 40dp gutters both sides, the text measure
  capped at `readingColumnMaxWidth`; a `MatteBlack` smoothstep scrim (36/36dp ramps, plateau
  0.58 — 4.68:1 for `SoftWhite` over white) drawn behind the host; `bodyLarge` with the
  class's `artistNameDeltaSp`, pitch = fontSize × 1.375; the sub-legible floor stated in ROWS
  (≥ 3 rows for either kind, Q18) from `ResolvedBudget`, never dp and never `deficitWarning`.
  Below the floor, in the embedded pane, and for a track with no carrier, every state is
  pixel- and semantics-identical to pre-change (INV-IV-4a). Font scale is pinned (Amendment V).
- **INV-RT-4 amended by name (above):** one unconditional wrapper Box around the transport
  Box (a conditional wrapper would dispose `TransportControls`' cog state); the band is a
  LATER SIBLING of the pointer-swallow Box, never its child (the swallow consumes at Initial
  pass parent-first, so a child is dead to touch); every gesture handler stays on its pre-change
  node; the band claims vertical drag only — no tap, no long-press, no horizontal motion, and a
  diagonal lyric flick never reaches the pager. **The hit-order premise is amended by name for R77 (Amendment VIII, 2026-11-15):** in LUMINOUS the band's freedom from the stage's gestures does NOT rest on this sibling order. The
  lower stage zone is hosted at the screen's `BoxWithConstraints` level, after the Column, and so is hit before every node
  of the Column, the band included; the band and its controls keep their touches only because that zone is cut at the
  verse host's measured top. The sibling order still governs the band against the transport's swallow, as written. Two predicates, never one: draw alpha tracks
  `1 − transportAlpha` under `ModulateAlpha`; pointer input and semantics gate on the IMMEDIATE
  collapsed boolean, never the animated float, so nothing of the band can take the Play tap
  during the 300 ms restore. **The restore edge CUTS (D42, ruled on the eye
2026-10-21):** on the collapse flag's true-to-false edge the band and its scrim leave in ONE
  frame while the controls fade in over 300 ms; nothing of the band lingers past a restore, and
  the choice it showed is untouched (POSE-7) — the next collapse composes it again without a tap.
- **The one alpha rule and its carve-out:** the host, the scrim and every line's rest alpha are
  `ModulateAlpha`; no RenderEffect anywhere. ONE named exception (SURFACED): a CUT, NON-ACTIVE verse line takes
  `CompositingStrategy.Offscreen` and a `DstIn` vertical gradient over its cut zone only
  (≤ 16dp, zone depth grows with the cut) — the hero-title `fadingEdges` pattern of
  `registry.L2` — so a cut reads as a cut and never as a severed glyph (the cut-off law). The
  active line keeps its hard cut (Q19).
- **Registry:** `registry.L2` gains the zone row "Vacated transport zone — bounded reading
  band". `registry.S1` 40dp gutters as bucket-invariant sentinels; `registry.B2` 48dp control
  floor; `registry.V1–V3` the control's plain navigation voice ("Show lyrics" / "Hide lyrics").
- **Rejected shapes (on record):** the artwork-tile corner overlay (struck by the placement ruling); a third floated child beside the floated pair; a per-logical-line
  edge factor (refused on the eye); any extent cue, tooltip, hint or in-verse menu.

### Amendment VIII — The Luminous State (ratified 2026-11-11; amended for the refine pass R35–R73, 2026-11-13; amended for R77, the whole-screen stage, 2026-11-15)

Adds a third Now Playing state beyond the Immersive Collapse. Ruled 2026-11-11, as founded (the clauses below state it as amended): a state of full immersion without
controls, in which a waveform plays over a photographic ambient background; the player's ordinary
apparatus (the fidelity badge and the album art included) is gone; the cog or the Emblem sits centred above the seekbar,
and what lies below the seekbar is unchanged.

- **The three states:** NORMAL → COLLAPSED (the Immersive Collapse) → LUMINOUS, one `PlayerLevel` with one writer.
  `isPlayerCollapsed` is derived as `level ≥ COLLAPSED`, so every surface keyed on the collapse (the verse band, the
  bottom bar) reads LUMINOUS as collapsed. The embedded pane never shows LUMINOUS and carries none of its nodes
  (INV-RT-7; "What is and is not identical outside LUMINOUS", below).
- **geometric.VIII.1 — The Luminous visuals are a visualizer, not an instrument (Foundational).** The Luminous visuals (the thread, its trails, the blooms, the Gilded Standard and the Great Wheel) are a meditation visualizer, not a measuring instrument. Their bar is that they are correlative to the music, pretty and smooth. Pixel identity to an earlier render and precise signal truth are not required of them. This never extends to the fidelity readout, the audio path or any user-facing claim about the signal, which remain under fidelity truth.
- **The readout exception (`geometric.VI.1`):** in LUMINOUS only, the header, the art pager and the fidelity readout fade out
  over 300 ms. The pager stays composed and remains the only skip path. Everywhere else the
  readout is never cut (`geometric.VI.1`).
- **The floating chevron (R36, 2026-11-12; this
  retires G3's chevron band):** in COLLAPSED and LUMINOUS the breathing double chevron (a 20dp glyph, as the header
  chevron's is, R18; the ◈ `WitnessGlyph`'s breath, hoisted and shared) floats, centred, in a 48dp touch target
  (`TOUCH_FLOOR`, the budget's `TOUCH_FLOOR_DP` floor). It takes no layout space and `resolveNowPlayingBudget` solves
  the whole canvas, so the pager is the same size in NORMAL, COLLAPSED and LUMINOUS.
  - **Its host (R43, 2026-11-12):** the chevron
    is hosted at the screen's `BoxWithConstraints` level, after the Column (so it still draws over the pager, the
    banners and the corner pair), and not in the weighted pager container, whose bounds end above the descended
    target: the target lies within its parent's bounds. In LUMINOUS it descends by the same amount and on the same
    curve as the seekbar (R42, below), and never covers it. A behavioural tap test pins the host
    (`LuminousChevronHostComposeTest`).
  - **R38:** the target's top sits at the LOWER of two places: the container's bottom
    edge, lifted by `CHEVRON_SEEKBAR_CLEARANCE` (8dp; R70),
    and the bottom of the centre page's last line (the fidelity readout), measured from the page's own layout
    (`floatBelowContentInHost`), so it never covers the readout. Where the content runs low it may lie below the
    container, and it may lie over an error bubble. NORMAL carries no chevron.
  - **Its touch is bounded (R43's cure, R68 B6):** the live part of the target ends at the descended seekbar's top.
    At rest (COLLAPSED) the part of the target below the container's bottom takes no touch, so the seekbar's top zone
    keeps its own; a scrub that starts at the seekbar's edge stays a scrub. Where the readout runs to the container's
    bottom the live height may therefore fall below 48dp in COLLAPSED (**a ruled limit**, 2026-11-13: the seekbar's top zone keeps its own touch).
  - **R64, in LUMINOUS only:** the chevron shows only with the summoned controls. Its alpha is a
    cross-fade by the LUMINOUS progress between its two homes, the rest-state fade (`1 − transportAlpha`, shown in
    COLLAPSED) and the controls' fade (`lerp(1 − transportAlpha, controlsAlpha, luminousProgress)`, R68 C6), and its
    touch is derived from that same alpha, live at half or more, so it is never visible and dead nor invisible and live.
    A hidden or fading chevron installs no pointer node. A chevron tap does not reset the hide timer; it leaves
    LUMINOUS anyway. *(Amended 2026-11-21:)*
    Back leaves the player and keeps LUMINOUS (an open overlay closes first); opening the player again, by any entry,
    shows LUMINOUS. If the player was opened while DSP held the shell slot, Back returns to DSP (ruled 2026-11-21;
    the reverse path is not built). The inverted chevron is the one way down to COLLAPSED.
    While the player fades out after a close, at every level, it takes no touch (a transparent `swallowPresses()` cover composed over it in its shell
    crossfade wrapper, so nothing in it is on the hit path; keyed on the transition's target; a reversal restores touch at once; VP-1, 2026-11-21).
  - **R67, amended by name by R77:**
    the 48dp summon square over the hidden chevron's descended footprint is retired. The lower stage zone (R77, below)
    covers that footprint and the hidden control area down to the verse host's top (the whole of it when no verse
    host composes); a TAP there summons the controls, a press alone does not.
    The zone is composed before the chevron, so the chevron, when it is live, is hit first where the two overlap (on the
    landscape-shaped canvas its below-seekbar target lies inside the zone's rectangle during the controls' fade-out).
- **INV-RT-4 amended by name (above):** in LUMINOUS only (the Player Visualizer's band, INV-RT-7 (f), is the one
  named behind-content layer outside LUMINOUS, the content host's first child; it is not the stage):
  - the stage is a root sibling over the whole screen (R35), between the scrim and the content column, so the
    header, the picker, the chevron, the seekbar and the transport draw over it; it carries no pointer node, and its
    gestures (tap, swipe up, the pager's horizontal drag) sit on THREE transparent sibling hosts carrying the one
    `luminousStageGestures` modifier from one definition under one gate, composed in LUMINOUS only (**amended by name
    for R77**, 2026-11-15;
    the clause formerly read "a transparent layer filling the pager container"): (1) the
    layer filling the pager container, above the pager, as before; (2) a `matchParentSize` Box in the header row,
    composed after the collapse chevron and the wordmark and before the picker (absent on tablet landscape, which has
    no header row: two hosts there); (3) the lower zone, at the screen's
    `BoxWithConstraints` level, after the Column and before the floating chevron (R77, below). No stage gesture and no
    swallow sits on an ancestor of a node that takes a touch (the two P0s of the withdrawn shape, R77); it votes for the high frame rate while LUMINOUS is shown
    (`preferredFrameRate`, R60 C2), and its root box's alpha is the 300 ms
    arrival;
  - the lit background is a later sibling of `VerseSubstrateLayer` in the ambient block, composed while the fade or
    LUMINOUS is live;
  - the summoned controls are the existing transport, not a row of their own (R17): while summoned its swallow Box
    is raised over `VerseOverlay` (`zIndex`), its pointer swallow is replaced by a non-consuming touch observer, its
    `disabled()` semantics are lifted, and its wrapper's alpha is the controls' 300 ms fade;
  - the pager's vertical gestures are gated off;
  - the bottom bar goes inert and the content reaches the screen's bottom (R40–R42, below);
  - the fade layers attach only while the fade runs (`luminousFading`).

  **What is and is not identical outside LUMINOUS (§ui.U2, INV-RT-7).** Identical to the pre-change screen, in NORMAL,
  COLLAPSED and the embedded pane: every drawn pixel, every semantics node, every pointer handler and every gesture,
  and the absence of every LUMINOUS node (the stage, the lit background, the hush and grain, the three stage gesture
  hosts of R77 (the pager container's layer, the header row's host and the lower zone, which exist in LUMINOUS alone),
  the fade layers, the seekbar's alpha layer and observers, which exist only while the fade or LUMINOUS is live and
  never in the embedded pane). NOT identical, by name:
  - (a) **Six layout observers** (`onPlaced` / `onGloballyPositioned`) exist in every state, the embedded pane
    included: on the screen's `BoxWithConstraints` (the chevron host's root top), on the pager container (its root top
    and height), on the fidelity readout (its bottom, R38), on the seekbar (its live top), on the transport wrapper
    (its top, written to the light only while the light exists) and on the wrapper's first spacer (the transport row's
    top, the chevron's touch limit, R70b). **A seventh (R77)** sits on the verse host's own Box and exists only where
    that host composes (the standalone screen in COLLAPSED and LUMINOUS; never NORMAL, never the embedded pane): it
    writes the host's root top at rest, and a disposal effect beside it clears the value when the host leaves
    composition. They draw nothing and add no
    semantics and no pointer handler; they write snapshot integers that are read only in layout and placement phases.
  - (b) **`VoxBottomBar`** carries one `onSizeChanged` observer in every state (it caches the bar's body height for
    R40).
  - (c) **The chevron** is the amendment's own addition in COLLAPSED (R36), hosted as above. Its alpha and touch read
    `luminousProgress` and `controlsAlpha`, both 0 outside LUMINOUS, so in COLLAPSED they are `1 − transportAlpha`
    (R68 C6). On the landscape-shaped canvas only, the COLLAPSED chevron lies below the seekbar's scrubber by design
    (R70b): the one R70–R73 change that is not inert outside LUMINOUS.
  - (d) **Two derived values** read the controls' state: the transport wrapper's alpha is `max(transportAlpha,
    controlsAlpha)` and the seekbar's timestamps collapse on `collapsed && !controlsVisible`; each equals its pre-change
    value wherever `controlsAlpha` is 0 and `controlsVisible` false.
  - (e) **The ambient styles** change in every Now Playing state, by ruling and with the look identical:
    the pre-blur of Blur, Dual Parallax and Prismatic (R60 C6, below) and the own graphics layer and cached orb brushes
    of Chromatic Drift and Bokeh (R68 D2).
  - (f) **The Player Visualizer**: with the Settings > Display
    toggle "Player Visualizer" ON, NORMAL and COLLAPSED (never the embedded pane, never while the level is LUMINOUS)
    carry one added composable, the **band**, behind the content: the content host's first child (after the scrim and
    the stage, earlier root siblings; before the content column), sharing the host's top and size. It draws the stage's own thread (the crisp sprite and its keylines, the bloom fields, the trails;
    the Great Wheel's free-thread geometry and look, in the cover's colours) through the stage's own light and painter,
    in a strip the full width of the player host (the Scaffold's side insets apply, as to the stage) centred on the seekbar's scrubber line (its height, `SOUNDING_LINE_BAND_HEIGHT_DP`, is a
    bucket-invariant ornament-extent sentinel, as the H12 scrim's 80 dp is, tuned by eye), so today's untouched bar, its timestamps, the
    transport and the art draw over it (ruled 2026-11-21).
    Its one layer is a single `graphicsLayer` (the fade's alpha, clipped to the band; the stage's own `graphicsLayer { alpha }` precedent); at rest it fades to
    nothing and then draws nothing, so the player at rest is today's player. It has no `RenderEffect` (its blur is the
    trail worker's CPU stack blur), no semantics node and no pointer handler, and it makes no fidelity claim (no
    scale, no clipping cue). It is not the stage: it holds a light and one trail ring, never the stage composable, its
    metal, its gestures or its surge. On a chevron exit from LUMINOUS the band composes at once while the stage is
    still composed for its 300 ms fade; the stage no longer polls then (`running` is false), so the band is the one
    poller and the two pictures only crossfade. With the toggle OFF this clause holds unamended; the byte-identity witness stays
    green toggle-off, and toggle-on for the embedded pane.

  Where the bottom reach is 0 (NORMAL, COLLAPSED, the embedded pane, and the outgoing LUMINOUS screen during a player
  close, Kept Immersion) no reach Spacer, padding or offset node exists.
  The tablet corner chevron is not composed while LUMINOUS.
- **The bottom bar goes inert, the reach and the descent (R40–R42;
  2026-11-12):**
  - **R40:** on the Now Playing overlay in LUMINOUS `VoxBottomBar`
    composes no pointer node and no item over its footprint, only a spacer of the same height (its body height cached
    from the live bar, its navigation inset read live); COLLAPSED keeps its swallow; until the bar has been measured
    once the live bar stands. *(Amended 2026-11-21:)*
    the bar stops being inert on the exit's first frame (only the reach is held through a chevron exit's fade-out);
    on an entry from another surface the live bar first fades out over the crossfade, swallowing as in COLLAPSED, and
    the spacer replaces it once faded. The Now Playing child of the shell crossfade then reaches the screen's bottom
    (its sibling keeps `innerPadding`) and hands the screen the bar's
    footprint, the Scaffold's own `innerPadding.bottom`, as `bottomReach`: the one bar-height value, never measured
    twice. It is nonzero only in LUMINOUS on the standalone overlay (and a chevron exit's fade-out; on a player close
    it drops on the first frame, left as is unless the device shows it); the embedded pane gets 0. The
    art's solve sees exactly the canvas it saw before (`maxHeight − bottomReach`); the Column's trailing
    `Spacer(bottomReach)` takes the same height out of the pager container; the ambient keeps its old box. So the art,
    the container, and the seekbar and transport at rest are where they were. `LuminousBarReachComposeTest` proves
    that the play target fires in LUMINOUS, the footprint fires no nav item, COLLAPSED still swallows and NORMAL's
    items fire.
  - **R41:** the stage, its hush and grain, the lit cover and the veil span the taller root box, to
    the screen's bottom (the navigation inset included, as the mock's window does). The Filament and Cog centre on the
    stage, below the status bar; the Emblem stays at 46% of the stage's height.
  - **R42:** the seekbar and the transport wrapper (with the Closing Vigil countdown and the verse
    band it holds) descend by the reach less the navigation inset (read, never consumed) times `luminousProgress`, by an
    `offset` in the placement phase only: 0 on the first frame in, the full footprint at LUMINOUS, 0 on the last frame
    of a chevron exit (on a player close, 0 from the first frame; Kept Immersion). `luminousProgress` IS the shell's reach tween (R68 F10), so the reach and the descent end on one frame.
- **The controls:** the EXISTING Now Playing transport row, at its normal size (2026-11-12, R17:
  this amends L6's "minimal"). It is the last item of the column and, in LUMINOUS, descends with
  the seekbar to hug the bottom (R42, above); it is summoned by fading its wrapper in over 300 ms; it stays composed at
  alpha 0 when hidden, as in COLLAPSED, so the cog's state is never disposed. Its timestamps show while the controls
  are up, fading with them (R24). **The seekbar fades with the controls (R71, 2026-11-13;
  amends "the seekbar above it is never
  touched"):** its alpha is `min(1, controlsAlpha + 1 − luminousProgress)` (1 outside LUMINOUS; equal to the controls'
  fade at full LUMINOUS; it never dips while the arrival and the entry summon rise together; the sweep's curve, kept
  by ruling, 2026-11-13), and while the controls are
  hidden or fading it never scrubs: hidden or fading out, the lower stage zone lies over it and takes the touch;
  fading in, the zone has already drawn back to its top and it swallows (**R71's press-summons
  clause is amended by name by R77**: a tap there summons, a horizontal drag begun there skips; the old residue, a dead
  drag begun on the hidden seekbar, is gone). **A ruled limit, amended for R77:** on a summoned entry the
  seekbar is drawn whole from the first frame but takes its own touches only once the controls are half faded in, about
  150 ms; in that window the zone has already drawn back to the seekbar's top (less its ring) and the seekbar still swallows, so a touch on it does nothing. The alpha layer attaches while the fade
  or LUMINOUS is live (`luminousFading`); the live press observer, the swallow and the `disabled()` semantics attach in
  LUMINOUS only. **R67, amended by
  name by R77 (2026-11-15, fork F2: summon on TAP, not on press):** a tap on the hidden control area summons
  the controls, through the lower stage zone that covers the hidden seekbar and transport; a press alone no longer
  summons, or every swipe begun low would raise them. The hidden seekbar and transport keep their swallow and carry no
  summon observer; beneath the zone they receive nothing. **The removal of the header strip's summon (ruled 2026-11-13) is
  amended by name by R77:** the header row is stage (a tap there toggles the controls, a horizontal swipe skips, a swipe
  up summons); the picker itself still does not summon and opens with the controls left as they are. A tap on the stage toggles
  them: hidden summons, up hides, except within 400 ms of the entry summon (R68 C7),
  so a quick double tap on the entry chevron does not undo the entry (R77 leaves this hold-off as it
  was). A press anywhere in the live control zone
  resets the 4 s hide timer, and the Closing Vigil countdown shows with it. While paused it stays up over the lyric
  text: **a ruled limit** (2026-11-12).
  - **The raised transport covers the WHOLE verse band while it is up (R21 and R23).** The full-width
    row is raised over the band, so while the controls are up the lyrics can be neither scrolled nor touched, and
    shuffle and repeat cover the band's swap and toggle. The lyric text stays visible under the row. Once the controls
    hide, the band is reachable again.
  - **Look and touch are two derives.** The LOOK (the wrapper's alpha, the raise over the band, the cog's state) follows
    the visible fade alone, from its first frame to its last, so nothing pops on a departure from LUMINOUS. The TOUCH
    (the lifted swallow, the press observer, the enabled semantics) is live only while the controls are summoned and at
    least half visible, and drops the instant they start to hide. In the fade tails the raised row swallows, so a nearly
    invisible row never fires a button. Fading in, the lower stage zone has already drawn back to the seekbar's top (less its ring), so
    a touch on the row does nothing; fading out, the zone lies over the row again (R77), so a tap there is a stage tap
    and summons the controls, and a swipe there skips.
  - **The summoned cog (R22):** while the controls are on screen the transport's cog is not
    collapsed, so its flame and heat glow are drawn and its effects may throw sparks; NORMAL, COLLAPSED and the embedded
    pane are unchanged. **A ruled limit (R26):** the cog's effects capture that state when they launch, so a
    pause made while the controls are hidden throws no sparks; a pause from the visible transport does. The player
    cog's code is untouched.
- **The whole-screen stage (R77,
  2026-11-15).**
  Amends, by name: L5 and L6 ("on the stage only"), R17's summoning-tap clause, R67, R71's press-summons clause, the
  removal of the header strip's summon, INV-RT-4's Luminous clause and INV-RT-7's node list (above), and Amendment VII's hit-order
  premise.
  - **One modifier, three sibling hosts.** `luminousStageGestures` is reused as it was: a horizontal drag scrolls the
    pager's own state with the pager's own fling, so there is still ONE skip path; a tap toggles the controls; a swipe
    up summons. It is defined once, under `!embedded && luminous`, and hosted on the pager container's layer, the
    header row's host and the lower zone. The pager's scroll predicate is read by all three.
  - **The lower zone.** Full width, in the chevron's host. Its top is the pager container's bottom. Its bottom is ONE
    expression, read in the layout phase: the seekbar's measured top (its rest top plus the descent of this frame)
    less the seekbar's own widened touch ring, `widenedRingPx` of the scrubber's height and the framework's minimum
    touch target (the clause "the seekbar's measured top" is **amended**, 2026-11-15)
    while the controls are SUMMONED, from the first frame of their fade-in to the instant they start to hide (the zone therefore never lies over a summoned control block, and a stage
    tap cannot hide the controls from over it); otherwise the verse host's measured top (its rest top plus the wrapper's descent
    of this frame) whenever that host composes; otherwise the host's bottom. It stays composed for the whole LUMINOUS
    stay and only its bottom edge moves, so a drag in progress survives a summon. It takes no layout space, and neither
    does the header host (INV-RT-1).
  - **The rule.** Controls hidden: the header row, the pager container, the gap the descended controls leave and the
    hidden seekbar and transport are stage (down to the verse host's top when that host composes). Controls up: each control keeps its own touch; the header row, the
    container and the gap above the seekbar are stage. The picker is a live button in every state.
  - **Stated limits (ruled 2026-11-15):**
    - *The gutters and top seams are not stage*: the Column's side gutters (20 / 24 / 28 dp,
      Compact / Regular / Large) beside the header and the art, the 16 dp above the header (8 dp on tablet landscape),
      and the rule and spacer between header and art (9 / 13 / 17 dp; 9 dp on a Regular or Large screen under 700 dp
      tall). To be reopened only if they are felt on the device. These figures are upper bounds on what is felt: the
      header host is 28 dp tall, and the framework's widening of a small target toward 48 dp may let it answer a few dp
      into the seams above and below (unwitnessed).
    - *The lyric footprint* (F3): whenever the verse host composes (a track with lyrics, shown or
      not, and through the host's exit fade) the zone stops at the host's top. The band takes no swipe and a tap on it
      does not summon; with the lyrics off, only the toggle answers in that footprint (before R77 a press there
      summoned the controls, R67: that is withdrawn with the press-summon). No cut-out is built around the toggle. The
      strip below the host (the Column's 16 dp bottom padding and the navigation inset) is not stage either (F3), nor is
      it while the controls are up. While the host lingers through its 200 ms exit fade it is inert and the zone still
      stops above it.
    - *The control block while the controls are up* (F4): a drag on the seekbar scrubs, and the margins beside the
      buttons only restart the hide timer. "Tap to summon, then swipe low" therefore does not skip while they are up.
      For the 150 ms of the fade-in a touch on the control block (the seekbar, its labels, the spacer under it and the
      row) does nothing at all: the cost of keying the zone on the summon, ruled with it.
    - *A second tap hides.* The stage tap is a toggle, and only the ENTRY summon carries a hold-off. A tap anywhere on
      the stage (the header row, the art, the gap above the seekbar) straight after a summon by tap, by swipe up, by
      the pause edge or by a press on a control therefore hides the controls again, the fade-in included; a quick
      double tap on the stage is a net nothing. So it was on the art before R77; it now holds across the whole stage.
    - No region that is not stage gives any feedback to a touch.
      While playback is paused the controls stay up (the hold suspends the timer), so this is the standing state of a
      paused screen: a swipe across the seekbar there scrubs.
    - A press alone on the hidden control area no longer summons (F2): the summon comes on the release of a tap,
      however long the finger rested (the tap detector carries no long-press), and never from a touch that became a
      drag. Two fingers in two hosts do not both drive the pager: it is a hand-off, the second host's `scrollable` pre-empts the first on the one pager state (accepted). The screen's edges belong to the
      system's back and navigation gestures, as in the normal player.
    - *While the pager is settling from a skip,* a press on any stage host is taken by the pager's own scroll (it
      catches the settle, as a press on the pager does in the normal player), so a tap there neither summons nor hides.
      Before R77 this held on the pager container alone. The picker and the live controls are not stage and still
      answer during a settle.
    - A horizontal skip on the stage does not restart the 4 s hide timer (only a summon does), as before R77.
    - *Widened touch rings.* The framework widens the touch of a pointer node shorter than its minimum touch target
      (48 dp) by half the shortfall on each side, where nothing else is hit directly; a directly hit sibling
      outranks that ring.
      - *The seekbar's ring is the seekbar's* (the lower-zone clause above): 4 dp at the 40 dp scrubber, 6 dp at
        36 dp, 12 dp at 24 dp, about 13 dp at the 21.6 dp floor. Above the ring the zone answers; a spacer of
        `spacerXs` (6 to 10 dp) lies between the pager container and the seekbar, and where the ring is taller
        than that spacer plus the descent of the frame (the 24 dp and 21.6 dp scrubbers, in the first dp of the
        glide) the zone has no height and the part of the ring above the container's bottom is taken by the
        container's own layer, as since G5. The chevron, a direct hit composed later, outranks the ring wherever
        the two overlap.
      - *What comes back with the ring (as before R77; docketed, not ruled):* a touch in the ring reaches the
        seek Box by the framework's near-hit and passes by the modifiers on the slider's outer Column. So it does
        not restart the hide timer (a scrub holds the timer itself and a tap-seek summons), and during the 150 ms
        of the fade-in, when the seekbar's own bounds swallow, a drag or a tap begun in the ring still scrubs or
        seeks. Where seeking is disabled the ring answers nothing.
      - *While the zone is shorter than 48 dp* (the first part of the glide in, never at rest) its own touch is
        widened too and the nearer edge wins, so the upper part of the seekbar's ring may answer as stage then
        (unwitnessed).
      - *The header host* is 28 dp tall and so answers about 10 dp above and below the header row: about 10 of
        the 16 dp above it, and 9 to 10 dp of the rule and spacer below (read from the layout, unwitnessed; not
        ruled). The "not stage" figures above are therefore upper bounds.
      - *NOT cured and not posed:* the 10 dp of the 28 dp picker's widened ring to its left answers as stage.
    - On the frame a verse host composes (its first, or again after a track change) the zone still has its previous
      extent, because the host's top is measured in that frame's layout and read in the next; the host is at the first
      frame of its own fade-in then. Docketed (it is a builder-stated limit, not a ruling).
  - **Accessibility:** no semantics are authored and none removed, and no accessibility summon action is added. The
    `scrollable` inside `luminousStageGestures` carries the framework's own scroll actions while the pager's predicate
    holds; the pager container's layer has carried them since G5, and the header host and the lower zone now carry the
    same (three nodes where there was one). Clearing them would be an accommodation and waits on a ruling.
  - **Proof:** structural pins on the real screen file for each order dependency (`LuminousWiringStructureTest`,
    `LuminousBottomReachStructureTest`), the container host's among them (before the error bubbles and before the
    tablet-landscape corner pair, which must stay above it). The hit tests (`LuminousWholeScreenStageComposeTest`)
    run on a REPLICA host: the real modifiers, the real controls state and a real pager, with stand-in leaves for the
    seekbar, the transport, the verse host and the picker; every tap is injected with a sub-slop move. They prove the
    pieces and the replica's order; the real file's order rests on the structural pins, and the real screen on the device witness.
- **The Standard's fit and the transport's drop (R70–R73, 2026-11-13):** on a
  height-limited stage the Emblem fits above the controls: its floor is the transport wrapper's top at full LUMINOUS
  descent (stable through the glide), the ring, waterline and water never cross it, the ring top never rises above
  its unfitted top, and where the floor binds the Emblem is centred between the stage top and the floor (R70, R70c,
  R70d, R73). Its side margin is the content gutter plus 4dp, so the ears never touch the gutter; the thread may
  bleed past it (R73). The exact
  fit is in "The Emblem's geometry", below. On the landscape-shaped canvas only, the chevron floats below the
  seekbar's scrubber, in COLLAPSED and LUMINOUS alike (R70b), and the transport descends a further 16dp, capped by the
  navigation inset and scaled by the LUMINOUS progress (R72). **A ruled limit:** in that placement
  the chevron's live touch may fall below 48dp where the drop is short.
- **The lit background, by name (R55; no longer an offscreen layer):** the veil and the lit cover
  are plain draws in the root box, the screen's box and never taller (in LUMINOUS the root box reaches the screen's
  bottom, R41). The lit background makes no offscreen layer, runs no live blur and no `renderEffect`, and uses no
  runtime shader effect (Convention #11).
  - **The light field:** the worker's mask field: the thread's strands and trails, blurred once a tick off the main
    thread by the shared stack kernel, at a sigma of 3.5% of the box's short side (R30; from the box's own measured
    size, never the device configuration). It is written where the cover lands and where the old one leaves (R68 C3),
    and is 0, so that no mask is built, while no cover is shown.
  - **The cover:** decoded blurred (the colour matrix first, then a Gaussian of 28dp, at a quarter of the box's size and
    a quarter of the sigma, on every API level) and drawn as ONE plain `drawRect` whose paint shader is the cover
    composed with the light field by `DST_IN`, at 0.95 times the stage's arrival. Its canvas carries a plain
    `graphicsLayer()` (no alpha, no offscreen buffer; R60 C1), so a frame's tick re-records that layer alone. It reads
    only the cover's URI, never the style, so it serves every admitted background alike. A track change crossfades the
    new cover in over 1.4 s (two draws while it runs), never a cut.
  - **The veil and the scrim: one plain draw.** A black veil at a fixed alpha (0.55 times the stage's arrival,
    uncalibrated until judged by eye) dims the ambient background beneath it in LUMINOUS only, as the dim base the
    light reveals. The ambient's readability scrim is folded into the same node (the ambient draws none while the lit
    background is composed) and does not fade with the stage, as the ambient's own never did; its last stop takes the
    ambient's own floor for the displayed style (`ambientScrimFloor`, Amendment VII, amended 2026-12-05), so a filmed
    style leaving LUMINOUS keeps its black bottom through the fade. **Its reach (R20, R31):**
    the ambient background paints below the box in the collapsed reveal zone, up to its own fence
    (`AMBIENT_BOTTOM_REACH`, twice the box's height; the top and the sides are fenced to the box). The veil is a plain
    draw of that reach from the root box (no layer of its own, so nothing clips it during the 300 ms fade), so no
    ambient is seen undimmed. The cover's canvas stays the root box's own size: the light is the stage's, far from the
    bottom edge, so the reveal zone shows the veiled ambient.
  - **Fixed radii:** every blur radius in the Luminous look is fixed: the worker's light fields at 2, 5 and 12dp (the
    three blooms), the mask's, and the cover's. The Cog's light wrap is the 12dp field's sprite again at a fraction of
    its gain (R60 C5: `(0.12 + 0.2·glow)/(0.35 + 0.25·glow)`), not a fourth field. The Luminous look has no animated
    blur radius and no per-frame `renderEffect` (the Adreno use-after-free class). This rule scopes the Luminous look;
    for the existing surfaces it changed, see R60 C6 below.
  - **No API split:** the worker blurs the fields, and the cover decodes with the Gaussian, on every API level.
  - **Hush and grain (R39):** the hush (the paused picture sinking to half dark) and the grain (a bitmap noise tile,
    only at full arrival) are the screen's own overlay, drawn above the stage and below the content column, in their
    own plain graphics layer (no alpha, no offscreen buffer; R52), never blended into a transparent layer, down to the
    same `AMBIENT_BOTTOM_REACH` as the ambient and the veil, so no edge shows at the box's bottom where the nav buttons
    were. The cog is still cropped by the stage's own edge.
  - **Offscreen layers, by name.** The Filament and Cog makes none. Its edge fade (the thread's light erased toward
    both sides over 7% of the width each) is baked into the worker's sprites and fields, and so into the lit mask's
    field, not drawn by an offscreen group. The Emblem makes two, each bounded: the metal's PLUS blob layer (bounded to
    the blobs' union, R47; kept by R55's build because its radius moves every frame) and the still water's (R64,
    below). Its marks, its glow pools and its echoes are shaders and plain draws (R68 D3).
  - **Reaching surfaces outside LUMINOUS (R60 C6, with that scope stated):** Blur,
    Dual Parallax and Prismatic no longer call the live `blurredAlphaLayer`. In every Now Playing state they pre-blur at
    decode through one funnel (`ambientBlurRequest`, `PreBlurredLayer`): on API 31 and above a Gaussian at a quarter of
    the box with a quarter of the sigma (R48's `GaussianBlurTransformation`; Dual Parallax at 120 and 40dp per slot,
    Prismatic at 36dp with each channel matrix applied before the blur, and its `chromaAngle` read in its layer lambda);
    below 31 the StackBlur at the old fractions. `blurredAlphaLayer` remains for Cantor, Now Playing's rack-focus art
    and AlbumDetail. This changes those styles outside LUMINOUS by ruling; it is not a LUMINOUS-only effect. **R68 D2 likewise:**
    Chromatic Drift and Bokeh each draw in their own plain graphics layer, with one unit radial brush per palette role
    built once per palette instead of a brush per orb per frame (the look identical; they are the immersive seed, R66).
- **The Emblem's geometry:** the stage is the Now Playing root box, from below the status bar to the screen's bottom (R35,
  the mock's window; in LUMINOUS the box reaches under the inert bar, R41, as amended at R40 for the entry fade and the player close; W and H are the stage's), and the Emblem is
  centred across it, at 46% of its height unless the floor binds:
  - centre `(W/2, 0.46·H)`;
  - outer radius `Ro = min((W/2 − margin)/1.095, 0.38·H)`, where `margin` is the content gutter
    (`voxDims.horizontalPadding`) plus `EARS_GUTTER_CLEARANCE` (4dp) (R73), and 1.095 (`EmblemGeometry.EARS_OUTER`) is
    the ears' outer edge in outer radii (their centre 1.07 plus half their 0.05 width), so the ears never touch the
    gutter and the thread may bleed past it;
  - **the floor fit (R70, R70c, R70d, R73):** `layout(w, h, density, marginPx, floorPx)` takes `floorPx`, the top of the
    control/lyrics area (the transport wrapper) at full LUMINOUS descent, in the stage's pixels (infinite until
    measured; stable through the glide). Where `0.46·H + ROOM_BELOW·Ro` would pass it, `Ro` becomes the lesser of the
    value above and `(floor − the unfitted ring top)/(1.03 + ROOM_BELOW)`, and the centre moves to the middle of the band
    between the stage's top and the floor, never above where the unfitted ring top would be and never so low that the
    waterline and its gap pass the floor. `ROOM_BELOW` is the waterline (1.04) plus its gap (0.05) plus the water's
    least reach (0.30), in outer radii. A floor that does not bind changes nothing. A floor change is applied once it has
    held 250 ms (the Vigil row's fade moves it every frame);
  - every other proportion is the mock's, as a ratio of `Ro`, never a bucket field;
  - the metal (the ring, the three wear layers, the fixed light and the three echo rings, R62) is prerendered off the
    main thread once per `Ro`, pixel size and density (a height-only change that leaves `Ro` alone renders nothing);
  - until a new size's metal lands, the old metal is drawn scaled to the new `Ro`.
- **The stage's metal, its trails and their lifecycle (R27, R32, R44 retired by R68, R45, R46):**
  - the stage owns its renderers: one holder, made inside `LuminousStage`, holds both renderers, each with the trail ring
    that is its worker lanes and light fields (R53–R57, R60 C3). The metal and the trails are rendered on entering
    LUMINOUS (the stage is composed only while the fade or LUMINOUS is live). NORMAL, COLLAPSED and the embedded pane
    hold none of it and pay no prewarm; the one named exception is the Player Visualizer's band (INV-RT-7 (f)), which,
    toggle on and outside LUMINOUS, holds its own light and one trail ring, armed and released on the stage's own
    lifecycle and freed when it leaves composition, and, while it has faded to nothing and the feed is not live,
    released and held empty, its light unstepped (L9: rest costs nothing it does not draw). **R44's keep-warm is retired (R68;
    to be witnessed on the device: if the rings land visibly late on
    entry, R44 returns);**
  - the holder releases the metal and the trails when the stage leaves composition (after the 300 ms fade-out), on
    ON_STOP (R27: about 20 MB is not held while the app is backgrounded), and, for the outgoing
    renderer, once a variant pick has swapped it out (below). It re-renders on ON_START (the effects are keyed on a
    counter that rises at every ON_START), so the rings or cog are briefly absent on return. A frame tick that lands
    after the release starts no worker (the ring's released latch, R68 B2);
  - **R45:** the metal's draw alpha fades in over 300 ms from the moment it exists, derived
    from its presence and never latched; the thread is untouched;
  - **R32's limit, as R46 narrowed it:** a render that fails (an
    out-of-memory, or a set that a release superseded) is re-issued at most ONCE, and only while the same renderer is
    still the displayed one and its epoch has not moved. The 3-try retry is cut: it could re-render a renderer that had
    been swapped out. If the re-issue fails too, the metal stays as it was, absent or the old set, until the next layout
    change or return to the foreground. The renders stay serialised process-wide. The stage's one `delay` is the floor's
    settle (a wait on a layout figure), never a render retry and never in the frame loop.
- **The Emblem's still life (R59, R62, R63, R64):**
  - **Echo rings (R62):** three very large, faint, defocused rings
    concentric with the Emblem (radii 1.25, 1.6 and 2.0 × `Ro`; each a worn rod, rendered at a quarter resolution and
    blurred once with the metal), drawn first, under the metal, on every admitted background. Only their arcs above and
    below show on a tall stage, and the outer two are clipped to the bands where they show (R68 D4, a fill saving: the
    look is as ratified). They turn slowly, each by a fixed fraction of one of the Emblem's own rings' per-frame motion,
    unwrapped across ±180° and re-wrapped, so no rotation snaps (R63).
    Their brightness and movement stand as raised by eye (R63: brightness by 15%, movement by 20%).
  - **Glow pools on the rings (R59):** the thread's mid (5dp) light field also lights the
    rings: one plain PLUS `drawRect` of the ring bitmap cut by that field (`SRC_IN`).
  - **Still water (R62; R64):** a dim mirror
    under the Emblem. The echoes and the ring are drawn flipped about a waterline at `cy + 1.04·Ro`, inside one
    `saveLayerAlpha` bounded to the water's strip (at most 0.9·`Ro` tall), cut by an ease-out ramp (alpha `1 − t²`) and
    composited at 0.55. Its reach ends 0.05·`Ro` short of the transport wrapper's live top, so it follows the glide and
    fades out before the controls and the lyrics; with no room it is clipped shorter or not drawn. The stage sits above
    the veil, so the veil never darkens the water; the hush and the grain darken it as they darken the Emblem.
- **The Filament and Cog's geometry:** stage-relative, as a ratio of the stage, never a bucket field.
  - The free thread runs edge to edge, `x = W·(−0.01 + 1.02u)`. Its full scale is `0.3·H`, eased to the axis over the
    last 7% at each side. Its trails recede to `(W/2, 0.29·H)`. Exposure is metered over the whole stage.
  - The near cog is centred on the screen, with `rTip = 0.49·long`, `rRoot = 0.86·rTip`, `rBore = 0.9·rRoot`. It is
    cropped to the stage (`clipToBounds`, the screen's edge) and lies under the header, the chevron, the seekbar and
    the transport, which draw over it.
  - Its metal is stored at 1/4 scale, prerendered off the main thread once per size at one fixed blur. Its rim is
    tinted each frame by one paint write.
- **The far cogs of The Great Wheel (R69):**
  four huge,
  dark, blurred
  silhouettes behind the near cog (slate blue-black, alpha 0.36 to 0.55: the smaller, the fainter and blurrier, which
  reads as farther; tip radii 0.36, 0.24, 0.30 and 0.17 of the stage's long side; 16 to 22 teeth), hand-laid so that each
  crosses or touches a frame edge and its partner lies beyond the frame. None sits near the thread's centre, and the
  thread stays the brightest thing on screen. They are drawn first (above the lit cover, below the blooms) as ALPHA_8
  bitmaps tinted by one paint colour, with no rim and no bounce: never lit metal. They are prerendered with the near cog
  (`CogMetal.far`, one-eighth scale, each blurred once at its own sigma), so the epoch, release, arrival, retry and swap
  rules above serve them without a mechanism of their own. Each turns on its own ring of the Great Wheel's turning
  instance at `RATE_COG · 0.25 · rNear / r` (every one slower than the near cog, the sense varied; a pure rotate of a
  wrapped angle, so R63's seamlessness holds), and a seek's nudge reaches each by its rate's weight. 
- **The Great Wheel as a still:** the share card draws the wheel behind its content, off-stage,
  through the UNCHANGED `FilamentCogPainter.drawFarCogs` / `drawCog` and `CogMetalRenderer.render(max(w, h))`, fed by a stock
  `LuminousLight` in the FILAMENT_COG variant that is never ticked (every angle 0, the resting rim tint, the palette snapped by
  one long colour step); no `LuminousStage` and no new `LuminousVariant`. Under it, the cover blurred and darkened
  (`WidgetBlurHelper.prepare(..., maskCorners = false)`), stretched over the card as the stage stretches its lit cover, and
  veiled by the card's ground at 0.45, since without the thread the whole cover would be lit
  brighter than the stage ever shows it. No thread (F2), no sparks, no randomness.
  **A second consumer, the Sanctum card:** the
  same unchanged painter and the same never-ticked stock light, the default palette, no cover, no veil, no cover blur. Not
  `render(max(w, h))`: the metal is rendered once off the main thread at a fixed 1,620 px, and `SanctumGearTrain` lays
  page-width gears (frames 3,240 px) down the pages' stacked coordinates, centres at y = 1,620 + k × 2,603.6, x alternating
  centre, +1,393, centre, −1,393, far cogs on the centred gears only. Each page draws its own window, clipped, so the train
  joins seamlessly at every break and no card-sized or page-sized bitmap exists. A failed metal render strikes the pages
  plain on matte black. The Shared Witness description above is unchanged.
- **The variant swap (R13):** a pick renders the incoming variant's metal while the outgoing
  variant stays on screen. The stage switches only when that metal has landed, then releases the old. The history,
  the reader and the colours carry across untouched. The trails do not: each renderer owns its own ring and the two
  geometries differ, so the incoming thread starts empty and its present line arrives within a frame or two (R68;
  accepted by ruling).
- **Turning:** one turning foundation (`TurningKinematics`), with the player cog's values and the stage's own. The
  player cog is unchanged and pinned (`CogTrajectoryPinTest`). The stage holds two instances of its own: the Emblem's
  three rings (3, −2.2, 3.8 deg/s), from which the echo rings derive (R62, R63), and the Great Wheel's five (the near cog
  at 1 deg/s, then one per far cog, R69). Only the shown one turns. On a track change it surges (L7, R1, R9). A seek
  moves it with the cog's own gestures: the whip and the scrub (R10); on the Great Wheel the nudge reaches each far cog
  weighted by its rate.
- **The picker** keeps its 28dp hero-row exception (`registry.B2`, `registry.H1`) and its button is exactly the
  ordinary ambient mode's: no disc and no change of tint in LUMINOUS (R19, 2026-11-12). In LUMINOUS its menu
  offers the sleep timer first, as in the ordinary menu, then two sections:
  - "Immersive Background": the three photographs, Chromatic Drift and Bokeh (R61; Glass Vigil pulled, R63), in the
    mode's own slot. **R66:**
    the first seed of the slot is Chromatic Drift for every listener, whatever their ambient
    style, and a stored name that the admission set rejects is reseeded to it and persisted; a slot already seeded keeps
    its value;
  - "Visualizer": The Gilded Standard (code `EMBLEM`, "the Emblem" in this canon) and The Great Wheel (code
    `FILAMENT_COG`, "the Filament and Cog" in this canon), in the mode's own variant slot (default The Gilded Standard,
    R12). The names are ruled, R65; only the labels changed, never the stored values.

  Each section's heading labels the choice it edits.

---

## II. Constraints and Invariants

1. **Portrait-only.** (Foundational) Landscape is explicitly out of scope. No multi-column layouts. No landscape-mode adaptations whatsoever. *(Narrowed by Amendment I, 2026-07-12: tablet-class sw600dp+ devices gain two-pane landscape; for phones this constraint stands unmodified. Further excepted by Amendment III, 2026-07-15: a phone may be force-rotated to landscape solely while the bounded, opt-in Tuning Studio full-attention surface is open.)*
2. **Aesthetic preservation.** (Foundational) Rounded corners doctrine, color palette, font family (Outfit), font weights, ambient background behavior, badge behavior, pill geometry — all unchanged. This canon adjusts *size and spacing*, never *character*.
3. **System font scale is pinned.** (Foundational) The OS font scale is not honored: it is pinned to 1.0 at the Activity context, app-wide (Amendment V). `sp` values remain `sp` in source and resolve at the design-time size. Nominal design sizes in `Type.kt` and at call sites are adjusted per width bucket; no second scaling layer is added on top of the pinned scale.
4. **No tablet.** The classification stops at "Large phone" (≥ 410dp). Tablets are excluded. *(Narrowed by Amendment I, 2026-07-12: `XLarge`/`XXLarge` buckets exist as identity copies of `Large`, stepped up only on audit evidence.)*
5. **Tap target floor: 48dp for point targets.** Discrete tap targets (buttons, chips, icon buttons) must maintain a minimum 48×48dp touch area regardless of visual size. `minimumInteractiveComponentSize()` or explicit padding wrappers enforce this where visual size falls below 48dp. Full-width continuous controls (sliders, scrubbers) are exempt — their touch area is governed by their container height, which only needs to be sufficient for vertical finger travel, not a 48dp square.
6. **Governing document compliance.** Charter, diagnostic surface charter, queue charter, and the UI invariants are unaffected — this canon is pure layout composition. No new laws are introduced.
