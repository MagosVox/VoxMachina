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

package com.voxmachinaaudio.player.ui.screens.studio

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Redo
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Remove
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.voxmachinaaudio.player.engine.dsp.BiquadBand
import com.voxmachinaaudio.player.engine.dsp.EqConfiguration
import com.voxmachinaaudio.player.engine.dsp.EqMode
import com.voxmachinaaudio.player.persistence.EqPresetStore
import com.voxmachinaaudio.player.ui.components.VoxDialogTitle
import com.voxmachinaaudio.player.ui.components.auramiteBorder
import com.voxmachinaaudio.player.ui.components.auramiteBorderCard
import com.voxmachinaaudio.player.ui.components.rememberAlterationForbiddenText
import com.voxmachinaaudio.player.ui.screens.eq.FrequencyLabelsOverlay
import com.voxmachinaaudio.player.ui.screens.eq.FrequencyResponseCurve
import com.voxmachinaaudio.player.ui.screens.eq.appendNeutralParametricBand
import com.voxmachinaaudio.player.ui.screens.eq.formatBandFrequencyLabel
import com.voxmachinaaudio.player.ui.screens.eq.generateBands
import com.voxmachinaaudio.player.ui.screens.eq.isDirty
import com.voxmachinaaudio.player.ui.screens.eq.removeParametricBandAt
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxOrientation
import com.voxmachinaaudio.player.ui.util.rememberReduceMotion

// Structural constants: placeholder values with no on-device visual evidence yet;
// bucketed by VoxScreenClass where the surface differs across buckets, single named
// constant where it does not. Same footing as TwoPaneSpecs' pane-minimum floors:
// tunable, not a settled aesthetic decision.
//
// The fullscreen-phone-shell decision does not bucket on VoxScreenClass: screenClass
// is derived from the POST-ROTATION landscape width, so every force-rotated phone
// would compute as XLarge/XXLarge and misroute to the tablet-portrait modal (see
// [TuningStudioShell]'s `isPhoneFormFactor` param KDoc). Palette width is
// `voxDims.studioPaletteWidth`, a VoxDimensions field (every other structural bucket
// value in this file reads from VoxDimensions, not a local per-file table).
//
// `voxDims.studioPaletteWidth` is itself selected via `voxDims.screenClass`, which —
// same as the shell routing above — is derived from the POST-ROTATION width. Every
// phone in [PhoneStudioShell] is force-rotated to landscape, so its screenClass is
// always Large/XLarge/XXLarge and the field would always resolve to its shared
// 168.dp tablet-tier value; the Compact/Regular (128/144.dp) entries in that field's
// bucket table are dead branches for this consumer. The palette width is therefore
// selected directly on the SAME orientation-invariant [isPhoneFormFactor] predicate
// the shell routing uses: phones get a single flat [STUDIO_PHONE_PALETTE_WIDTH]
// (144.dp — a sensible default for a landscape phone's ample width), tablets keep
// reading `voxDims.studioPaletteWidth`'s screenClass bucketing unchanged. See
// [VoxDimensions.studioPaletteWidth] KDoc for the field-side half of this.

private const val STUDIO_MODAL_WIDTH_FRACTION = 0.88f
private const val STUDIO_MODAL_HEIGHT_FRACTION = 0.82f
private const val STUDIO_MODAL_MAX_WIDTH_DP = 760f
private const val STUDIO_TAKEOVER_WIDTH_FRACTION = 0.95f
private const val STUDIO_TAKEOVER_HEIGHT_FRACTION = 0.95f
private const val STUDIO_SCRIM_ALPHA = 0.72f

private const val STUDIO_EXPAND_DURATION_MS = 300
private const val STUDIO_EXPAND_SCALE_FLOOR = 0.92f

/**
 * Horizontal clearance the honesty
 * readout Text reserves on its trailing edge so it can never collide with
 * the top-end close [IconButton]'s 48dp Material3 touch-target footprint,
 * even under copy growth at fontScale 1.0. 48dp (the button's own footprint)
 * plus a spacer's worth of breathing room; `maxLines = 1` + `TextOverflow.Ellipsis`
 * on the Text itself is the second line of defense if the reservation alone
 * isn't enough.
 */
private val STUDIO_CLOSE_BUTTON_CLEARANCE_DP = 56.dp

/**
 * The flat palette width for [PhoneStudioShell].
 * Phones are always force-rotated to landscape before the Studio composes,
 * so a landscape phone has ample width for a single fixed value; see the
 * file-header comment above for why this bypasses
 * `voxDims.studioPaletteWidth`'s screenClass bucketing entirely rather than
 * reading a (dead, for phones) per-bucket table. Tunable if the exact width
 * wants tuning.
 */
private val STUDIO_PHONE_PALETTE_WIDTH = 144.dp

private val STUDIO_GRAPHIC_BAND_COUNTS = listOf(5, 7, 10, 15, 31)
private val STUDIO_PARAMETRIC_BAND_COUNTS = (1..31).toList()
private const val STUDIO_GRAPHIC_DEFAULT_COUNT = 10
private const val STUDIO_PARAMETRIC_DEFAULT_COUNT = 5
private const val STUDIO_PARAMETRIC_BAND_CEILING = 31

