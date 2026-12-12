/*
 * Vox Machina
 * Copyright (C) 2026 MagosVox
 *
 * This file is part of Vox Machina. Vox Machina is free software: you can
 * redistribute it and/or modify it under the terms of the GNU General
 * Public License, version 3 only, as published by the Free Software
 * Foundation, with the additional terms and the additional permission in
 * ADDITIONAL-TERMS.md.
 *
 * Vox Machina is distributed WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.voxmachinaaudio.player.ui.util

import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Screen-class classification for width-bucketed layout scaling.
 *
 * Buckets are derived from width (dp). Height is not a bucket axis; a
 * separate short-screen rule collapses spacers when screenHeightDp < 700 —
 * gated to [VoxOrientation.Portrait] only. The rule is portrait-gated by design,
 * not by arithmetic:
 * un-gating it would let phone-shaped short-screen compensations degrade pane
 * heights on the flagship landscape canvases, contradicting the locked
 * landscape shapes — the gate exists to keep those two concerns separate,
 * not because landscape canvases measure under the 700dp threshold.
 *
 * Boundaries:
 *   Compact  — below 360dp   (budget / old phones)
 *   Regular  — 360–409dp     (baseline: Pixel 7, S24, mid-range Android)
 *   Large    — 410–599dp     (S24 Ultra, Pixel 9 Pro XL, large flagships)
 *   XLarge   — 600–839dp     (sw600dp+ tablets, unfolded foldables)
 *   XXLarge  — 840dp+        (large tablets, desks rigs)
 *
 * Note: 360dp is Regular, not Compact. The XLarge and XXLarge value tables are
 * IDENTITY copies of Large until individual tokens are stepped up on visual
 * evidence (first flagged: FilterChip height). Compact/Regular/Large bucket
 * boundaries and values are fixed (a HARD invariant).
 */
enum class VoxScreenClass { Compact, Regular, Large, XLarge, XXLarge }

/**
 * Device/pane orientation axis, independent of [VoxScreenClass].
 *
 * Landscape only reaches [VoxDimensions.from]
 * on sw600dp+ devices under the tablet orientation gate — phones stay
 * portrait-locked and never construct a `Landscape` value.
 */
enum class VoxOrientation { Portrait, Landscape }

/**
 * Derived layout dimensions for the current device.
 *
 * Computed once at the composition root via [VoxDimensions.from] and injected
 * through [LocalVoxDimensions]. All bucket-invariant structural sizing reads
 * from here rather than hardcoded constants.
 *
 * `artworkFraction` is computed per-composition by `resolveNowPlayingBudget(...)`
 * (`ui/util/NowPlayingBudget.kt`) — the bucket table cannot satisfy the no-clipping
 * invariant under variable system insets; see the Geometric Canon. NowPlayingScreen consumes the resolved value via
 * [LocalNowPlayingBudget]; play-button-cluster sizes (`playButtonSize`,
 * `innerRingSize`, `cogOrnamentSize`, `progressRingSize`, `playIconSize`) and
 * `scrubberHeight` may be Tier-2-scaled by the budget on tight buckets.
 *
 * Touch-target floor: discrete point targets (buttons, chips) must present a
 * minimum 48×48dp touch area regardless of [skipButtonSize] or [playButtonSize].
 * Use Modifier.minimumInteractiveComponentSize() at call sites where the visual
 * size is below 48dp. Full-width continuous controls (scrubbers, sliders) are
 * exempt — their container height governs vertical travel, not a 48dp square.
 */