/**
 * The three adaptive Tuning Studio presentations + the expand
 * transition + the static studio frame (mode selector, band stepper,
 * undo/redo, gilded Apply Now, paintable curve).
 *
 * The container adapts across phone / tablet-portrait / tablet-landscape while the
 * [StudioSurfaceContent] experience stays identical ("container adapts,
 * the experience does not"), and the mode/band-count/Apply controls are wired to
 * real [EqConfiguration] mutation through the SAME [onConfigChanged] /
 * [onApplyEq] paths [com.voxmachinaaudio.player.ui.screens.EqScreen]
 * already uses — no second Apply path, no second `bands` writer. Undo/redo are
 * backed by [StudioEditHistory] (`StudioEditHistory.kt`).
 *
 * ## Design notes
 *
 * 1. **Mode toggle does NOT preserve per-mode bands.** [EqScreen] keeps a
 *    `savedGraphicBands`/`savedParametricBands` pair in its own remembered
 *    state so switching Graphic→Parametric→Graphic restores what you left
 *    behind. That memory is local to EqScreen's composition subtree and is
 *    NOT reachable from this composable (a separate overlay rendered
 *    directly from `MainActivity`, sharing only the ViewModel-level
 *    `EqConfiguration`/`onConfigChanged`). Tapping a mode chip here
 *    regenerates FRESH default bands for the target mode via [generateBands]
 *    on confirm — any customization on the mode being left is discarded,
 *    behind an explicit confirm gate (item 2) but with no A/B preservation.
 *    Full per-mode band memory (thread `savedGraphicBands`/
 *    `savedParametricBands` through the ViewModel) is not implemented — a
 *    confirm dialog is the safe floor, not seamless-preserve parity.
 * 2. **Band stepper / mode-switch data-loss guard.**
 *    EqScreen's `changeBandCount` guards a GRAPHIC regenerate behind
 *    `isDirty(mode, bands, count, presets)`; this composable threads
 *    the SAME [presets] list and reuses the SAME [isDirty] check before any
 *    mode-switch OR GRAPHIC band-count change that would discard a
 *    non-flat/unsaved curve — see [pendingModeSwitch] / [pendingGraphicBandCount]
 *    and the two confirm [AlertDialog]s below, mirroring [EqScreen]'s
 *    "Replace EQ?" dialog idiom byte-for-byte in copy. PARAMETRIC band-count
 *    changes remain unguarded — they reuse the SAME targeted incremental
 *    helpers ([removeParametricBandAt] / [appendNeutralParametricBand]) that
 *    `EqDeskFootBandControls` already ships with in production, so they
 *    never touch bands other than the one being added/removed (the same
 *    asymmetry [EqScreen] itself has — a targeted single-band edit needs no
 *    "replace everything" confirm). The undo stack ([StudioEditHistory]) is
 *    the belt-and-braces on top of this confirm floor.
 * 3. **Apply Now has no dirty/visibility gating.** EqScreen's own Apply
 *    overlay is gated by `eqDirty && !eqVisibilityTimedOut && ...`
 *    (`EqCurveSection.kt`). Apply Now renders unconditionally at the palette
 *    base, gated only on [dspMutationEnabled] (the same I-ADOPTION-GATED
 *    predicate every other DSP mutation control uses) and [isBitPerfect].
 *    Dirty-aware show/hide is not implemented.
 *
 *    Apply Now is gated on [isBitPerfect], via the SAME "Alteration
 *    Forbidden" dialog pattern [EqScreen]'s own master-toggle lockout uses
 *    (`laws_compendium.md`, "Contained heresy", under `charter.B7`). Curve/band EDITING stays free and ungated
 *    under BP by design (painting and the mode/band controls are
 *    session-scoped editing, not a DSP-audible mutation until Apply commits
 *    it) — only the terminal "make it audible" action is BP-gated. Under BP
 *    the button renders locked (dimmed content + dimmed auramite ring) but
 *    stays TAPPABLE — `enabled = false` would swallow the tap, so the
 *    lockout routes through [resolveStudioApplyTapOutcome] instead, exactly
 *    mirroring [ResamplerSubSection]'s `ModeCard` "isLocked shows the popup,
 *    custom-alpha style" split from `dspMutationEnabled` (Material3 disabled
 *    styling).
 * 4. **Auramite-on-Apply is border-only.** The gold ring is
 *    [auramiteBorderCard] (an ornament per `registry.O1`), the fill stays a
 *    plain dark surface, and the label uses [WarmWhiteAccent] (the
 *    primary-affordance text token per `registry.K1`), never Auramite on
 *    text — so no `registry.O2` exception is needed.
 * 5. **Expand transition has no shared-bounds tracking to the inline strip.**
 *    True shared-element geometry (animating from the inline strip into the
 *    surface) would need the strip's screen-space bounds threaded from
 *    `EqCurveSection` through `MainActivity` into this composable (or
 *    `SharedTransitionLayout`). That plumbing is not implemented — a
 *    scale+fade "expand" anchored at top-center ([TransformOrigin]) reads as
 *    "grows from where the strip roughly is" without literal position
 *    matching. Close (exit) is an instant cut, not a mirrored collapse.
 * 6. **`rememberReduceMotion()` called directly, not `LocalReduceMotion.current`.**
 *    [com.voxmachinaaudio.player.ui.util.LocalReduceMotion] is only
 *    provided ABOVE `EqDialogs.kt`'s own subtree (`registry.H4-rm`
 *    precedent) — this composable is a sibling overlay under `MainActivity`,
 *    outside that subtree, so `LocalReduceMotion.current` would silently
 *    read the compile-time default (`false`) and never honor the OS signal.
 *    Reading the OS keys directly here is the same fix `VoxScreenHeader`
 *    and the Pipeline/metadata intra-cell marquee already use for the
 *    identical reachability gap.
 *
 * @param config Current [EqConfiguration] — the single `bands`/`mode` truth,
 *   sourced from `PlaybackViewModel.eqConfiguration` at the call site,
 *   the SAME StateFlow `EqScreen`'s content reads.
 * @param onConfigChanged Push a new [EqConfiguration]. The SAME
 *   `PlaybackViewModel.updateEqConfiguration` callback `EqScreen` uses — no
 *   second writer.
 * @param sampleRateHz Sample rate for [FrequencyResponseCurve]'s biquad math
 *   — the caller mirrors `EqContent`'s own `sessionSampleRate` derivation.
 * @param dspMutationEnabled I-ADOPTION-GATED — false during session adoption,
 *   gates every mutation control here exactly as it gates `EqScreen`'s.
 * @param isAutoEqLocked Mirrors `EqScreen`'s
 *   `isAutoEqLocked` (non-null AutoEQ bundle profile active), sourced from
 *   the `PlaybackViewModel.autoEqProfile` StateFlow at the call site —
 *   `EqScreen`'s own AutoEQ-locked state is composition-local and
 *   unreachable from this sibling overlay. Disables the mode chips, band
 *   stepper, and Apply Now while `true`, mirroring `EqScreen`'s band-control
 *   lockout (`EqBandListContent`).
 * @param presets Threaded through so the mode-switch / GRAPHIC
 *   band-count confirm dialogs can reuse the shipped [isDirty] check
 *   (`EqFormatUtils.kt`), the SAME dirty-detection `EqScreen.changeBandCount`
 *   already uses. Sourced from `PlaybackViewModel.eqPresets`.
 * @param isPhoneFormFactor `smallestScreenWidthDp
 *   < 600`, computed at the `MainActivity` call site with the EXACT SAME
 *   predicate already governing the force-rotate decision at the Studio's
 *   entry trigger (`onOpenTuningStudio`). Orientation-INVARIANT, unlike
 *   `voxDims.screenClass`: once a phone
 *   is force-rotated to landscape for the Studio session, its POST-ROTATION
 *   width classifies as XLarge/XXLarge under [com.voxmachinaaudio.player.ui.util.VoxScreenClass],
 *   so a screenClass-keyed routing check would misroute every phone into
 *   [TabletPortraitStudioShell] (a height-starved modal) instead of
 *   [PhoneStudioShell] (fullscreen). `isPhoneFormFactor` never changes
 *   across that rotation, so it is the correct routing key.
 * @param onApplyEq Sole Apply path — `PlaybackViewModel.applyEqNow()`.
 * @param onPaintConfigChanged The mid-stroke, live paint push. Wired
 *   at the call site to `PlaybackViewModel.previewEqConfiguration(config)` —
 *   an engine-ONLY push (`engine?.updateEqConfiguration(config, immediate =
 *   false)` plus the heretical-session rebuild notify) that keeps the DAC
 *   audible mid-stroke without touching `_eqConfiguration` or DataStore. It
 *   does NOT write the `_eqConfiguration` StateFlow, does NOT persist via
 *   `eqConfigStore.save`, and does NOT call `markDirty(EQ)` — the StateFlow
 *   write and dirty-marking happen exactly once, at stroke COMMIT, via
 *   [onPaintStrokeEnd] below.
 * @param onPaintStrokeEnd The stroke-end/cancel commit. Wired to
 *   `PlaybackViewModel.updateEqConfiguration(config, immediate = true,
 *   deferMarkDirty = false)` — mirrors `EqScreen`'s `emitConfigImmediate()`
 *   (slider-release idiom) and additionally asserts the deferred
 *   `markDirty(EQ)` exactly once per stroke (resets the 30s Apply-visibility
 *   timeout). See
 *   [com.voxmachinaaudio.player.ui.screens.studio.studioPaintGesture]'s
 *   KDoc for why this fires on BOTH deliberate release and cancellation.
 * @param onClose Invoked on back-press or the close glyph.
 * @param sourceTruePeakDbtp The current track's persisted, offline
 *   true-peak measurement, sourced from
 *   `PlaybackViewModel.sourceTruePeakDbtp(id)` at the call site via the SAME
 *   `produceState(key1 = currentSong?.id)` idiom `AdvancedDiagnosticsScreen`'s
 *   `measuredSourceProvenance` read already uses. Null when the track is
 *   unassayed — never fabricated; see [studioHonestyReadoutText].
 * @param eqPeakGainDb The shipped analytic worst-case EQ gain
 *   ([com.voxmachinaaudio.player.engine.dsp.EqProcessor.peakGainDb],
 *   surfaced via `PlaybackViewModel.staticDiagnostics.value.eq?.peakGainDb`
 *   — the SAME field `AdvancedDiagnosticsScreen.kt:683` already reads).
 *   Caller defaults to `0f` when `diag.eq` is null (EQ not instantiated —
 *   no active gain to estimate against).
 * @param isBitPerfect Session-static, derived from `device.regimeSelection.policy`
 *   at session-open time (the SAME "Iron Seal" contract [EqScreen]'s own
 *   `isBitPerfect` param carries, see its KDoc). Gates ONLY Apply Now (via
 *   [resolveStudioApplyTapOutcome] / the "Alteration Forbidden" dialog below)
 *   — curve painting, mode chips, and the band stepper stay ungated under BP
 *   by design; see design note 3.
 */
@Composable
fun TuningStudioShell(
    config: EqConfiguration,
    onConfigChanged: (EqConfiguration, Boolean) -> Unit,
    sampleRateHz: Int,
    dspMutationEnabled: Boolean,
    isAutoEqLocked: Boolean,
    presets: List<EqPresetStore.EqPreset>,
    isPhoneFormFactor: Boolean,
    isBitPerfect: Boolean,
    onApplyEq: () -> Unit,
    onPaintConfigChanged: (EqConfiguration) -> Unit,
    onPaintStrokeEnd: (EqConfiguration) -> Unit,
    onClose: () -> Unit,
    sourceTruePeakDbtp: Double? = null,
    eqPeakGainDb: Float = 0f,
    modifier: Modifier = Modifier,
) {
    BackHandler(onBack = onClose)

    val voxDims = LocalVoxDimensions.current
    val reduceMotion = rememberReduceMotion()
    val expandProgress = rememberStudioExpandProgress(reduceMotion)

    // The textured/detent haptic engine: haptics is always acquired-enabled (there
    // is no per-user consent toggle). `studioHaptics` is the acquired, tiered,
    // fault-caged dispatcher — still gated by the OS
    // `HAPTIC_FEEDBACK_ENABLED` setting inside `StudioHaptics.fire`
    // (`systemTouchFeedbackEnabled`).
    val studioHaptics = rememberStudioHaptics()

    // The golden-glow visual pulse, co-choreographed with the haptic engine off
    // the SAME detent-crossing events (StudioGlow.kt). Session-lifetime
    // controller (mirrors `studioHaptics`' own acquisition shape). Gated on
    // `!reduceMotion` ONLY — deliberately NOT on
    // `hapticsEnabledPref`/`studioHaptics.enabled`: the glow is VISUAL, so the
    // two stay independent.
    val studioGlowController = rememberStudioGlowController()
    val studioGlowEnabled = !reduceMotion

    // The stroke-level undo/redo history (StudioEditHistory.kt).
    // Session-lifetime, same acquisition shape as `studioGlowController`
    // above (a `remember`ed-once instance, not per-recomposition).
    val editHistory = rememberStudioEditHistory()

    // Freezes the PRE-stroke `config` baseline so `onPaintStrokeCommitted` below
    // can record the state as it stood before the stroke began, not the
    // live/drifted `config` (see StudioStrokeSnapshotTracker KDoc). Plain
    // `remember` — arm/take never need to trigger recomposition on their own.
    val strokeTracker = remember { StudioStrokeSnapshotTracker() }

    // Phones select a flat constant on the orientation-invariant
    // [isPhoneFormFactor] predicate; tablets keep the
    // `voxDims.studioPaletteWidth` screenClass bucketing (see the file-header note).
    val studioPaletteWidth = if (isPhoneFormFactor) STUDIO_PHONE_PALETTE_WIDTH else voxDims.studioPaletteWidth

    val activeCounts = if (config.mode == EqMode.GRAPHIC) STUDIO_GRAPHIC_BAND_COUNTS else STUDIO_PARAMETRIC_BAND_COUNTS
    val bandCount = if (config.bands.isEmpty()) activeCounts.first() else config.bands.size
    val currentIndex = activeCounts.indexOf(bandCount)
    val prevCount = if (currentIndex > 0) activeCounts[currentIndex - 1] else null
    val nextCount = if (currentIndex in 0 until activeCounts.lastIndex) activeCounts[currentIndex + 1] else null

    // Hoisted HERE, at the owner scope (`EqScreen.kt:291` `activeDragCount` idiom,
    // BandControls.kt's `onDragActiveChanged` contract), so the paint gesture
    // (StudioSurfaceContent, below) and the band stepper it must disable while a
    // stroke is in flight (functional DISABLE, not a cosmetic dim) share the SAME
    // instance — not a new `remember` at a different scope. A count (not a
    // Boolean) for multi-touch defense-in-depth parity with EqScreen's own
    // rationale, even though this composable's own gesture owner only ever
    // drives one pointer at a time.
    var activeDragCount by remember { mutableIntStateOf(0) }
    val isPainting = activeDragCount > 0

    // ANDed into every mutation-control enablement below alongside the
    // dspMutationEnabled gate (mirrors EqScreen's isAutoEqLocked band-control
    // lockout). Routes through the extracted, unit-testable
    // [studioMutationControlsEnabled] predicate.
    //
    // BINDING split (see `studioMutationControlsEnabled`'s own
    // KDoc for the full rationale): [paintGateEnabled] gates the paint
    // gesture's OWN ability to start/continue a stroke and deliberately
    // omits `isPainting` — feeding a stroke's own `isPainting=true` back into
    // the SAME predicate that gates the paint canvas would flip `canPaint`
    // false the instant a stroke starts (crossing touch-slop → `isPainting`
    // becomes true → `canPaint` becomes false → the canvas's
    // `pointerInput(canPaint)` key changes → the coroutine restarts →
    // the stroke that just started is immediately aborted). [mutationControlsEnabled]
    // (WITH `isPainting`) is reserved for the OTHER controls this palette
    // gates (mode chips, band stepper, Apply Now) — those correctly disable
    // while a stroke is in flight.
    val paintGateEnabled = studioMutationControlsEnabled(dspMutationEnabled, isAutoEqLocked)
    val mutationControlsEnabled = studioMutationControlsEnabled(dspMutationEnabled, isAutoEqLocked, isPainting)
    val canDecrement = mutationControlsEnabled && when (config.mode) {
        EqMode.GRAPHIC -> prevCount != null
        EqMode.PARAMETRIC -> config.bands.size > 1
    }
    val canIncrement = mutationControlsEnabled && when (config.mode) {
        EqMode.GRAPHIC -> nextCount != null
        EqMode.PARAMETRIC -> config.bands.size < STUDIO_PARAMETRIC_BAND_CEILING
    }

    // Pending mode-switch / GRAPHIC band-count target (see design note 2 in the
    // KDoc), armed only when the current curve is isDirty(...) against `presets`.
    // Non-null while the confirm dialog is showing; cleared on confirm or cancel.
    var pendingModeSwitch by remember { mutableStateOf<EqMode?>(null) }
    var pendingGraphicBandCount by remember { mutableStateOf<Int?>(null) }

    // The single committed-mutation choke point every stepper/mode
    // path below routes through: records the PRE-edit `config` (before the
    // caller's `new` takes effect) then pushes `new` through the SAME
    // `onConfigChanged` path unchanged (`false` immediate-flag semantics
    // preserved). Deliberately NOT used by the live paint push
    // (`onPaintConfigChanged`, mid-stroke) — only committed edits are
    // history-worthy (one entry per committed stroke/edit).
    fun commitConfig(new: EqConfiguration) {
        editHistory.record(config)
        onConfigChanged(new, false)
    }

    fun applyModeSwitch(newMode: EqMode) {
        val defaultCount = if (newMode == EqMode.GRAPHIC) STUDIO_GRAPHIC_DEFAULT_COUNT else STUDIO_PARAMETRIC_DEFAULT_COUNT
        commitConfig(config.copy(mode = newMode, bands = generateBands(defaultCount, newMode)))
    }

    // No per-mode band memory is reachable here (design note 1); a dirty
    // outgoing curve is confirm-gated (note 2). Routes
    // through the extracted, unit-testable [studioCurveReplaceNeedsConfirm]
    // predicate — the SAME isDirty(...) check EqScreen.changeBandCount uses.
    fun selectMode(newMode: EqMode) {
        // Redundant in-callback guard (defense-in-depth) alongside the FilterChip
        // `enabled = modeControlsEnabled` gate, mirroring EqScreen's own
        // `onModeGraphicClick`/`onModeParametricClick` double-gate
        // (EqScreen.kt:731,750). `enabled=false` alone is a UI-only
        // gate; a stale/racing lambda invocation should still no-op.
        if (isAutoEqLocked) return
        if (newMode == config.mode) return
        if (studioCurveReplaceNeedsConfirm(config.mode, config.bands, bandCount, presets)) {
            pendingModeSwitch = newMode
        } else {
            applyModeSwitch(newMode)
        }
    }

    // GRAPHIC confirm-gates behind [studioCurveReplaceNeedsConfirm] (design note
    // 2); PARAMETRIC is unguarded by design
    // (targeted surgery via the shipped desk-foot helpers never discards
    // bands other than the one added/removed).
    fun decrementBand() {
        // Defense-in-depth guard — see selectMode's matching note above;
        // mirrors EqScreen's double-gate idiom.
        if (isAutoEqLocked) return
        when (config.mode) {
            EqMode.GRAPHIC -> prevCount?.let { newCount ->
                if (studioCurveReplaceNeedsConfirm(config.mode, config.bands, bandCount, presets)) {
                    pendingGraphicBandCount = newCount
                } else {
                    commitConfig(config.copy(bands = generateBands(newCount, EqMode.GRAPHIC)))
                }
            }
            EqMode.PARAMETRIC -> if (config.bands.size > 1) {
                commitConfig(config.copy(bands = removeParametricBandAt(config.bands, config.bands.lastIndex)))
            }
        }
    }

    fun incrementBand() {
        // Defense-in-depth guard — see selectMode's matching note above;
        // mirrors EqScreen's double-gate idiom.
        if (isAutoEqLocked) return
        when (config.mode) {
            EqMode.GRAPHIC -> nextCount?.let { newCount ->
                if (studioCurveReplaceNeedsConfirm(config.mode, config.bands, bandCount, presets)) {
                    pendingGraphicBandCount = newCount
                } else {
                    commitConfig(config.copy(bands = generateBands(newCount, EqMode.GRAPHIC)))
                }
            }
            EqMode.PARAMETRIC -> if (config.bands.size < STUDIO_PARAMETRIC_BAND_CEILING) {
                commitConfig(config.copy(bands = appendNeutralParametricBand(config.bands)))
            }
        }
    }

    // Canvas-gesture undo (two-finger tap) is intentionally not provided —
    // palette buttons are the affordance.
    fun undo() {
        if (isAutoEqLocked || isPainting) return
        editHistory.undo(config)?.let { onConfigChanged(it, false) }
    }

    fun redo() {
        if (isAutoEqLocked || isPainting) return
        editHistory.redo(config)?.let { onConfigChanged(it, false) }
    }

    // Confirm dialogs mirroring EqScreen's "Replace EQ?" idiom
    // (AlertDialog + VoxDialogTitle + auramiteBorder + MatteBlack container,
    // WarmWhiteAccent confirm / DimWhite cancel). Copy:
    // "Replace current EQ? Unsaved changes will be lost."
    if (pendingModeSwitch != null) {
        AlertDialog(
            onDismissRequest = { pendingModeSwitch = null },
            containerColor = MatteBlack,
            modifier = Modifier.auramiteBorder(),
            title = { VoxDialogTitle("Replace EQ?") },
            text = {
                Text(
                    "Replace current EQ? Unsaved changes will be lost.",
                    color = DimWhite,
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    applyModeSwitch(pendingModeSwitch!!)
                    pendingModeSwitch = null
                }) { Text("Replace", color = WarmWhiteAccent) }
            },
            dismissButton = {
                TextButton(onClick = { pendingModeSwitch = null }) {
                    Text("Cancel", color = DimWhite)
                }
            },
        )
    }

    if (pendingGraphicBandCount != null) {
        AlertDialog(
            onDismissRequest = { pendingGraphicBandCount = null },
            containerColor = MatteBlack,
            modifier = Modifier.auramiteBorder(),
            title = { VoxDialogTitle("Replace EQ?") },
            text = {
                Text(
                    "Replace current EQ? Unsaved changes will be lost.",
                    color = DimWhite,
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val newCount = pendingGraphicBandCount!!
                    commitConfig(config.copy(bands = generateBands(newCount, EqMode.GRAPHIC)))
                    pendingGraphicBandCount = null
                }) { Text("Replace", color = WarmWhiteAccent) }
            },
            dismissButton = {
                TextButton(onClick = { pendingGraphicBandCount = null }) {
                    Text("Cancel", color = DimWhite)
                }
            },
        )
    }

    // BP popup state, hoisted HERE (the shell owner scope)
    // rather than inside [StudioPalette], so the dialog overlays the
    // fullscreen Studio surface correctly regardless of which of the three
    // shells ([PhoneStudioShell]/[TabletLandscapeStudioShell]/
    // [TabletPortraitStudioShell]) is active — mirrors [EqScreen]'s
    // `showTogglePopup` shape.
    var showBpPopup by remember { mutableStateOf(false) }

    if (showBpPopup) {
        AlertDialog(
            onDismissRequest = { showBpPopup = false },
            containerColor = MatteBlack,
            modifier = Modifier.auramiteBorder(),
            title = { VoxDialogTitle("Alteration Forbidden") },
            text = {
                // Flavor pool per BitPerfectLockoutFlavor.kt; remember{} so the
                // chosen line stays stable for the dialog's lifetime and rolls
                // fresh only on the next open.
                val flavorText = rememberAlterationForbiddenText()
                Text(
                    flavorText,
                    color = DimWhite,
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(onClick = { showBpPopup = false }) { Text("OK", color = WarmWhiteAccent) }
            },
        )
    }

    // Pure arithmetic composition, no new DSP. headroomDb reads DIRECTLY off
    // `config` (always available — a stored policy value, not a processor
    // diagnostic); the true-peak estimate is the sum of the two reused inputs
    // threaded in via params, formatted+labeled by [studioHonestyReadoutText]
    // (BINDING "est." token + "—" null-fallback, `diagnostic_surface_charter.md`
    // SR6 — marketing labels forbidden — + SR5/D2 — nullable-never-fabricated;
    // SR3/SR4 govern RenderMetadata/RenderFidelity shape, not this binding).
    val honestyReadoutText = studioHonestyReadoutText(
        sourceTruePeakDbtp = sourceTruePeakDbtp,
        eqPeakGainDb = eqPeakGainDb,
        headroomDb = config.userHeadroomDb,
    )

    val frameContent: @Composable (Modifier) -> Unit = { frameModifier ->
        StudioSurfaceContent(
            mode = config.mode,
            bands = config.bands,
            sampleRateHz = sampleRateHz,
            bandCount = bandCount,
            honestyReadoutText = honestyReadoutText,
            canDecrement = canDecrement,
            canIncrement = canIncrement,
            canUndo = editHistory.canUndo && !isAutoEqLocked && !isPainting,
            canRedo = editHistory.canRedo && !isAutoEqLocked && !isPainting,
            onUndo = ::undo,
            onRedo = ::redo,
            dspMutationEnabled = dspMutationEnabled,
            isAutoEqLocked = isAutoEqLocked,
            isPainting = isPainting,
            isBitPerfect = isBitPerfect,
            canPaint = paintGateEnabled,
            paletteWidth = studioPaletteWidth,
            onModeSelected = ::selectMode,
            onDecrementBand = ::decrementBand,
            onIncrementBand = ::incrementBand,
            onApply = onApplyEq,
            onApplyLocked = { showBpPopup = true },
            onClose = onClose,
            // The paint gesture works purely in `List<BiquadBand>`;
            // this composable (which HOLDS `config`) is the one place that
            // re-wraps a painted band list into a full EqConfiguration before
            // handing it to the ViewModel-routed callbacks (one `bands`
            // truth, no second writer).
            onPaintedBandsChanged = { newBands -> onPaintConfigChanged(config.copy(bands = newBands)) },
            // Record the PRE-stroke baseline
            // captured at stroke start, NOT the live `config` (which has
            // already absorbed the stroke via the hoisted `_eqConfiguration`
            // round-trip through `onPaintConfigChanged`). `take()` returns
            // null only if no stroke was armed, in which case nothing is
            // recorded.
            onPaintStrokeCommitted = { newBands ->
                strokeTracker.take()?.let { editHistory.record(it) }
                onPaintStrokeEnd(config.copy(bands = newBands))
            },
            onPaintingActiveChanged = { active ->
                if (shouldArmStroke(active, activeDragCount)) {
                    // Freeze the PRE-stroke baseline here, at
                    // stroke start: this callback fires from onDragStart
                    // BEFORE the first live paint push drifts the hoisted
                    // `config` (config only changes on the NEXT recomposition,
                    // after this callback returns). See
                    // StudioStrokeSnapshotTracker KDoc.
                    strokeTracker.arm(config)
                }
                activeDragCount = (activeDragCount + if (active) 1 else -1).coerceAtLeast(0)
            },
            haptics = studioHaptics,
            glowController = studioGlowController,
            glowEnabled = studioGlowEnabled,
            modifier = frameModifier,
        )
    }

    // See [isPhoneFormFactor] param KDoc and
    // [resolveStudioShellKind] (the extracted, unit-testable predicate this
    // `when` delegates to).
    when (resolveStudioShellKind(isPhoneFormFactor, voxDims.orientation)) {
        StudioShellKind.Phone ->
            PhoneStudioShell(expandProgress = expandProgress, modifier = modifier, content = frameContent)
        StudioShellKind.TabletLandscape ->
            TabletLandscapeStudioShell(expandProgress = expandProgress, modifier = modifier, content = frameContent)
        StudioShellKind.TabletPortrait ->
            TabletPortraitStudioShell(expandProgress = expandProgress, modifier = modifier, content = frameContent)
    }
}