data class VoxDimensions(
    val screenClass: VoxScreenClass,

    // Play button cluster
    val playButtonSize: Dp,
    val innerRingSize: Dp,
    val cogOrnamentSize: Dp,
    val progressRingSize: Dp,
    val playIconSize: Dp,

    // Skip / transport buttons (visual size; touch target padded to ≥48dp at call sites)
    val skipButtonSize: Dp,
    val skipIconSize: Dp,

    // Layout
    val horizontalPadding: Dp,

    // Spacers — may be overridden by short-screen rule (screenHeightDp < 700)
    // spacerXxs serves tight-bind
    // conferral-suffix coupling beneath rank-path / DAC-title rows. Bucket
    // step matches the canonical xs→sm→md→lg progression: 2/3/4dp.
    val spacerXxs: Dp,
    val spacerXs: Dp,
    val spacerSm: Dp,
    val spacerMd: Dp,
    val spacerLg: Dp,

    // Scrubber / queue
    val scrubberHeight: Dp,
    val queueThumbnailWidth: Dp,

    // DSP / EQ visualization heights. Both scale across buckets.
    //   dspChartHeight — content-minimum legibility for the DSP sub-section charts
    //     (Resampler/Convolver frequency + impulse); legibility is the governing constraint.
    //   eqCurveHeight — orientation strip for the EQ FrequencyResponseCurve, NOT a fidelity
    //     instrument (fidelity is judged by ear, off the bit-perfect path). Compressed to
    //     reclaim band-list vertical on short phones.
    val dspChartHeight: Dp,
    val eqCurveHeight: Dp,

    // Album detail hero art fraction — fillMaxWidth fraction for the hero art container.
    // Scales downward as canvas grows: art breathes relatively less of the canvas on large
    // devices (registry.S1).
    val albumDetailHeroFraction: Float,

    // Numpad dimensions (VoxNumpad)
    // All five sites: Gain / Frequency / Q / Headroom dialogs + inline-freq popover.
    // Touch-target floor: numpadKeySize ≥ 48dp at all buckets (Compact already meets floor).
    /** Square size of each numpad key cell. ≥ 48dp at all buckets per Geometric Canon. */
    val numpadKeySize: androidx.compose.ui.unit.Dp,
    /** Gutter between key cells in the 4×4 grid. */
    val numpadKeyGap: androidx.compose.ui.unit.Dp,
    /** Height of the readout strip above the key grid. */
    val numpadReadoutHeight: androidx.compose.ui.unit.Dp,
    /** Vertical spacing between readout strip and key grid. */
    val numpadReadoutGap: androidx.compose.ui.unit.Dp,
    /** Padding inside the dialog/popover container around the numpad component. */
    val numpadOuterPadding: androidx.compose.ui.unit.Dp,
    /**
     * Horizontal padding inside the readout strip (between border and text).
     *
     * Bucket values: Compact 8.dp, Regular 12.dp, Large 16.dp.
     * Structural padding that varies with available canvas width.
     */
    val numpadReadoutInnerHPad: androidx.compose.ui.unit.Dp,
    /**
     * Side margin between the numpad dialog's outer edge and the screen's
     * vertical edges. Used as the screen-width clamp floor in
     * `NumpadDialogShell` (`screenWidthDp - numpadDialogSideMargin * 2`).
     */
    val numpadDialogSideMargin: androidx.compose.ui.unit.Dp,
    /**
     * Top offset between the screen top and the numpad dialog's top edge,
     * expressed as a fraction of `screenHeightDp`. Drives the upper-region
     * anchor that keeps the band row visible beneath the dialog.
     */
    val numpadDialogTopFraction: Float,

    // Checkbox — registry.K1
    // Glyph size per screen class. 20dp Compact preserves the Material3 Checkbox baseline
    // (hardware-validated data point);
    // +4dp/bucket produces a proportional progression. Touch target remains 48dp at all buckets
    // via `Modifier.minimumInteractiveComponentSize()` independent of glyph size.
    val checkboxGlyphSize: Dp,

    // Generic decorative-glyph size family (registry.S1): a decorative icon size is
    // structural sizing, not a sub-bucket sentinel. Regular values anchor
    // to the literals that shipped (14/16/20/40); Compact/Large step ±2dp (±4dp for
    // glyphLg) following the checkboxGlyphSize progression convention. These glyphs
    // are non-interactive (decorative row/indicator/empty-state icons) — the 48dp
    // touch floor is owned by their host rows, not by the glyph.
    /** Inline indicator glyph (e.g. NET network-source pill icon). C 12 / R 14 / L 16. */
    val glyphXs: Dp,
    /** Trailing / secondary glyph (e.g. row chevron). C 14 / R 16 / L 18. */
    val glyphSm: Dp,
    /** Row leading glyph (e.g. server / container / track icons). C 18 / R 20 / L 22. */
    val glyphMd: Dp,
    /** Empty-state hero glyph. C 36 / R 40 / L 44. */
    val glyphLg: Dp,
    /** Hero-state icon (error / auth / server-unavailable full-screen states). C 44 / R 48 / L 52. */
    val glyphXl: Dp,

    // Typography deltas (sp additive offsets applied to nominal Type.kt values)
    val trackTitleDeltaSp: Int,   // applied in NowPlayingScreen TrackTitleArtistPanel
    val artistNameDeltaSp: Int,   // applied in NowPlayingScreen TrackTitleArtistPanel
    /** Bottom-bar label size in sp. C 8 / R 8 / L+ 8.9. */
    val barLabelSizeSp: Float,
    /** Bottom-bar label letter-spacing in em. C 0.09 / R 0.18 / L+ 0.20. */
    val barLabelTrackingEm: Float,
    /**
     * List-screen `labelLarge` upper-size delta. Bucketed 0/0/+1 for C/R/L.
     *
     * **Does NOT apply inside [com.voxmachinaaudio.player.ui.components.VoxScreenHeader]
     * / `resolveHeaderTypography`.**
     * Header typography uses [headerFontSizeCeilingSp] greedy-upward search;
     * this delta is for in-list `labelLarge` text only (track titles in songs
     * lists, etc.).
     */
    val labelLargeDeltaSp: Int,

    // Header typography range (greedy-upward search — registry.H4)
    val headerFontSizeCeilingSp: Int,    // Compact 16, Regular 20, Large 22
    val headerFontSizeFloorSp: Int = 14, // constant all buckets

    /**
     * Bucketed size for the Vox logo on the Settings screen.
     *
     * Compact 96dp / Regular 112dp / Large 128dp.
     */
    val settingsLogoSize: Dp,

    /**
     * Fixed width for the HVC (and DVC) volume label text box in Settings.
     *
     * Wide enough for labels like "-127.0 dB"
     * that arise on DACs with deep negative usable-min bounds, without wrapping at
     * system font scales up to at least 1.3 (verified with maxLines=1+Ellipsis guard).
     * DVC label box adopts the same token for sibling symmetry.
     *
     * All buckets: 64dp (label width is content-driven, not canvas-driven).
     */
    val volumeLabelWidth: Dp,

    /**
     * Sigil and touch-zone geometry for the Reaching Hand Threshold Page (Sanctum page VII).
     *
     * Bucketed by [VoxScreenClass]: Compact 280dp / 56dp; Regular 360dp / 64dp;
     * Large 440dp / 72dp; Large landscape (posture-capped) 480dp / 72dp.
     * The Large bucket maps to [ReachingHandDimensions.Large] for portrait-primary
     * layout; landscape posture at the Large class uses [ReachingHandDimensions.LargeLandscape].
     */
    val reachingHandDimensions: ReachingHandDimensions,

    /**
     * Halo bounding-box dimensions for the Memoriae Sacrae cornerstone relic art frame.
     *
     * Bucketed by [VoxScreenClass]: Compact 200dp; Regular 240dp; Large 280dp — the
     * size of the framed art itself. The cornerstone Box is sized to `haloSize × 1.6f`
     * (clamped to the available column width) and the art is centred inside it, so the
     * `AuramiteHalo` radial gradient — which fills and fades to transparent at that
     * Box's edge — forms a soft glow margin around the framed relic.
     */
    val auramiteHaloDimensions: AuramiteHaloDimensions,

    /**
     * Maximum width for a centered "reading column" — document-like surfaces
     * (Legal, Licenses, Privacy Policy, Permissions, ForgeConnect) whose end
     * state is a centered column, not a two-pane split.
     *
     * All five buckets: 640.dp, read by `ReadingColumnHost`. 640.dp is a
     * placeholder pending visual evidence; it is not a settled value.
     */
    val readingColumnMaxWidth: Dp,

    /**
     * Left palette column width for the Tuning Studio ([com.voxmachinaaudio.player.ui.screens.studio.TuningStudioShell]) —
     * **tablet** consumer only.
     *
     * Bucketed: Compact 128.dp, Regular 144.dp, Large/XLarge/XXLarge 168.dp (Large/XLarge/
     * XXLarge share one value per the "IDENTITY copy of Large until evidence" convention —
     * see the class KDoc). Every consumer reads this one token, matching how every other
     * structural bucket value in this class is owned.
     *
     * [screenClass] is derived from this instance's `widthDp`, which for the Studio's
     * `PhoneStudioShell` is the POST-ROTATION landscape width — every phone force-rotates
     * to landscape before the Studio composes, so `screenClass` there is always
     * Large/XLarge/XXLarge and this field always resolves to the shared 168.dp tablet value.
     * The Compact/128.dp and Regular/144.dp entries below are therefore unreachable through
     * this field for the Studio; `TuningStudioShell` selects the phone palette width on the
     * orientation-invariant `isPhoneFormFactor` predicate instead (a flat 144.dp,
     * `STUDIO_PHONE_PALETTE_WIDTH`) and reads THIS field only for the tablet branch, where
     * `screenClass` genuinely reflects device size.
     */
    val studioPaletteWidth: Dp,

    /**
     * **Edition/candidate art-grid tile size.**
     *
     * The square size of each candidate cover tile in
     * [com.voxmachinaaudio.player.ui.components.EnrichmentEditionPicker]'s
     * bounded (≤6) edition grid — the SAME tile a listener taps to
     * pick a release. Comfortably clears the 48dp touch floor at every
     * bucket by construction; the picker also wraps each tile in an explicit
     * `Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)` defensively.
     * XLarge/XXLarge are IDENTITY copies of Large per this class's own
     * "steps only on visual evidence" convention (KDoc above).
     *
     * **Fit-check — MUST hold at every bucket's width
     * floor, checked here so a future per-bucket tuning pass cannot silently
     * regress it.** [EnrichmentEditionPicker][com.voxmachinaaudio.player.ui.components.EnrichmentEditionPicker]
     * lays out [editionPickerColumns] tiles per row with
     * `Arrangement.spacedBy(spacerSm)` between them:
     *
     *   `columns x editionArtTileSize + (columns - 1) x spacerSm  <=  widthFloor - 2 x horizontalPadding`
     *
     * checked at each bucket's LOWEST admitted width (`spacerSm` at its
     * WORST — i.e. largest, non-short-screen — value, since a bigger gap
     * only tightens the budget):
     *   - Compact (floor ~320dp): 3x72 + 2x8 = 232 <= 320 - 2x20 = 280 -- OK
     *   - Regular (floor 360dp): 3x80 + 2x12 = 264 <= 360 - 2x24 = 312 -- OK
     *   - Large (floor 410dp): 3x100 + 2x16 = 332 <= 410 - 2x28 = 354 -- OK
     *   - XLarge/XXLarge — IDENTITY copies of Large (>=600dp floor budget is
     *     strictly looser), already clear by construction.
     */
    val editionArtTileSize: Dp,

    /**
     * **Edition/candidate art-grid column count** — sibling token to
     * [editionArtTileSize] (same gate/KDoc citation, same fit-check formula —
     * see [editionArtTileSize]'s own KDoc). A fixed grid
     * (chunked rows, not a scrolling `LazyRow`/`LazyVerticalGrid`) — the
     * candidate set is bounded to ≤6 (Ruling B eager-seal cap), so the
     * chip-row `registry.L2` horizontal-scroll zone does not apply; this is
     * its own declared zone (`registry.L2` amendment) precisely
     * because the content is bounded and a 2-D grid reads more naturally
     * for at-a-glance edition COMPARISON than a scrolling strip.
     */
    val editionPickerColumns: Int,

    /**
     * **Before/after cover-art tile size.** The SAME token
     * sizes both the "before" (existing embedded art,
     * [com.voxmachinaaudio.player.data.db.SongEntity.albumArtUri],
     * `SongItem.kt`'s own loading pattern) and "after" (fetched candidate
     * art, [com.voxmachinaaudio.player.ui.components.EnrichmentCoverArt])
     * tiles in [com.voxmachinaaudio.player.ui.screens.enrichment.EnrichmentVerdictDetailScreen] —
     * reading a single token for both is what makes them harmonize by
     * construction rather than by two independently-tuned constants that
     * could silently drift apart on a future edit.
     */
    val beforeAfterArtSize: Dp,

    /**
     * The [VoxOrientation] this instance was derived under — stored so every
     * [LocalVoxDimensions] consumer can reach it without a second
     * CompositionLocal or signature-threading. [VoxDimensions] is the single
     * truth object for both bucket AND orientation.
     *
     * HARD invariant: phone byte-identity — every phone call site passes (or
     * defaults to) [VoxOrientation.Portrait].
     */
    val orientation: VoxOrientation = VoxOrientation.Portrait,
) {
    init {
        require(headerFontSizeCeilingSp >= headerFontSizeFloorSp) {
            "headerFontSizeCeilingSp ($headerFontSizeCeilingSp) must be >= " +
                "headerFontSizeFloorSp ($headerFontSizeFloorSp) — bucket misconfiguration"
        }
    }
    companion object {
        /**
         * Derive [VoxDimensions] from the current screen's (or pane's) metrics.
         *
         * Pure function — no Compose dependency, fully unit-testable.
         *
         * @param widthDp     Screen width in dp (from LocalConfiguration.current.screenWidthDp)
         * @param heightDp    Screen height in dp (from LocalConfiguration.current.screenHeightDp)
         * @param orientation Defaults to [VoxOrientation.Portrait] — NOT derived from
         *   `widthDp > heightDp`. Every legacy caller semantically meant portrait
         *   (phones are portrait-locked and never had an orientation concept), so this
         *   default preserves their BEHAVIOR, not merely their compilability — a
         *   width-derived default would silently reclassify any wide/short call
         *   (including landscape-oriented previews and legacy width×height pairs where
         *   width happens to exceed height) as Landscape and skip the short-screen
         *   spacer collapse. Landscape is reached ONLY when a caller with an
         *   authoritative orientation source (e.g. the OS `Configuration.orientation`
         *   field, gated by the sw600dp+ check) passes it explicitly. Governs the
         *   short-screen spacer collapse gate — see [VoxScreenClass] KDoc.
         */
        fun from(
            widthDp: Int,
            heightDp: Int,
            orientation: VoxOrientation = VoxOrientation.Portrait,
        ): VoxDimensions {
            val screenClass = when {
                widthDp < 360 -> VoxScreenClass.Compact
                widthDp < 410 -> VoxScreenClass.Regular
                widthDp < 600 -> VoxScreenClass.Large
                widthDp < 840 -> VoxScreenClass.XLarge
                else          -> VoxScreenClass.XXLarge
            }
            // The short-screen spacer collapse fires only in
            // portrait. Phones are portrait-locked, so this predicate is
            // byte-identical to the `heightDp < 700` rule for every
            // phone geometry; it is landscape tablet panes (e.g. the
            // flagship 1280×800 canvas) that it excludes.
            val shortScreen = heightDp < 700 && orientation == VoxOrientation.Portrait

            return when (screenClass) {
                VoxScreenClass.Compact -> VoxDimensions(
                    // Compact baseline values coincide with the short-screen collapse
                    // target values, so the shortScreen predicate is intentionally not
                    // applied here — the result is identical either way.
                    // (artworkFraction is not in this table; it is resolved at
                    // runtime by NowPlayingBudget.kt against post-inset canvas height.)
                    screenClass         = VoxScreenClass.Compact,
                    playButtonSize      = 96.dp,
                    innerRingSize       = 70.dp,
                    cogOrnamentSize     = 86.dp,
                    progressRingSize    = 70.dp,
                    playIconSize        = 32.dp,
                    skipButtonSize      = 40.dp,
                    skipIconSize        = 32.dp,
                    horizontalPadding   = 20.dp,
                    spacerXxs           = 2.dp,
                    spacerXs            = 6.dp,
                    spacerSm            = 8.dp,
                    spacerMd            = 16.dp,
                    spacerLg            = 20.dp,
                    scrubberHeight      = 36.dp,
                    queueThumbnailWidth = 64.dp,
                    dspChartHeight      = 150.dp,
                    // The EQ curve is an orientation strip, not a fidelity instrument — fidelity is
                    // judged by ear, not by reading the plot. Compressed to 115dp to reclaim ~65dp for
                    // the band list, worst on Compact-short phones. Universal (not height-gated).
                    // 115dp holds the legibility floor above the Apply-EQ overlay stack.
                    eqCurveHeight       = 115.dp,
                    // Numpad geometry:
                    // keys at Geometric Canon 48dp touch-target floor across ALL buckets,
                    // gap=0 (keys stick together), to keep dialog compact and unobscuring.
                    numpadKeySize       = 48.dp,
                    numpadKeyGap        = 0.dp,
                    numpadReadoutHeight = 44.dp,
                    numpadReadoutGap    = 8.dp,
                    numpadOuterPadding  = 12.dp,
                    numpadReadoutInnerHPad = 8.dp,
                    numpadDialogSideMargin = 16.dp,
                    numpadDialogTopFraction = 0.04f,
                    checkboxGlyphSize      = 20.dp,
                    glyphXs                = 12.dp,
                    glyphSm                = 14.dp,
                    glyphMd                = 18.dp,
                    glyphLg                = 36.dp,
                    glyphXl                = 44.dp,
                    trackTitleDeltaSp      = 0,
                    artistNameDeltaSp      = 0,
                    barLabelSizeSp         = 8f,
                    barLabelTrackingEm     = 0.09f,
                    labelLargeDeltaSp      = 0,
                    headerFontSizeCeilingSp = 16,
                    albumDetailHeroFraction = 0.62f,
                    settingsLogoSize        = 96.dp,
                    volumeLabelWidth        = 64.dp,
                    reachingHandDimensions  = ReachingHandDimensions.Compact,
                    auramiteHaloDimensions  = AuramiteHaloDimensions.Compact,
                    // Reading-column cap: 640.dp across every bucket; per-bucket tuning is evidence-gated.
                    readingColumnMaxWidth   = 640.dp,
                    studioPaletteWidth      = 128.dp,
                    editionArtTileSize      = 72.dp,
                    editionPickerColumns    = 3,
                    beforeAfterArtSize      = 88.dp,
                    orientation             = orientation,
                )
                VoxScreenClass.Regular -> VoxDimensions(
                    screenClass         = VoxScreenClass.Regular,
                    playButtonSize      = 110.dp,
                    innerRingSize       = 78.dp,
                    cogOrnamentSize     = 96.dp,
                    progressRingSize    = 78.dp,
                    playIconSize        = 36.dp,
                    skipButtonSize      = 40.dp,
                    skipIconSize        = 32.dp,
                    horizontalPadding   = 24.dp,
                    spacerXxs           = 3.dp,
                    spacerXs            = if (shortScreen) 6.dp else 8.dp,
                    spacerSm            = if (shortScreen) 8.dp else 12.dp,
                    spacerMd            = if (shortScreen) 16.dp else 24.dp,
                    spacerLg            = if (shortScreen) 20.dp else 28.dp,
                    scrubberHeight      = 40.dp,
                    queueThumbnailWidth = 72.dp,
                    dspChartHeight      = 180.dp,
                    // Compressed 200→125 — see Compact note.
                    eqCurveHeight       = 125.dp,
                    numpadKeySize       = 56.dp,
                    numpadKeyGap        = 6.dp,
                    numpadReadoutHeight = 52.dp,
                    numpadReadoutGap    = 12.dp,
                    numpadOuterPadding  = 16.dp,
                    numpadReadoutInnerHPad = 12.dp,
                    numpadDialogSideMargin = 24.dp,
                    numpadDialogTopFraction = 0.04f,
                    checkboxGlyphSize      = 24.dp,
                    glyphXs                = 14.dp,
                    glyphSm                = 16.dp,
                    glyphMd                = 20.dp,
                    glyphLg                = 40.dp,
                    glyphXl                = 48.dp,
                    trackTitleDeltaSp      = 0,
                    artistNameDeltaSp      = 0,
                    barLabelSizeSp         = 8f,
                    barLabelTrackingEm     = 0.18f,
                    labelLargeDeltaSp      = 0,
                    headerFontSizeCeilingSp = 20,
                    albumDetailHeroFraction = 0.58f,
                    settingsLogoSize        = 112.dp,
                    volumeLabelWidth        = 64.dp,
                    reachingHandDimensions  = ReachingHandDimensions.Regular,
                    auramiteHaloDimensions  = AuramiteHaloDimensions.Regular,
                    readingColumnMaxWidth   = 640.dp,
                    studioPaletteWidth      = 144.dp,
                    editionArtTileSize      = 80.dp,
                    editionPickerColumns    = 3,
                    beforeAfterArtSize      = 96.dp,
                    orientation             = orientation,
                )
                VoxScreenClass.Large -> VoxDimensions(
                    screenClass         = VoxScreenClass.Large,
                    // Controls are scaled up from Regular, but modestly — aggressive scaling
                    // (126/90/110/44dp) caused the transport row + scrubber to consume ~14dp
                    // more of fixed height than Regular, overflowing the pager weight(1f) box
                    // and pushing the fidelity badge behind the seekbar (seekbar renders later
                    // in the Column and paints on top). Values below give a visible Large
                    // upgrade while keeping the badge in the pager's allocated space.
                    playButtonSize      = 120.dp,
                    innerRingSize       = 86.dp,
                    cogOrnamentSize     = 104.dp,
                    progressRingSize    = 86.dp,
                    playIconSize        = 40.dp,
                    skipButtonSize      = 48.dp,
                    skipIconSize        = 38.dp,
                    horizontalPadding   = 28.dp,
                    spacerXxs           = 4.dp,
                    spacerXs            = if (shortScreen) 6.dp else 10.dp,
                    spacerSm            = if (shortScreen) 8.dp else 16.dp,
                    spacerMd            = if (shortScreen) 16.dp else 24.dp,
                    spacerLg            = if (shortScreen) 20.dp else 36.dp,
                    scrubberHeight      = 40.dp,
                    queueThumbnailWidth = 80.dp,
                    dspChartHeight      = 200.dp,
                    // Compressed 220→135 — see Compact note.
                    eqCurveHeight       = 135.dp,
                    numpadKeySize       = 64.dp,
                    numpadKeyGap        = 8.dp,
                    numpadReadoutHeight = 60.dp,
                    numpadReadoutGap    = 16.dp,
                    numpadOuterPadding  = 20.dp,
                    numpadReadoutInnerHPad = 16.dp,
                    numpadDialogSideMargin = 28.dp,
                    numpadDialogTopFraction = 0.04f,
                    checkboxGlyphSize      = 28.dp,
                    glyphXs                = 16.dp,
                    glyphSm                = 18.dp,
                    glyphMd                = 22.dp,
                    glyphLg                = 44.dp,
                    glyphXl                = 52.dp,
                    trackTitleDeltaSp      = 2,
                    artistNameDeltaSp      = 1,
                    barLabelSizeSp         = 8.9f,
                    barLabelTrackingEm     = 0.20f,
                    labelLargeDeltaSp      = 1,
                    headerFontSizeCeilingSp = 22,
                    albumDetailHeroFraction = 0.54f,
                    settingsLogoSize        = 128.dp,
                    volumeLabelWidth        = 64.dp,
                    // Large bucket maps to portrait-primary Large; landscape/posture-capped
                    // variant available as ReachingHandDimensions.LargeLandscape for consumers
                    // that detect orientation separately.
                    reachingHandDimensions  = ReachingHandDimensions.Large,
                    auramiteHaloDimensions  = AuramiteHaloDimensions.Large,
                    readingColumnMaxWidth   = 640.dp,
                    studioPaletteWidth      = 168.dp,
                    // 100.dp/3 columns: 88.dp/4 columns (400dp row budget) overflowed the 374dp
                    // available at the 410dp width floor and clipped the 4th tile. See
                    // editionArtTileSize's own KDoc for the fit-check arithmetic.
                    editionArtTileSize      = 100.dp,
                    editionPickerColumns    = 3,
                    beforeAfterArtSize      = 104.dp,
                    orientation             = orientation,
                )
                // XLarge is an IDENTITY copy of Large — no token has visual evidence yet to step
                // up. Tokens step only on visual evidence (first flagged: FilterChip height). Do
                // not diverge this table from Large above without such a finding on record.
                VoxScreenClass.XLarge -> VoxDimensions(
                    screenClass         = VoxScreenClass.XLarge,
                    playButtonSize      = 120.dp,
                    innerRingSize       = 86.dp,
                    cogOrnamentSize     = 104.dp,
                    progressRingSize    = 86.dp,
                    playIconSize        = 40.dp,
                    skipButtonSize      = 48.dp,
                    skipIconSize        = 38.dp,
                    horizontalPadding   = 28.dp,
                    spacerXxs           = 4.dp,
                    spacerXs            = if (shortScreen) 6.dp else 10.dp,
                    spacerSm            = if (shortScreen) 8.dp else 16.dp,
                    spacerMd            = if (shortScreen) 16.dp else 24.dp,
                    spacerLg            = if (shortScreen) 20.dp else 36.dp,
                    scrubberHeight      = 40.dp,
                    queueThumbnailWidth = 80.dp,
                    dspChartHeight      = 200.dp,
                    eqCurveHeight       = 135.dp,
                    numpadKeySize       = 64.dp,
                    numpadKeyGap        = 8.dp,
                    numpadReadoutHeight = 60.dp,
                    numpadReadoutGap    = 16.dp,
                    numpadOuterPadding  = 20.dp,
                    numpadReadoutInnerHPad = 16.dp,
                    numpadDialogSideMargin = 28.dp,
                    numpadDialogTopFraction = 0.04f,
                    checkboxGlyphSize      = 28.dp,
                    // glyph family: XLarge/XXLarge are IDENTITY copies of Large per
                    // this class's "steps only on visual evidence" convention.
                    glyphXs                = 16.dp,
                    glyphSm                = 18.dp,
                    glyphMd                = 22.dp,
                    glyphLg                = 44.dp,
                    glyphXl                = 52.dp,
                    trackTitleDeltaSp      = 2,
                    artistNameDeltaSp      = 1,
                    barLabelSizeSp         = 8.9f,
                    barLabelTrackingEm     = 0.20f,
                    labelLargeDeltaSp      = 1,
                    headerFontSizeCeilingSp = 22,
                    albumDetailHeroFraction = 0.54f,
                    settingsLogoSize        = 128.dp,
                    volumeLabelWidth        = 64.dp,
                    reachingHandDimensions  = ReachingHandDimensions.Large,
                    auramiteHaloDimensions  = AuramiteHaloDimensions.Large,
                    readingColumnMaxWidth   = 640.dp,
                    studioPaletteWidth      = 168.dp,
                    // IDENTITY copy of the retuned Large value (editionArtTileSize's own KDoc
                    // "steps only on visual evidence" convention).
                    editionArtTileSize      = 100.dp,
                    editionPickerColumns    = 3,
                    beforeAfterArtSize      = 104.dp,
                    orientation             = orientation,
                )
                // XXLarge is an IDENTITY copy of Large —
                // same rationale as XLarge above.
                VoxScreenClass.XXLarge -> VoxDimensions(
                    screenClass         = VoxScreenClass.XXLarge,
                    playButtonSize      = 120.dp,
                    innerRingSize       = 86.dp,
                    cogOrnamentSize     = 104.dp,
                    progressRingSize    = 86.dp,
                    playIconSize        = 40.dp,
                    skipButtonSize      = 48.dp,
                    skipIconSize        = 38.dp,
                    horizontalPadding   = 28.dp,
                    spacerXxs           = 4.dp,
                    spacerXs            = if (shortScreen) 6.dp else 10.dp,
                    spacerSm            = if (shortScreen) 8.dp else 16.dp,
                    spacerMd            = if (shortScreen) 16.dp else 24.dp,
                    spacerLg            = if (shortScreen) 20.dp else 36.dp,
                    scrubberHeight      = 40.dp,
                    queueThumbnailWidth = 80.dp,
                    dspChartHeight      = 200.dp,
                    eqCurveHeight       = 135.dp,
                    numpadKeySize       = 64.dp,
                    numpadKeyGap        = 8.dp,
                    numpadReadoutHeight = 60.dp,
                    numpadReadoutGap    = 16.dp,
                    numpadOuterPadding  = 20.dp,
                    numpadReadoutInnerHPad = 16.dp,
                    numpadDialogSideMargin = 28.dp,
                    numpadDialogTopFraction = 0.04f,
                    checkboxGlyphSize      = 28.dp,
                    // glyph family: XLarge/XXLarge are IDENTITY copies of Large per
                    // this class's "steps only on visual evidence" convention.
                    glyphXs                = 16.dp,
                    glyphSm                = 18.dp,
                    glyphMd                = 22.dp,
                    glyphLg                = 44.dp,
                    glyphXl                = 52.dp,
                    trackTitleDeltaSp      = 2,
                    artistNameDeltaSp      = 1,
                    barLabelSizeSp         = 8.9f,
                    barLabelTrackingEm     = 0.20f,
                    labelLargeDeltaSp      = 1,
                    headerFontSizeCeilingSp = 22,
                    albumDetailHeroFraction = 0.54f,
                    settingsLogoSize        = 128.dp,
                    volumeLabelWidth        = 64.dp,
                    reachingHandDimensions  = ReachingHandDimensions.Large,
                    auramiteHaloDimensions  = AuramiteHaloDimensions.Large,
                    readingColumnMaxWidth   = 640.dp,
                    studioPaletteWidth      = 168.dp,
                    // IDENTITY copy of the retuned Large value (editionArtTileSize's own KDoc
                    // "steps only on visual evidence" convention).
                    editionArtTileSize      = 100.dp,
                    editionPickerColumns    = 3,
                    beforeAfterArtSize      = 104.dp,
                    orientation             = orientation,
                )
            }
        }

        /** Regular-class defaults — used as the CompositionLocal static default so
         *  Compose Previews and unit tests that don't provide dimensions explicitly
         *  render with the baseline values. */
        val Default: VoxDimensions = from(widthDp = 390, heightDp = 844)
    }
}