/** The three [TuningStudioShell] container presentations — see [resolveStudioShellKind]. */
internal enum class StudioShellKind { Phone, TabletLandscape, TabletPortrait }

/**
 * The pure, Compose-free routing predicate
 * [TuningStudioShell] dispatches on, extracted so the regression (every
 * force-rotated phone misrouting to [TabletPortraitStudioShell]) has a
 * direct unit-test proof artifact, mirroring the
 * `MainActivity.orientationForSmallestWidth` pure-predicate-extraction
 * precedent (`MainActivityOrientationGateTest`).
 *
 * [isPhoneFormFactor] takes priority over [orientation] unconditionally:
 * a phone (`smallestScreenWidthDp < 600`) force-rotated to landscape for the
 * Studio session must resolve to [StudioShellKind.Phone] — orientation is
 * irrelevant once form factor says "phone." Routing on
 * `voxDims.screenClass` instead would misroute: it is derived from the POST-ROTATION
 * landscape width and therefore classifies as XLarge/XXLarge for every
 * phone, landing on [StudioShellKind.TabletPortrait] (a height-starved
 * modal) rather than [StudioShellKind.Phone] (fullscreen).
 */
internal fun resolveStudioShellKind(isPhoneFormFactor: Boolean, orientation: VoxOrientation): StudioShellKind = when {
    isPhoneFormFactor -> StudioShellKind.Phone
    orientation == VoxOrientation.Landscape -> StudioShellKind.TabletLandscape
    else -> StudioShellKind.TabletPortrait
}

/**
 * The pure, Compose-free enablement
 * predicate every Studio mutation control (mode chips, band stepper, Apply
 * Now) gates on. Extracted for a direct unit-test proof artifact that
 * `isAutoEqLocked = true` disables Studio controls even when
 * `dspMutationEnabled = true`, mirroring EqScreen's `isAutoEqLocked`
 * band-control lockout (`EqBandListContent`).
 *
 * [isPainting] defaults to `false`, so 2-arg callers are unaffected — no
 * second predicate. When `true` (a paint stroke is in flight), it disables the
 * SAME controls this predicate already gates: the palette dim is a functional
 * DISABLE of the band stepper while a stroke is in flight (a cosmetic dim
 * would reopen the stale-index hazard the guard exists to kill), extended to
 * the mode chips and Apply Now as well, since all three read this one predicate.
 * **Deliberately NOT used to gate the paint canvas itself** — see
 * [TuningStudioShell]'s `paintGateEnabled`/`mutationControlsEnabled` split
 * comment for why threading `isPainting` into the paint gesture's own gate
 * would self-abort every stroke the instant it starts.
 */
internal fun studioMutationControlsEnabled(
    dspMutationEnabled: Boolean,
    isAutoEqLocked: Boolean,
    isPainting: Boolean = false,
): Boolean = dspMutationEnabled && !isAutoEqLocked && !isPainting

/**
 * True exactly at a paint stroke's START (the 0→1 `activeDragCount`
 * transition), the single moment [StudioStrokeSnapshotTracker.arm] must fire
 * to freeze the pre-stroke baseline before any live mid-stroke push drifts the
 * hoisted `config`. Extracted as a pure predicate (mirroring
 * [studioMutationControlsEnabled]/[resolveStudioShellKind]) so the arm-timing
 * guard gets direct JVM coverage without a Compose harness.
 */
internal fun shouldArmStroke(active: Boolean, activeDragCount: Int): Boolean =
    active && activeDragCount == 0

/**
 * The three outcomes an Apply Now tap can resolve to, per [resolveStudioApplyTapOutcome].
 */
internal enum class StudioApplyTapOutcome {
    /** BP-locked — show the "Alteration Forbidden" dialog, never call [StudioPalette.onApply]. */
    ShowAlterationForbiddenPopup,
    /** Not BP-locked and mutation-enabled — the ordinary Apply path. */
    Apply,
    /** Not BP-locked but mutation-disabled — no-op (defense-in-depth; unreachable via the UI
     *  since the button's Material3 `enabled` is false in this case and swallows the tap). */
    Blocked,
}

/**
 * The pure, Compose-free predicate [StudioPalette]'s Apply Now `onClick` routes through,
 * extracted for direct unit-test coverage mirroring
 * [studioMutationControlsEnabled]/[resolveStudioShellKind]/[shouldArmStroke].
 *
 * [isBitPerfect] takes unconditional precedence: under BP, Apply Now is
 * ALWAYS routed to the popup regardless of [mutationControlsEnabled] — curve
 * editing stays free under BP, but the terminal "make it
 * audible" action is never reachable, exactly mirroring
 * [com.voxmachinaaudio.player.ui.screens.dsp.ResamplerSubSection]'s
 * `ModeCard` "isLocked shows the popup" split from the SEPARATE
 * `dspMutationEnabled` (I-ADOPTION-GATED) disable source — two distinct
 * disable sources, two distinct expressions, same idiom this file's own
 * `paintGateEnabled`/`mutationControlsEnabled` split already documents.
 */
internal fun resolveStudioApplyTapOutcome(
    isBitPerfect: Boolean,
    mutationControlsEnabled: Boolean,
): StudioApplyTapOutcome = when {
    isBitPerfect -> StudioApplyTapOutcome.ShowAlterationForbiddenPopup
    mutationControlsEnabled -> StudioApplyTapOutcome.Apply
    else -> StudioApplyTapOutcome.Blocked
}

/**
 * The pure, Compose-free
 * predicate [TuningStudioShell]'s `selectMode` / `decrementBand` /
 * `incrementBand` gate a confirm dialog on, extracted for a direct unit-test
 * proof artifact that a dirty/non-flat curve arms the confirm (does NOT
 * silently mutate) while a flat or preset-matching curve proceeds
 * unconfirmed. Thin wrapper over the SAME [isDirty] (`EqFormatUtils.kt`)
 * check `EqScreen.changeBandCount` uses — no second dirty-detection
 * implementation.
 */
internal fun studioCurveReplaceNeedsConfirm(
    mode: EqMode,
    bands: List<BiquadBand>,
    bandCount: Int,
    presets: List<EqPresetStore.EqPreset>,
): Boolean = isDirty(mode, bands, bandCount, presets)

/**
 * Drives the opening scale+fade (~300ms, [FastOutSlowInEasing]) once per
 * composition of [TuningStudioShell] — there is no re-entry key because the
 * caller (`MainActivity`) mounts/unmounts this whole composable via
 * `if (studioOpen) { ... }`, so a fresh [Animatable] at 0f is exactly "just
 * opened" every time. Snaps straight to 1f under reduce-motion (judgment
 * call 5/6 above) — no animation runs at all.
 */
@Composable
private fun rememberStudioExpandProgress(reduceMotion: Boolean): Float {
    val progress = remember { Animatable(if (reduceMotion) 1f else 0f) }
    LaunchedEffect(Unit) {
        if (!reduceMotion) {
            progress.animateTo(
                targetValue = 1f,
                animationSpec = tween(durationMillis = STUDIO_EXPAND_DURATION_MS, easing = FastOutSlowInEasing),
            )
        }
    }
    return progress.value
}

private fun Modifier.studioExpandTransform(progress: Float, origin: TransformOrigin): Modifier = this.graphicsLayer {
    val scale = STUDIO_EXPAND_SCALE_FLOOR + (1f - STUDIO_EXPAND_SCALE_FLOOR) * progress
    scaleX = scale
    scaleY = scale
    alpha = progress
    transformOrigin = origin
}

/**
 * Consume ALL touch input so the host screen underneath this overlay never
 * receives events — the same idiom as [com.voxmachinaaudio.player.ui.screens.sanctum.VeilWelding],
 * factored out here so all three shells share one definition instead of
 * three copies.
 */
@Composable
private fun studioInputConsumeModifier(): Modifier = Modifier.pointerInput(Unit) {
    awaitPointerEventScope {
        while (true) {
            awaitPointerEvent()
        }
    }
}

/** Phone (sw<600): fullscreen. Orientation is already forced to landscape by the caller before this composes. */
@Composable
private fun PhoneStudioShell(
    expandProgress: Float,
    modifier: Modifier = Modifier,
    content: @Composable (Modifier) -> Unit,
) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(MatteBlack)
            .then(studioInputConsumeModifier()),
    ) {
        content(
            Modifier
                .fillMaxSize()
                .studioExpandTransform(expandProgress, TransformOrigin(0.5f, 0f)),
        )
    }
}

/**
 * Tablet-portrait (sw>=600, portrait): magnified modal — large centered
 * surface over a scrim, framed with the canonical dialog [auramiteBorder]
 * (this surface reads as a dialog-shaped modal, unlike the near-fullscreen
 * landscape takeover below, which does not gild its edge).
 */
@Composable
private fun TabletPortraitStudioShell(
    expandProgress: Float,
    modifier: Modifier = Modifier,
    content: @Composable (Modifier) -> Unit,
) {
    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .then(studioInputConsumeModifier()),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = STUDIO_SCRIM_ALPHA * expandProgress)),
        )
        val cardWidthDp = (maxWidth.value * STUDIO_MODAL_WIDTH_FRACTION)
            .coerceAtMost(STUDIO_MODAL_MAX_WIDTH_DP)
        val cardHeightDp = maxHeight.value * STUDIO_MODAL_HEIGHT_FRACTION
        content(
            Modifier
                .width(cardWidthDp.dp)
                .height(cardHeightDp.dp)
                .studioExpandTransform(expandProgress, TransformOrigin(0.5f, 0.5f))
                .clip(RoundedCornerShape(28.dp))
                .background(MatteBlack)
                .auramiteBorder(),
        )
    }
}

/**
 * Tablet-landscape (sw>=600, landscape): scrimmed near-fullscreen takeover —
 * most of the window, a visible scrim margin rather than a full bleed, no
 * dialog-style gilded edge (this reads as a canvas takeover, not a modal).
 */
@Composable
private fun TabletLandscapeStudioShell(
    expandProgress: Float,
    modifier: Modifier = Modifier,
    content: @Composable (Modifier) -> Unit,
) {
    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .then(studioInputConsumeModifier()),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = STUDIO_SCRIM_ALPHA * expandProgress)),
        )
        val cardWidthDp = maxWidth.value * STUDIO_TAKEOVER_WIDTH_FRACTION
        val cardHeightDp = maxHeight.value * STUDIO_TAKEOVER_HEIGHT_FRACTION
        content(
            Modifier
                .width(cardWidthDp.dp)
                .height(cardHeightDp.dp)
                .studioExpandTransform(expandProgress, TransformOrigin(0.5f, 0.5f))
                // Reuses the 28.dp
                // dialog-family corner token TabletPortraitStudioShell (and
                // every VoxDialogBorder-framed surface, e.g. auramiteBorder)
                // already uses, for corner-radius consistency across the
                // Studio's own two tablet shells.
                .clip(RoundedCornerShape(28.dp))
                .background(MatteBlack),
        )
    }
}