/**
 * Composition local carrying [VoxDimensions] for the current screen.
 *
 * Provided once at the app root:
 *
 *   val config = LocalConfiguration.current
 *   // The orientation derivation is the pure, Activity-free predicate at
 *   // MainActivity.voxOrientationFor(smallestScreenWidthDp, orientation) —
 *   // see its KDoc for the sw600dp tablet gate + OS-authoritative
 *   // Configuration.orientation agreement (phones never construct Landscape).
 *   val voxOrientation = MainActivity.voxOrientationFor(
 *       smallestScreenWidthDp = config.smallestScreenWidthDp,
 *       orientation = config.orientation,
 *   )
 *   val voxDims = VoxDimensions.from(config.screenWidthDp, config.screenHeightDp, voxOrientation)
 *   CompositionLocalProvider(LocalVoxDimensions provides voxDims) { ... }
 *
 * [com.voxmachinaaudio.player.ui.layout.TwoPaneHost] re-provides this CompositionLocal per
 * pane — see that file for the pane-scoped derivation. The root provision above is
 * the app-wide default.
 *
 * The static default is [VoxDimensions.Default] (Regular class, 390×844dp),
 * so Previews and tests that don't explicitly provide dimensions still get
 * sensible values.
 */
val LocalVoxDimensions = compositionLocalOf { VoxDimensions.Default }