/**
 * Container adapts (the three shells above); the experience does not —
 * this is that one shared experience. Left palette + PAINTABLE curve + close
 * glyph.
 *
 * The curve is paintable: [Modifier.studioPaintGesture]
 * wraps [FrequencyResponseCurve] in the canvas [Box] below, wired to the
 * SAME [bands] this composable already threads through for rendering. See
 * [studioPaintGesture]'s own KDoc for the gesture contract; see
 * [TuningStudioShell]'s `paintGateEnabled`/`mutationControlsEnabled` split
 * comment for why [canPaint] deliberately does NOT fold in [isPainting].
 *
 * @param canUndo `editHistory.canUndo && !isAutoEqLocked && !isPainting`,
 *   computed at the [TuningStudioShell] call site (see [StudioEditHistory]).
 *   Threaded straight into [StudioPalette]'s undo [IconButton] `enabled`.
 * @param canRedo Symmetric to [canUndo].
 * @param paletteWidth Computed by the caller
 *   ([TuningStudioShell]) on the orientation-invariant `isPhoneFormFactor`
 *   predicate, NOT read from `voxDims.studioPaletteWidth` directly here; see
 *   the file-header note for why.
 * @param canPaint `studioMutationControlsEnabled`
 *   WITHOUT `isPainting` folded in (see [TuningStudioShell]'s split-gate
 *   comment for why folding it in here would self-abort every stroke).
 * @param isPainting `activeDragCount > 0`, threaded down so
 *   [StudioPalette] can fold it into the SAME `studioMutationControlsEnabled`
 *   call [canDecrement]/[canIncrement] already used.
 * @param isBitPerfect Session-static,
 *   threaded straight down to [StudioPalette]'s Apply Now button; see
 *   [TuningStudioShell]'s own `isBitPerfect` param KDoc for the full contract.
 *   Gates ONLY Apply Now — [canPaint]/mode chips/band stepper are unaffected.
 * @param onPaintedBandsChanged Mid-stroke batched write
 *   ([Modifier.studioPaintGesture]'s `onPaint`).
 * @param onPaintStrokeCommitted Stroke-end/cancel commit
 *   ([Modifier.studioPaintGesture]'s `onStrokeEnd`).
 * @param onPaintingActiveChanged Drives the shared `activeDragCount`
 *   instance ([Modifier.studioPaintGesture]'s `onPaintingChanged`).
 * @param onUndo [StudioEditHistory.undo] wired at the
 *   [TuningStudioShell] call site; threaded straight into [StudioPalette]'s
 *   undo [IconButton] `onClick`.
 * @param onRedo Symmetric to [onUndo].
 * @param haptics The acquired, tiered [StudioHaptics] dispatcher,
 *   threaded straight into [Modifier.studioPaintGesture]'s own `haptics`
 *   param (see its KDoc for the dispatch contract). This composable does no
 *   crossing detection of its own.
 * @param glowController The session-lifetime [StudioGlowController]
 *   ([rememberStudioGlowController]), threaded straight into
 *   [Modifier.studioPaintGesture]'s `onGlowPulse` (fires pulses) AND into
 *   [Modifier.studioGlowOverlay] on the canvas [Box] below (renders them) —
 *   the SAME instance for both halves, one controller per session.
 * @param glowEnabled `!reduceMotion`, computed at the
 *   [TuningStudioShell] call site (this composable does not call
 *   `rememberReduceMotion()` itself). Deliberately independent of
 *   [hapticsEnabled]/[haptics] — see [Modifier.studioPaintGesture]'s
 *   `glowEnabled` KDoc.
 * @param onApplyLocked Fired instead
 *   of [onApply] when [isBitPerfect] is true (see [resolveStudioApplyTapOutcome]);
 *   wired at the [TuningStudioShell] call site to `showBpPopup = true`.
 * @param honestyReadoutText The composed
 *   `est. true-peak <value> · headroom <value>` string ([studioHonestyReadoutText]),
 *   rendered as a TRUE sibling Row centered over the canvas column, ABOVE
 *   the palette+canvas Row — occupies its own
 *   measured layout height, so it can never overlap
 *   [FrequencyResponseCurve]'s drawable region regardless of fontScale or
 *   bucket. Small mono-ish numeric text, DimWhite on MatteBlack, no glow.
 *   Passive display — this composable does no arithmetic
 *   of its own.
 */
@Composable
private fun StudioSurfaceContent(
    mode: EqMode,
    bands: List<BiquadBand>,
    sampleRateHz: Int,
    bandCount: Int,
    honestyReadoutText: String,
    canDecrement: Boolean,
    canIncrement: Boolean,
    canUndo: Boolean,
    canRedo: Boolean,
    dspMutationEnabled: Boolean,
    isAutoEqLocked: Boolean,
    isPainting: Boolean,
    isBitPerfect: Boolean,
    canPaint: Boolean,
    paletteWidth: Dp,
    onModeSelected: (EqMode) -> Unit,
    onDecrementBand: () -> Unit,
    onIncrementBand: () -> Unit,
    onUndo: () -> Unit,
    onRedo: () -> Unit,
    onApply: () -> Unit,
    onApplyLocked: () -> Unit,
    onClose: () -> Unit,
    onPaintedBandsChanged: (List<BiquadBand>) -> Unit,
    onPaintStrokeCommitted: (List<BiquadBand>) -> Unit,
    onPaintingActiveChanged: (Boolean) -> Unit,
    haptics: StudioHaptics?,
    glowController: StudioGlowController,
    glowEnabled: Boolean,
    modifier: Modifier = Modifier,
) {
    val voxDims = LocalVoxDimensions.current
    Box(modifier = modifier) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(voxDims.spacerMd),
        ) {
            // A TRUE sibling
            // Row, not an overlay: it occupies its own measured layout
            // height, so the palette+canvas Row below always starts BELOW
            // it — the readout can never intrude on the curve's drawable
            // region, at any fontScale or bucket, because the two are
            // stacked in flow rather than z-layered. Mirrors the
            // palette+canvas Row's own `paletteWidth` + spacerMd gutter so
            // this Text centers over the CANVAS column only (NOT the full
            // palette+canvas span, which drifts the readout
            // left of the curve on phones). `end` padding reserves clearance
            // from the top-end close IconButton's 48dp footprint so growth
            // at fontScale 1.0 can't collide; maxLines=1 + Ellipsis caps
            // overflow the reservation doesn't fully absorb.
            //
            // The leading element is a bare `Spacer(paletteWidth)`, reserving
            // the palette-width gutter so this Text keeps centering over the
            // canvas column rather than the full palette+canvas span.
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Spacer(modifier = Modifier.width(paletteWidth))
                Text(
                    text = honestyReadoutText,
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                    color = DimWhite,
                    fontSize = 12.sp,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .weight(1f)
                        .padding(end = STUDIO_CLOSE_BUTTON_CLEARANCE_DP),
                )
            }
            Spacer(modifier = Modifier.height(voxDims.spacerSm))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            ) {
                StudioPalette(
                    mode = mode,
                    bandCount = bandCount,
                    canDecrement = canDecrement,
                    canIncrement = canIncrement,
                    canUndo = canUndo,
                    canRedo = canRedo,
                    dspMutationEnabled = dspMutationEnabled,
                    isAutoEqLocked = isAutoEqLocked,
                    isPainting = isPainting,
                    isBitPerfect = isBitPerfect,
                    onModeSelected = onModeSelected,
                    onDecrementBand = onDecrementBand,
                    onIncrementBand = onIncrementBand,
                    onUndo = onUndo,
                    onRedo = onRedo,
                    onApply = onApply,
                    onApplyLocked = onApplyLocked,
                    modifier = Modifier
                        .width(paletteWidth)
                        .fillMaxHeight(),
                )
                Spacer(modifier = Modifier.width(voxDims.spacerMd))
                // The gesture
                // Box, `liveBands` render override, and `FrequencyResponseCurve`
                // are extracted into their own composable ([StudioPaintCanvas])
                // so a per-frame `liveBands` write recomposes ONLY the canvas,
                // not this whole `StudioSurfaceContent` (and therefore not the
                // sibling [StudioPalette]). Mid-stroke pushes also do not write
                // the StateFlow (see [PlaybackViewModel.previewEqConfiguration]
                // KDoc). All gesture wiring, the
                // `rememberUpdatedState` stale-closure discipline, glow, and the
                // curve's render contract are documented on
                // [StudioPaintCanvas]'s own KDoc.
                StudioPaintCanvas(
                    bands = bands,
                    sampleRateHz = sampleRateHz,
                    mode = mode,
                    canPaint = canPaint,
                    onPaintedBandsChanged = onPaintedBandsChanged,
                    onPaintStrokeCommitted = onPaintStrokeCommitted,
                    onPaintingActiveChanged = onPaintingActiveChanged,
                    haptics = haptics,
                    glowController = glowController,
                    glowEnabled = glowEnabled,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                )
            }
        }
        // 48dp touch-target floor via IconButton's Material3 default.
        IconButton(
            onClick = onClose,
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(voxDims.spacerSm),
        ) {
            Icon(
                imageVector = Icons.Filled.Close,
                contentDescription = "Close Tuning Studio",
                tint = DimWhite,
            )
        }
    }
}

/**
 * The paintable canvas — extracted from [StudioSurfaceContent] so the
 * per-frame `liveBands` render
 * override lives in its own recomposition scope, isolated from the sibling
 * [StudioPalette]. Hosts the gesture wiring, stale-closure
 * discipline, glow overlay, and curve render contract — see the call site's
 * own comment for why this is
 * split out (companion to [PlaybackViewModel.previewEqConfiguration],
 * which stops mid-stroke pushes from writing `_eqConfiguration` at all).
 *
 * @param bands Committed bands from `config` — stable mid-stroke (the
 *   paint-preview path does not drift the
 *   StateFlow), so this composable's own params stay stable across a stroke
 *   and it only recomposes from its own `liveBands` writes.
 */
@Composable
private fun StudioPaintCanvas(
    bands: List<BiquadBand>,
    sampleRateHz: Int,
    mode: EqMode,
    canPaint: Boolean,
    onPaintedBandsChanged: (List<BiquadBand>) -> Unit,
    onPaintStrokeCommitted: (List<BiquadBand>) -> Unit,
    onPaintingActiveChanged: (Boolean) -> Unit,
    haptics: StudioHaptics?,
    glowController: StudioGlowController,
    glowEnabled: Boolean,
    modifier: Modifier = Modifier,
) {
    // `rememberUpdatedState` keeps the gesture owner's gesture-start read of
    // `bands` fresh across recompositions (stale-closure idiom — the
    // pointerInput block below is only keyed on `canPaint`, not `bands`, so a
    // raw captured `bands` reference would go stale after the FIRST
    // recomposition; see `studioPaintGesture`'s `bandsProvider` KDoc).
    val latestBands = rememberUpdatedState(bands)
    // The three paint
    // callbacks below are captured by the SAME `pointerInput(canPaint)`
    // coroutine `bandsProvider` warns about above: `studioPaintGesture`
    // only restarts on a `canPaint` flip, so a raw captured lambda
    // reference (this composable's own params) would go stale across
    // any recomposition that hands in a NEW lambda instance without
    // flipping `canPaint` — mirrors `latestBands`'s own rationale,
    // applied to the callback identities rather than the data.
    val latestOnPaint = rememberUpdatedState(onPaintedBandsChanged)
    val latestOnStrokeEnd = rememberUpdatedState(onPaintStrokeCommitted)
    val latestOnPaintingChanged = rememberUpdatedState(onPaintingActiveChanged)
    // `glowEnabled` crosses the SAME `pointerInput(canPaint)` closure the
    // siblings above wrap. Dereferencing `.value` at the call site would produce
    // a plain `Boolean` that freezes into the coroutine's closure exactly like
    // the raw parameter would, so `studioPaintGesture`'s `glowEnabled` parameter
    // is a PROVIDER (`() -> Boolean`, mirroring `bandsProvider`) and the deref
    // below is a LAMBDA passed as the argument — `latestGlowEnabled.value` is
    // only read when that lambda is actually invoked INSIDE the gesture
    // coroutine at each drag sample, structurally identical to
    // `bandsProvider = { latestBands.value }` above. This is genuine live-read
    // insurance against a future reactive reduce-motion signal:
    // `rememberReduceMotion()` is a one-shot non-reactive read today, so there
    // is no observable behavior change yet, but a live source wired in later
    // would take effect mid-stroke without needing a `canPaint` relaunch.
    // (`haptics` needs no wrapper — it is a stable object read live inside
    // `StudioHaptics.fire`, see its KDoc below.)
    val latestGlowEnabled = rememberUpdatedState(glowEnabled)
    // A LOCAL, synchronously-updated render override for the
    // in-progress stroke. Without this, the curve only redraws
    // once `onPaintedBandsChanged` round-trips through
    // `PlaybackViewModel.updateEqConfiguration` →
    // `_eqConfiguration.value` (conflated StateFlow) →
    // `collectAsStateWithLifecycle` → recomposition — real
    // per-sample latency on top of the render-path cost in
    // `FrequencyResponseCurve.kt`. `liveBands` is RENDER-ONLY:
    // it never substitutes for the `onPaintedBandsChanged`/
    // `onPaintStrokeCommitted` calls below (both still fire, so
    // the VM/audio/history/undo path is unaffected), and it is
    // never read by anything except the `FrequencyResponseCurve`
    // call just below. This state lives HERE, in
    // [StudioPaintCanvas], not in [StudioSurfaceContent] — a
    // per-frame write recomposes only this composable, not the
    // sibling [StudioPalette].
    var liveBands by remember { mutableStateOf<List<BiquadBand>?>(null) }
    Box(
        modifier = modifier
            .studioPaintGesture(
                canPaint = canPaint,
                bandsProvider = { latestBands.value },
                onPaint = { newBands ->
                    // Immediate, same-frame visual — set BEFORE
                    // delegating upstream so the curve never
                    // waits on the StateFlow round-trip.
                    liveBands = newBands
                    latestOnPaint.value(newBands)
                },
                onStrokeEnd = { finalBands ->
                    // Commit first (unchanged VM/history path),
                    // THEN clear the override: by the time this
                    // returns, `onPaintStrokeCommitted` has
                    // synchronously set `_eqConfiguration.value`
                    // to `finalBands`, so `config`/`bands` will
                    // already agree with the just-cleared
                    // override on the next recomposition — no
                    // visible jump. Covers ALL stroke-exit paths
                    // (`onDragEnd`, `onDragCancel`, and the
                    // coroutine-cancellation `finally` rebalance
                    // in `studioPaintGesture`) since they all
                    // funnel through this same `onStrokeEnd`
                    // callback — see `studioPaintGesture`'s
                    // "NEW hazard" KDoc.
                    latestOnStrokeEnd.value(finalBands)
                    liveBands = null
                },
                onPaintingChanged = { latestOnPaintingChanged.value(it) },
                // A STABLE object reference (`remember`ed at
                // the TuningStudioShell owner scope, see
                // `rememberStudioHaptics` KDoc), not a per-recomposition
                // lambda, so no `rememberUpdatedState` wrapper is needed
                // here: `haptics.enabled` is read live inside
                // `StudioHaptics.fire` at dispatch time, never captured,
                // so it can never go stale even across a long-lived
                // `pointerInput(canPaint)` coroutine.
                haptics = haptics,
                // `glowEnabled` is a provider read live inside the gesture
                // coroutine (see `latestGlowEnabled` above); independent of
                // `haptics`/`hapticsEnabled` (see `glowEnabled` KDoc).
                glowEnabled = { latestGlowEnabled.value },
                // Co-choreographed with the haptic dispatch above (SAME
                // `studioPaintGesture` call, SAME crossing events) via the
                // shared `glowController`.
                onGlowPulse = { weight, x, y -> glowController.fire(weight, x, y) },
                // Gesture stays on this OUTER Box (full canvas area,
                // pointer input unchanged) — the curve and glow below are
                // compositing-layer-isolated siblings, see each
                // child's own comment.
            ),
    ) {
        FrequencyResponseCurve(
            // Render from the local,
            // synchronously-updated `liveBands` override while a
            // stroke is active; falls back to the VM-sourced
            // `bands` at rest and immediately after stroke-end
            // (see `liveBands` KDoc above). Render-only — never
            // fed into any history/commit/VM path.
            bands = liveBands ?: bands,
            sampleRateHz = sampleRateHz,
            mode = mode,
            // Pin the RENDER axis to the
            // SAME fixed ±12 axis studioPaintGesture's INPUT mapping
            // (canvasYToGainDb) uses, so finger position and drawn
            // curve position agree. See FrequencyResponseCurve's
            // fixedAxisMaxDb KDoc / canvasYToGainDb's "RESOLVED" note.
            fixedAxisMaxDb = STUDIO_PAINT_AXIS_MAX_DB,
            // Labels draw via the sibling `FrequencyLabelsOverlay` below, on its OWN
            // graphicsLayer, so they never re-rasterize on a gain-only paint
            // frame. The inline EqScreen editor call site has no such sibling
            // and stays at the default (true).
            showFrequencyLabels = false,
            // The curve re-records at ~120 Hz; without a compositing-layer
            // boundary every re-record would rebuild the ROOT
            // AndroidComposeView display list. `graphicsLayer()` gives this
            // Canvas its OWN cached
            // RenderNode: re-records stay scoped to this layer and never
            // bubble to the root; an unchanged frame just replays the
            // cached layer.
            modifier = Modifier.fillMaxSize().graphicsLayer(),
        )
        // The Hz-label overlay is a THIRD sibling with its OWN graphicsLayer,
        // fed a STABLE-referenced spec list so a gain-only frame skips it
        // entirely. Keyed on the enabled-FREQUENCY signature only.
        //
        // Labels depend only on band frequencies (stable mid-stroke — only gains
        // change), so key off the COMMITTED `bands`, never `liveBands` — reading
        // `liveBands` here would recompose this whole composable on every paint
        // event (isolation defeated).
        val enabledFreqSig = bands.filter { it.enabled }.map { it.frequency }
        val labelSpecs = remember(enabledFreqSig) {
            bands.filter { it.enabled }.map { it.frequency to formatBandFrequencyLabel(it.frequency) }
        }
        FrequencyLabelsOverlay(
            labelSpecs = labelSpecs,
            modifier = Modifier.fillMaxSize().graphicsLayer(),
        )
        Box(modifier = Modifier.fillMaxSize().graphicsLayer().studioGlowOverlay(glowController))
    }
}

/**
 * Left palette: mode selector (canonical [FilterChip] pills — correct
 * selection semantics), band stepper (IconButtons, NOT chips — chips are for
 * selection, not increment/decrement), undo/redo
 * (IconButtons, backed by [StudioEditHistory]), and the
 * gilded Apply Now action at the column base.
 */
@Composable
private fun StudioPalette(
    mode: EqMode,
    bandCount: Int,
    canDecrement: Boolean,
    canIncrement: Boolean,
    canUndo: Boolean,
    canRedo: Boolean,
    dspMutationEnabled: Boolean,
    isAutoEqLocked: Boolean,
    isPainting: Boolean,
    isBitPerfect: Boolean,
    onModeSelected: (EqMode) -> Unit,
    onDecrementBand: () -> Unit,
    onIncrementBand: () -> Unit,
    onUndo: () -> Unit,
    onRedo: () -> Unit,
    onApply: () -> Unit,
    /** Fired instead of [onApply] when
     *  [isBitPerfect] is true; see [resolveStudioApplyTapOutcome]. */
    onApplyLocked: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val voxDims = LocalVoxDimensions.current
    // Every mutation control in this palette is gated on
    // dspMutationEnabled AND !isAutoEqLocked (mirrors EqScreen's AutoEQ-locked
    // band-control lockout, EqBandListContent). Same extracted predicate the
    // parent [TuningStudioShell] uses for canDecrement/canIncrement.
    //
    // [isPainting] is folded in: mode chips AND
    // Apply Now (both read [modeControlsEnabled]) also disable while a
    // paint stroke is in flight, alongside the band stepper
    // (`canDecrement`/`canIncrement`, computed with the SAME 3-arg predicate
    // one level up in [TuningStudioShell]).
    val modeControlsEnabled = studioMutationControlsEnabled(dspMutationEnabled, isAutoEqLocked, isPainting)
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // Mode selector — canonical FilterChip pills, TWO STACKED full-width
        // chips, one per line, so each label gets the FULL palette width and
        // "PARAMETRIC" fits without truncation (no `weight`/ellipsis carve-out
        // needed).
        FilterChip(
            modifier = Modifier.fillMaxWidth(),
            selected = mode == EqMode.GRAPHIC,
            onClick = { onModeSelected(EqMode.GRAPHIC) },
            enabled = modeControlsEnabled,
            label = {
                Text(
                    "GRAPHIC",
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
        )
        Spacer(modifier = Modifier.height(voxDims.spacerXs))
        FilterChip(
            modifier = Modifier.fillMaxWidth(),
            selected = mode == EqMode.PARAMETRIC,
            onClick = { onModeSelected(EqMode.PARAMETRIC) },
            enabled = modeControlsEnabled,
            label = {
                Text(
                    "PARAMETRIC",
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
        )

        Spacer(modifier = Modifier.height(voxDims.spacerMd))

        // Band stepper — IconButtons flanking the live count, NOT FilterChips.
        // Fit-check: 48dp IconButton + spacerXs + up-to-2-digit
        // labelLarge count text + spacerXs + 48dp IconButton arithmetically
        // sums to ~124-140dp at the phone palette width (spacerXs=6dp,
        // palette width=144.dp per STUDIO_PHONE_PALETTE_WIDTH; the Studio only
        // ever renders force-rotated-landscape on phones, so the narrower
        // Compact/Regular VoxDimensions buckets never apply here) — tight but
        // fits at the touch-target floor (no shrink-below-48dp carve-out taken
        // here, unlike CantorObscuraPanel's hero-frame exception; that
        // carve-out is not reused for this surface). Arithmetic-only
        // verification, no device render evidence.
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(voxDims.spacerXs),
        ) {
            IconButton(onClick = onDecrementBand, enabled = canDecrement) {
                Icon(
                    imageVector = Icons.Outlined.Remove,
                    contentDescription = "Fewer bands",
                    tint = if (canDecrement) DimWhite else DimWhite.copy(alpha = 0.3f),
                )
            }
            Text(
                "$bandCount",
                style = MaterialTheme.typography.labelLarge,
                color = DimWhite,
            )
            IconButton(onClick = onIncrementBand, enabled = canIncrement) {
                Icon(
                    imageVector = Icons.Outlined.Add,
                    contentDescription = "More bands",
                    tint = if (canIncrement) DimWhite else DimWhite.copy(alpha = 0.3f),
                )
            }
        }

        Spacer(modifier = Modifier.height(voxDims.spacerMd))

        // Undo/redo. Enablement is `editHistory.canUndo/canRedo
        // && !isAutoEqLocked && !isPainting`, computed at the TuningStudioShell
        // call site (see [StudioSurfaceContent]'s `canUndo`/`canRedo` KDoc).
        Row(horizontalArrangement = Arrangement.spacedBy(voxDims.spacerXs)) {
            IconButton(onClick = onUndo, enabled = canUndo) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.Undo,
                    contentDescription = "Undo",
                    tint = if (canUndo) DimWhite else DimWhite.copy(alpha = 0.3f),
                )
            }
            IconButton(onClick = onRedo, enabled = canRedo) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.Redo,
                    contentDescription = "Redo",
                    tint = if (canRedo) DimWhite else DimWhite.copy(alpha = 0.3f),
                )
            }
        }

        Spacer(modifier = Modifier.weight(1f))

        // Apply Now — gilded terminal action. Auramite lives on the BORDER
        // (ornament, registry.O1) and nowhere else: fill stays a plain dark
        // surface, label uses WarmWhiteAccent (the primary-affordance text
        // token, registry.K1) — never Auramite on text/fill (registry.O2).
        // See design note 4 in the file KDoc.
        //
        // Under [isBitPerfect] the button renders LOCKED (dimmed text-color +
        // dimmed auramite ring alpha) but stays `enabled = true` so the tap
        // is still received: Compose's `Button(enabled = false)` SWALLOWS
        // clicks, which would make the "Alteration Forbidden" dialog
        // unreachable. This is `ResamplerSubSection.ModeCard`'s `isLocked`
        // treatment (color-channel dimming — `DimWhite.copy(alpha = 0.25f)`
        // text, `0.10f`-alpha border), NOT its SEPARATE `dspMutationEnabled`
        // treatment (whole-composable `Modifier.alpha(0.55f)`) — the two axes
        // stay visually distinct per that file's BP-separation rule; stacking
        // both on a single axis compounds multiplicatively and reads as
        // ABSENT rather than LOCKED. The tap is routed through
        // [resolveStudioApplyTapOutcome] rather than a second `enabled`
        // expression, mirroring `ModeCard`'s isLocked/dspMutationEnabled
        // split — two distinct disable sources, two distinct expressions.
        // Unchanged when `isBitPerfect == false`.
        Button(
            onClick = {
                when (resolveStudioApplyTapOutcome(isBitPerfect, modeControlsEnabled)) {
                    StudioApplyTapOutcome.ShowAlterationForbiddenPopup -> onApplyLocked()
                    StudioApplyTapOutcome.Apply -> onApply()
                    StudioApplyTapOutcome.Blocked -> Unit
                }
            },
            // Apply Now is also disabled while
            // AutoEQ-locked (Studio-specific — EqScreen's own Apply overlay
            // has no isAutoEqLocked gate). Under BP the
            // button stays enabled=true regardless (must remain tappable so
            // the lockout dialog is reachable — see the block comment above).
            enabled = isBitPerfect || modeControlsEnabled,
            shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = Color(0xFF1E1E1E),
                contentColor = if (isBitPerfect) DimWhite.copy(alpha = 0.25f) else WarmWhiteAccent,
            ),
            modifier = Modifier
                .fillMaxWidth()
                .auramiteBorderCard(alpha = if (isBitPerfect) 0.10f else 1f),
        ) {
            Text("Apply Now", style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}
