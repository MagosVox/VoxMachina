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

package com.voxmachinaaudio.player.ui.screens.sanctum

import android.os.Build
import android.view.HapticFeedbackConstants
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.R
import com.voxmachinaaudio.player.ui.theme.Auramite
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.viewmodel.MemoriaeSacraeState
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.cos
import kotlin.math.sin

/**
 * Returns the number of set bits (population count) in [bitmap].
 *
 * Correct for all 12-bit values in 0..0xFFF. Pure function — no Android or Compose
 * dependency; unit-tested in
 * [com.voxmachinaaudio.player.ui.screens.sanctum.ReliquariumThresholdTest].
 */
public fun dotPopcount(bitmap: Int): Int = Integer.bitCount(bitmap)

/**
 * Returns `true` if the bit at [bitIndex] (0..11) is NOT yet set in [bitmap].
 *
 * A fresh bit is one that transitions 0→1. Re-touching an already-set bit returns
 * `false` (no haptic, no opacity change). Pure function.
 */
public fun isDotFresh(bitmap: Int, bitIndex: Int): Boolean {
    require(bitIndex in 0..11) { "bitIndex must be in 0..11, got $bitIndex" }
    return (bitmap and (1 shl bitIndex)) == 0
}

/**
 * Returns the Compose-level alpha for the sigil Image given the current [bitmap].
 *
 * alpha = popcount(bitmap) / 12f, clamped to 0f..1f. At 0 dots the sigil is
 * invisible; at 12 dots it is fully opaque. Pure function.
 */
public fun sigilAlphaForBitmap(bitmap: Int): Float =
    (dotPopcount(bitmap) / 12f).coerceIn(0f, 1f)

/**
 * Returns `true` when [bitmap] has all twelve bits set (popcount == 12, i.e. 0xFFF).
 */
public fun isFullyDiscovered(bitmap: Int): Boolean = dotPopcount(bitmap) == 12

/**
 * Returns `true` when the page-7 chamber should be present in the pager.
 *
 * Page 7 is present only when [xxviiiUnlocked] is `true`
 * (`sanctumUnlocked && firstAuguryFired`) — in EVERY build variant. The genuine
 * unlock requisites are the sole gate; there is no debug bypass.
 */
public fun isReachingHandPagePresent(xxviiiUnlocked: Boolean): Boolean = xxviiiUnlocked

/**
 * Returns the fractional (xFrac, yFrac) offsets in [-0.5, 0.5] relative to the sigil
 * bounding-box centre for the clock-face position at [bitIndex].
 *
 * Bit 0 = 12 o'clock (top centre); bit 1 = 1 o'clock; … bit 11 = 11 o'clock.
 * Angles increase clockwise from the top. Returns Pair(xFraction, yFraction) where
 * positive x is right and positive y is down (screen convention).
 */
internal fun clockFaceOffset(bitIndex: Int): Pair<Float, Float> {
    val angleDeg = bitIndex * 30.0  // 0° at top, 30° per step clockwise
    val angleRad = Math.toRadians(angleDeg)
    // sin gives the x-component of a unit vector measured clockwise from the top.
    // -cos gives the y-component in screen space (positive y = downward).
    val x = sin(angleRad).toFloat() * 0.5f
    val y = (-cos(angleRad)).toFloat() * 0.5f
    return Pair(x, y)
}

/**
 * The Threshold Page.
 *
 * The seventh hidden Sanctum chapter. MatteBlack substrate. Four visual states:
 *
 * - **Pre-discovery** (popcount == 0): one centered faint-italic line at low-vertical
 *   position: *"the chamber is eerily still."* — lowercase, trailing period inside the italic
 *   span. No header, no chrome, no breadcrumb.
 *
 * - **Partial** (0 < popcount < 12): same line + the Vox sigil
 *   (`R.drawable.splash_logo_black`, JPG, gold-on-matte-black, square-aspect)
 *   centered, `Modifier.alpha(popcount / 12f)`. The JPG's black background blends
 *   to identity against MatteBlack; only the gold pixels fade visibly. No
 *   transparent-PNG variant required. Twelve invisible touch zones at clock-face
 *   positions on the sigil bounding box (bit 0 = 12 o'clock, clockwise). Fresh bit
 *   (0→1): short haptic tick (`CONTEXT_CLICK`) + opacity step + immediate DataStore
 *   persist via [onDotFound]. Re-touching a set bit is a no-op (no haptic).
 *
 * - **Armed** (popcount == 12 && !reliquariumUnlocked): sigil at 100% opacity. The
 *   tap-join gate is active — see §Tap-join gate below.
 *
 * - **Unlocked** ([reliquariumUnlocked] == true): the sigil dissolves out and the
 *   Memoriae Sacrae surface fades in.
 *
 * ## Tap-join gate (armed state)
 *
 * The gate is a discrete tap-to-join sequence, not a continuous circular trace gesture:
 * a drag/trace gate conflicts with the
 * [androidx.compose.foundation.pager.HorizontalPager] swipe — a full-screen
 * `awaitEachGesture` layer consumes the drag and prevents page swiping. The tap-join
 * approach uses the existing 12 clock-face touch zones and requires no continuous contact.
 *
 * The gate is satisfied by tapping all 12 dots in an unbroken rotationally-adjacent
 * sequence (any starting dot, either direction, CW or CCW). Rules:
 * - Any tap at any dot starts or restarts the chain.
 * - Direction is locked on the second tap (the adjacency sign: +1 → CW, -1 → CCW).
 * - Each subsequent tap must be `(last + dir) % 12`. A wrong tap (non-adjacent or
 *   against the locked direction) restarts the chain from that dot.
 * - No timer, no continuous-contact requirement. Pure discrete taps.
 *
 * On valid APPEND: short haptic tick (`CONTEXT_CLICK`).
 * On START_OVER (wrong tap): brief desaturation flash + chain reset to the tapped dot.
 * On COMPLETE (all 12 joined): [onSealJoined] is invoked → caller writes the sentinel.
 *
 * The tap-join validator ([advanceJoinSequence], [isAdjacent], [JoinDirection],
 * [JoinStepResult]) lives in [SealJoinSequence.kt] — pure functions, no Android/Compose
 * types, fully unit-tested.
 *
 * **Page presence** is governed solely by [isReachingHandPagePresent] —
 * `xxviiiUnlocked` in every build variant (there is no debug visibility bypass).
 * The DEBUG re-arm affordance below (which only
 * re-locks an ALREADY-unlocked chamber for re-testing) is the sole remaining
 * debug-gated element on this page.
 *
 * @param dotsFoundBitmap 12-bit Int; bit i set ⟺ dot i has been found (persistent).
 * @param reliquariumUnlocked `true` when the join sentinel exists in `sanctum_events`.
 *   Derived from [com.voxmachinaaudio.player.data.db.sanctum.SanctumEventDao.reliquariumUnlockedFlow].
 *   When `true` the tap-join gate is gone and the page shows the Memoriae Sacrae surface.
 * @param onDotFound suspend callback to persist a newly-found dot; receives
 *   [bitIndex] 0..11. Called only for fresh bits (0→1 transitions); repeat touches
 *   are suppressed before calling this.
 * @param onSealJoined suspend callback invoked on join-gate success. Caller is
 *   responsible for writing the sentinel (e.g. [com.voxmachinaaudio.player.data.sanctum.SanctumWriter.recordReliquariumTraced]).
 *   Name reflects the tap-to-join mechanic; the DB-layer
 *   sentinel retains the name `reliquarium_traced` for schema stability.
 * @param modifier standard Compose modifier; caller provides [Modifier.fillMaxSize].
 */
@Composable
internal fun ChapterThresholdPage(
    dotsFoundBitmap: Int,
    reliquariumUnlocked: Boolean,
    onDotFound: suspend (bitIndex: Int) -> Unit,
    onSealJoined: suspend () -> Unit,
    modifier: Modifier = Modifier,
    /**
     * **DEBUG-ONLY** callback invoked when the user long-presses a DEBUG-only element in
     * the unlocked state to re-arm the join puzzle. In release (`BuildConfig.DEBUG == false`)
     * this entire long-press gesture is not composed and this parameter is never called.
     * The default `{}` keeps call sites that do not need re-arm support (tests, previews)
     * safe without any change.
     */
    onDebugRearm: suspend () -> Unit = {},
    /**
     * Pre-resolved state for the Memoriae Sacrae first-witnesses chamber.
     * Passed through to [MemoriaeSacraeSurface] when [reliquariumUnlocked] is true.
     * Defaults to [MemoriaeSacraeState.Loading] so tests/previews that do not supply
     * real data compile without change.
     */
    memoriaeSacrae: MemoriaeSacraeState = MemoriaeSacraeState.Loading,
) {
    val voxDims = LocalVoxDimensions.current
    val dims = voxDims.reachingHandDimensions
    val scope = rememberCoroutineScope()
    val view = LocalView.current

    val popcount = dotPopcount(dotsFoundBitmap)
    val sigilAlpha = sigilAlphaForBitmap(dotsFoundBitmap)

    // Join-failure desaturation: brief dim on a wrong tap, then returns to 1f.
    // Reused from the prior trace-failure mechanism (same animateFloatAsState pattern).
    // `joinFailed` is a one-shot mutable bool the tap handler sets; `desaturationAlpha`
    // drives the alpha animation during the failure flash.
    var joinFailed by remember { mutableStateOf(false) }
    val desaturationAlpha by animateFloatAsState(
        targetValue = if (joinFailed) 0.25f else 1f,
        animationSpec = tween(durationMillis = if (joinFailed) 120 else 600),
        finishedListener = {
            // Fires at each animation completion.
            // When the fade-DOWN to 0.25f finishes, joinFailed is still true
            // → reset it to false, which retargets the animation to 1f (the
            // fade-back). At fade-back completion nothing runs (joinFailed is
            // already false).
            if (joinFailed) joinFailed = false
        },
        label = "join_failure_desaturation",
    )

    // Tap-join sequence state — hoisted UNCONDITIONALLY here so remember slots are
    // allocated at a stable position in the composition table regardless of armed
    // state. Values are only read/written by the armed-state tap handler; they are
    // inert in non-armed states. This satisfies the Compose Rules prohibition on
    // `remember` inside a conditional.
    var joinSequence by remember { mutableStateOf(JoinSequenceState()) }

    // Monotonic nonce that changes on every tap (APPEND, START_OVER, COMPLETE).
    // Used as the `remember` key for the trace-in Animatable in [JoinProgressGlow]
    // so a NEW Animatable starting at 0f is created synchronously on the same
    // recomposition that adds the new chain segment — eliminating the one-frame
    // stale-1f flash the prior `LaunchedEffect(chain.size)` approach caused.
    //
    // `chain.size` alone is insufficient as a key: two consecutive wrong taps
    // on the same dot produce size-1→size-1 and the key does not change, so the
    // second wrong-tap node would not fade in fresh. The nonce is immune to that.
    var joinNonce by remember { mutableStateOf(0) }

    // Dissolve progress for the unlock transition — hoisted UNCONDITIONALLY
    // (Compose forbids `remember` inside the `if (reliquariumUnlocked)` branch; the
    // slot must exist at a stable position regardless of unlock state). It is read/
    // driven only inside that branch. Surviving the lock→unlock toggle is intentional:
    // a DEBUG re-arm (unlock→lock→unlock) re-plays the dissolve via the branch's
    // LaunchedEffect, which snaps it back to 0 before animating.
    val dissolveProgress = remember { Animatable(0f) }

    // Drive the dissolve UNCONDITIONALLY (effect, not state — Compose-legal here).
    // Keyed on reliquariumUnlocked:
    //   - unlocked  → snap to 0 then animate 0→1 (the dissolve plays).
    //   - locked    → snap back to 0 so a DEBUG re-arm cycle re-enters the unlocked
    //                 branch at 0. The reset MUST happen on the re-LOCK transition,
    //                 not after re-entry: the Animatable survives the toggle at value
    //                 1f, and resetting only inside the unlocked branch lets the first
    //                 composed frame paint the fully-resolved chamber for one frame
    //                 before snapTo runs.
    LaunchedEffect(reliquariumUnlocked) {
        if (reliquariumUnlocked) {
            dissolveProgress.snapTo(0f)
            dissolveProgress.animateTo(
                targetValue   = 1f,
                animationSpec = tween(durationMillis = 1_800, easing = FastOutSlowInEasing),
            )
        } else {
            dissolveProgress.snapTo(0f)
        }
    }

    // When reliquariumUnlocked is true, the tap-join gate is gone and the
    // Memoriae Sacrae surface is shown. The sigil dissolves out (1→0) while
    // the surface fades in (0→1) over ~1.8s with ease-out cadence.
    //
    // The dissolve is driven by a single Animatable(0f) launched once via
    // LaunchedEffect(Unit). `t` progresses 0→1; sigil alpha = (1-t), surface
    // alpha = t (with a slight lead so the surface begins to emerge as the sigil
    // passes ~30%). The duration is NOT screen-class bucketed (same on all devices).
    //
    // DEBUG re-arm: a low-alpha DEBUG-only Text at the bottom carries the long-press
    // gesture so onDebugRearm() is still reachable after unlock. BuildConfig.DEBUG
    // is a compile-time constant — this entire affordance is stripped by R8 in release.
    if (reliquariumUnlocked) {
        // Dissolve progress: 0f = sigil fully visible, 1f = surface fully visible.
        // `dissolveProgress` is hoisted + driven by the unconditional LaunchedEffect
        // above, which guarantees a 0 value on (re-)entry — so the first frame here
        // never reads a stale 1f. Read-only at this site.
        val t = dissolveProgress.value
        // Sigil fades out: 1→0 across the full transition.
        val sigilFadeAlpha = (1f - t).coerceIn(0f, 1f)
        // Surface fades in: starts rising once t > 0.3 so the chamber's first warmth
        // IS the sigil's last glow. Remapped: 0 at t=0.3, 1 at t=1.0.
        val surfaceFadeAlpha = ((t - 0.3f) / 0.7f).coerceIn(0f, 1f)

        Box(
            modifier = modifier
                .fillMaxSize()
                .background(MatteBlack),
            contentAlignment = Alignment.Center,
        ) {
            // Memoriae Sacrae surface — fades in as the sigil dissolves.
            // Positioned behind the sigil in Z so the sigil paints over it during
            // the early transition frames (sigil still visible while surface rises).
            MemoriaeSacraeSurface(
                state    = memoriaeSacrae,
                modifier = Modifier
                    .fillMaxSize()
                    .alpha(surfaceFadeAlpha),
            )

            // Sigil — dissolves out while the surface fades in. Once fully dissolved
            // (alpha 0) the node is dropped entirely so it cannot sit over the
            // scrollable surface and intercept touch.
            if (sigilFadeAlpha > 0f) {
                Image(
                    painter           = painterResource(id = R.drawable.splash_logo_black),
                    contentDescription = null,
                    modifier = Modifier
                        .size(dims.sigilSize)
                        .alpha(sigilFadeAlpha),
                )
            }

            // Low-alpha Text at the bottom carries the long-press for re-arm.
            // BuildConfig.DEBUG is a compile-time constant; R8 strips this in release.
            // The ONLY call path to debugDeleteReliquariumSentinel leads through this guard.
            if (com.voxmachinaaudio.player.BuildConfig.DEBUG) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .alpha(0.30f),
                    contentAlignment = Alignment.BottomCenter,
                ) {
                    Text(
                        text  = "debug: long-press to re-arm",
                        color = DimWhite,
                        style = MaterialTheme.typography.labelSmall,
                        textAlign = TextAlign.Center,
                        modifier = Modifier
                            .padding(bottom = voxDims.spacerMd)
                            .pointerInput(Unit) {
                                detectTapGestures(
                                    onLongPress = {
                                        scope.launch { onDebugRearm() }
                                    },
                                )
                            },
                    )
                }
            }
        }
        return
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(MatteBlack),
        contentAlignment = Alignment.Center,
    ) {
        // ── Sigil clamp: effectiveSigil = min(sigilSize, maxWidth - touchZoneSize) ────
        // On Large-class phones (e.g. 430dp wide, raw sigilSize = 440dp) the cardinal
        // touch zones would land partially off-screen. The clamp satisfies:
        //   effectiveSigil/2 + touchZoneSize/2 ≤ maxWidth/2
        // so every zone edge remains within the composable's available width.
        // The clamp fires on ANY device narrow for its class — not Large alone:
        // it engages wherever maxWidth < sigilSize + touchZoneSize (so narrow Compact
        // < ~336dp and narrow Regular < ~424dp clamp too, which is correct corrective
        // behavior, not drift). On devices wide enough for the raw sigil, min() selects
        // sigilSize unchanged. touchZoneSize is always dims.touchZoneSize (48dp+ floor
        // preserved). Both the Image and clockFaceOffset placements use effectiveSigil
        // so the zones track the clamped sigil, not the raw spec.
        BoxWithConstraints(
            modifier = Modifier,
            contentAlignment = Alignment.Center,
        ) {
            val effectiveSigil = minOf(dims.sigilSize, maxWidth - dims.touchZoneSize)

            // WARNING — do NOT add `Modifier.clipToBounds()` / `clip(...)` at or above
            // this Box. The twelve cardinal touch zones are placed via `Modifier.offset(...)`
            // and extend beyond this Box's bounds at the 3/6/9/12 o'clock positions.
            // Clipping here (or at any ancestor) will silently sever those zones — taps
            // at the cardinal positions stop registering with no compile-time warning.
            Box(
                modifier = Modifier.size(effectiveSigil),
                contentAlignment = Alignment.Center,
            ) {
                // Vox sigil image — gold-on-matte-black JPG.
                // Compose-level alpha: black background blends to identity against
                // MatteBlack substrate; only the gold sigil pixels fade visibly.
                // In the armed state (popcount == 12), sigilAlpha == 1f; on a failed
                // join we additionally apply desaturationAlpha to dim briefly.
                val combinedAlpha = if (isFullyDiscovered(dotsFoundBitmap)) {
                    sigilAlpha * desaturationAlpha
                } else {
                    sigilAlpha
                }
                Image(
                    painter = painterResource(id = R.drawable.splash_logo_black),
                    contentDescription = null,  // decorative sigil — no actionable affordance
                    modifier = Modifier
                        .fillMaxSize()
                        .alpha(combinedAlpha),
                )

                // ── Progressive gold glow — armed state only ──────────────────────
                // Drawn when the tap-join gate is active (fully discovered, not yet
                // unlocked). Lights up in gold as the user taps dots in sequence.
                // Chain nodes glow at clock positions; connecting arcs sweep along
                // the ring between consecutive chain members.
                if (isFullyDiscovered(dotsFoundBitmap)) {
                    JoinProgressGlow(
                        joinSequence = joinSequence,
                        joinNonce = joinNonce,
                        modifier = Modifier.fillMaxSize(),
                    )
                }

                // ── Twelve invisible tap zones — dual-mode routing ────────────────
                // Each zone responds to a tap. The routing by state:
                //
                //   · !isFullyDiscovered(dotsFoundBitmap):
                //       discovery path — onDotFound(i) for fresh bits only.
                //       Re-touching a set bit is a no-op (isDotFresh guard).
                //
                //   · isFullyDiscovered(dotsFoundBitmap) && !reliquariumUnlocked:
                //       join path — feed the tap-join state machine with i.
                //       Returns APPEND (haptic tick), START_OVER (desaturation flash
                //       + chain reset), or COMPLETE (invoke onSealJoined).
                //
                // The reliquariumUnlocked early-return above ensures the join path is
                // only reachable when !reliquariumUnlocked. All 12 zones are always
                // rendered so their positions are stable across the layout tree;
                // the mode branch is purely in the tap handler.
                //
                // No drag/continuous-pointer-input on this page:
                // the HorizontalPager owns swipe events; only detectTapGestures is used here.
                for (bitIndex in 0..11) {
                    val (xFrac, yFrac) = clockFaceOffset(bitIndex)
                    // Dp.times(Float) is defined; Float.times(Dp) is not.
                    val xOffset = effectiveSigil * xFrac
                    val yOffset = effectiveSigil * yFrac
                    Box(
                        modifier = Modifier
                            .size(dims.touchZoneSize)
                            .offset(x = xOffset, y = yOffset)
                            .alpha(0f)
                            // `joinSequence` is intentionally NOT a pointerInput key — it is
                            // MutableState-backed and read fresh on each tap; adding it as a
                            // key would needlessly restart the gesture detector on every join step.
                            .pointerInput(bitIndex, dotsFoundBitmap, reliquariumUnlocked) {
                                detectTapGestures {
                                    if (!isFullyDiscovered(dotsFoundBitmap)) {
                                        if (isDotFresh(dotsFoundBitmap, bitIndex)) {
                                            view.performHapticFeedback(
                                                HapticFeedbackConstants.CONTEXT_CLICK,
                                            )
                                            scope.launch { onDotFound(bitIndex) }
                                        }
                                        // Re-touch of a set bit: no-op (no haptic, no action)
                                    } else {
                                        val (result, newSequence) =
                                            advanceJoinSequence(joinSequence, bitIndex)
                                        joinSequence = newSequence
                                        // Increment nonce on every tap so JoinProgressGlow
                                        // creates a fresh Animatable(0f) synchronously —
                                        // kills the stale-1f flash on the first frame.
                                        joinNonce++
                                        when (result) {
                                            JoinStepResult.APPEND -> {
                                                // Valid next dot — short haptic tick.
                                                view.performHapticFeedback(
                                                    HapticFeedbackConstants.CONTEXT_CLICK,
                                                )
                                            }
                                            JoinStepResult.START_OVER -> {
                                                // Wrong tap — brief desaturation flash.
                                                // Chain already reset to [bitIndex] by advanceJoinSequence.
                                                joinFailed = true
                                            }
                                            JoinStepResult.COMPLETE -> {
                                                // All 12 dots joined — fire the success haptic
                                                // immediately (at the tap), then let the closing
                                                // arc trace in (~230ms) before the seal takes.
                                                //
                                                // The chain is deliberately NOT reset on COMPLETE:
                                                // resetting it to empty would hand
                                                // JoinProgressGlow an empty chain on the
                                                // very recomposition that adds the 12th arc, so the
                                                // closing arc would never render. Keeping the full
                                                // 12-element chain is safe: once `reliquariumUnlocked`
                                                // becomes true the whole join UI early-returns to the
                                                // unlocked surface, so a lingering chain is never
                                                // re-rendered or re-completed. A 13th tap on a
                                                // 12-element chain returns APPEND, not COMPLETE.
                                                // Stronger success haptic: CONFIRM (API 30+) provides
                                                // a distinct physical seal-closed sensation. Falls back
                                                // to LONG_PRESS on API 29 (minSdk). Guard mirrors the
                                                // API-level branch idiom in this codebase. Fires at
                                                // tap time (not delayed) so the physical feel is
                                                // synchronous with the user's finger.
                                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                                    @Suppress("NewApi")
                                                    view.performHapticFeedback(
                                                        HapticFeedbackConstants.CONFIRM,
                                                    )
                                                } else {
                                                    view.performHapticFeedback(
                                                        HapticFeedbackConstants.LONG_PRESS,
                                                    )
                                                }
                                                // Allow the closing arc to trace in fully before
                                                // firing the unlock. 230ms matches the trace
                                                // duration in JoinProgressGlow (FastOutSlowInEasing).
                                                // onSealJoined fires exactly once — the COMPLETE
                                                // branch can only be reached once per 12-tap cycle
                                                // (advanceJoinSequence never returns COMPLETE for a
                                                // chain already at length 12 on a subsequent tap).
                                                scope.launch {
                                                    delay(230L)
                                                    onSealJoined()
                                                }
                                            }
                                        }
                                    }
                                }
                            },
                    )
                }
            }
        }

        // Rendered at ALL discovery states (popcount 0, partial, full).
        // Fades slightly once the sigil begins to appear.
        //
        // VERBATIM copy:
        //   "the chamber is eerily still."
        // Lowercase. Trailing period. Single line. No subtitle, no header, no chrome.
        Box(
            modifier = Modifier
                .fillMaxSize()
                .alpha(if (popcount == 0) 0.35f else 0.18f),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Text(
                // VERBATIM — Appendix B. Do NOT edit, paraphrase, or re-case.
                text = "the chamber is eerily still.",
                color = DimWhite,
                style = MaterialTheme.typography.bodyMedium.copy(
                    fontStyle = FontStyle.Italic,
                    textAlign = TextAlign.Center,
                ),
                modifier = Modifier.padding(bottom = voxDims.spacerLg + voxDims.spacerMd),
            )
        }
    }
}

/**
 * Draws the progressive gold glow overlay for the tap-join gate in the armed state.
 *
 * As the user taps dots around the ring, each joined dot glows as a soft gold node
 * and the arc between consecutive chain members is drawn sweeping along the ring.
 * The glow reads as the seal being inscribed — ceremonial, surface-register — not a
 * UI progress bar. A wrong tap collapses the path to a single node (the chain resets
 * to `[j]` inside [advanceJoinSequence]), which, combined with the desaturation flash,
 * signals a break in the sequence.
 *
 * ## Geometry (all from [effectiveSigil] via [Modifier.fillMaxSize])
 *
 * The composable is sized to the clamped sigil box. Center is at `(size/2, size/2)`.
 * Ring radius = `size.width / 2`. Clock-face dot positions use [clockFaceOffset] which
 * maps bit index → (xFrac, yFrac) in [-0.5, 0.5] relative to box center.
 *
 * ## Arc math
 *
 * [arcForStep] converts a (fromIndex, direction) step into Canvas
 * `(startAngleDeg, sweepAngleDeg)` for [drawArc]. See [arcForStep] KDoc for the
 * full clock→Canvas angle derivation. The newest arc draws `fullSweep * progress` —
 * animating a fraction of the sweep as the stroke traces in.
 *
 * ## Glow technique
 *
 * Three layered strokes per arc (wide+dim → medium+mid → narrow+bright) simulate a
 * soft glow without a GPU blur pass. Node dots use a similar triple-circle approach.
 * Stroke widths and node radii are density-scaled from small fixed dp values.
 *
 * **Cool core:** The bright narrow CORE layer uses [WarmWhiteAccent] (pale warm cream)
 * rather than [Auramite] (aged gold), giving the hot center a white-gold read instead
 * of an orange-saturated one. The BODY and HALO layers remain [Auramite], so the overall
 * glow tone is auramite-gold — the pale core prevents warm-gold stacking from
 * pushing the combined read into orange/amber territory.
 *
 * **Trace-in animation — synchronous 0-start:**
 * `traceProgress` is backed by `remember(joinNonce) { Animatable(0f) }`. Because the
 * key changes on every tap, Compose creates a BRAND-NEW Animatable whose initial value
 * is already 0f on the same recomposition that adds the new chain segment — there is no
 * stale-1f frame. A `LaunchedEffect(joinNonce)` then animates it to 1f over ~230ms.
 * A `remember { Animatable(1f) }` + `LaunchedEffect(chain.size)` pattern would cause a
 * one-frame full-arc flash because the LaunchedEffect
 * side-effect fires AFTER the first frame renders (the Animatable would still be settled at
 * 1f). The NEWEST arc sweeps `fullSweep * traceProgress` and fades with the same
 * progress. The newest node also fades in with `traceProgress`. All prior arcs and
 * nodes render at full opacity (already inscribed). Duration 230ms,
 * [FastOutSlowInEasing]. On START_OVER the nonce also changes → fresh fade-in of the
 * single reset node.
 *
 * @param joinSequence The current [JoinSequenceState] — chain and direction are read.
 * @param joinNonce    Monotonic counter incremented by the caller on every tap. Used as
 *   the `remember` key for the trace-in [Animatable] so a new 0f instance is created
 *   synchronously on the recomposition that adds the new segment, eliminating the
 *   stale-1f flash. Must be incremented for APPEND, START_OVER, and COMPLETE taps.
 * @param modifier     Must be sized to the sigil box (caller passes [Modifier.fillMaxSize]).
 */
@Composable
private fun JoinProgressGlow(
    joinSequence: JoinSequenceState,
    joinNonce: Int,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current

    // Stroke widths in px — density-scaled from modest dp values.
    // Three layers simulate a soft glow (outer halo → mid body → bright core).
    val strokeHaloPx = with(density) { 6.dp.toPx() }
    val strokeBodyPx = with(density) { 3.dp.toPx() }
    val strokeCorePx = with(density) { 1.5.dp.toPx() }

    // Node dot radii in px — same layered approach.
    val nodeHaloRPx = with(density) { 7.dp.toPx() }
    val nodeBodyRPx = with(density) { 4.dp.toPx() }
    val nodeCoreRPx = with(density) { 2.dp.toPx() }

    // Alpha layers: outer halo is dim, body mid, core bright.
    // Cool-core tuning: CORE uses WarmWhiteAccent (white-gold)
    // so the bright center reads as a pale hot point rather than a warm-saturated amber.
    // BODY + HALO stay Auramite so the overall glow vocabulary remains auramite-gold.
    val alphaHalo = 0.18f
    val alphaBody = 0.50f
    val alphaCore = 0.90f

    // The first chain node glows at alphaCore (same as others — the origin is distinguished
    // by being painted first in the draw order, which is sufficient).
    val chain = joinSequence.chain
    val direction = joinSequence.direction

    // ── Trace-in animation — synchronous 0-start ────────
    // Key: `joinNonce` (not chain.size). Every tap increments the nonce, so Compose
    // discards the prior Animatable and allocates a BRAND-NEW one starting at 0f on the
    // same recomposition frame that renders the new chain segment — the newest arc/node
    // is guaranteed to be at 0 on its first frame, with no stale-1f flash.
    //
    // Why not `chain.size`? Two consecutive wrong taps on the same dot produce
    // size-1→size-1; the key would not change and the second wrong-tap node would skip
    // its fade-in. The nonce is immune to that.
    //
    // Why not `remember { Animatable(1f) }` + snapTo(0f) in a LaunchedEffect? The
    // LaunchedEffect side-effect fires AFTER the first frame; the Animatable renders at
    // its settled 1f value for that frame → full-arc flash before the snap.
    //
    // The LaunchedEffect(joinNonce) below animates the new 0f-start Animatable to 1f.
    // All prior arcs/nodes read from a fully-settled (1f) Animatable (they do not use
    // `traceProgress` — see the draw loop below). Only the newest element reads it.
    //
    // Duration 230ms, FastOutSlowInEasing: quick-start ease-out "drawn" feel.
    val traceAnimatable = remember(joinNonce) { Animatable(0f) }
    LaunchedEffect(joinNonce) {
        traceAnimatable.animateTo(
            targetValue = 1f,
            animationSpec = tween(durationMillis = 230, easing = FastOutSlowInEasing),
        )
    }
    val traceProgress = traceAnimatable.value

    Box(
        modifier = modifier.drawBehind {
            val cx = size.width / 2f
            val cy = size.height / 2f

            // alphaMultiplier is applied to all three layers (for newest-node fade-in).
            fun drawGlowNode(bitIndex: Int, alphaMultiplier: Float = 1f) {
                val (xFrac, yFrac) = clockFaceOffset(bitIndex)
                val nx = cx + size.width * xFrac
                val ny = cy + size.height * yFrac
                val center = Offset(nx, ny)

                // Halo — Auramite, dim
                drawCircle(
                    color = Auramite.copy(alpha = alphaHalo * alphaMultiplier),
                    radius = nodeHaloRPx,
                    center = center,
                )
                // Body — Auramite, mid
                drawCircle(
                    color = Auramite.copy(alpha = alphaBody * alphaMultiplier),
                    radius = nodeBodyRPx,
                    center = center,
                )
                // Core — WarmWhiteAccent (pale warm cream): white-gold hot center so the
                // inscribed ring reads as auramite-gold, not orange/amber.
                drawCircle(
                    color = WarmWhiteAccent.copy(alpha = alphaCore * alphaMultiplier),
                    radius = nodeCoreRPx,
                    center = center,
                )
            }

            // sweepFraction: 1f for a fully inscribed (prior) arc; traceProgress for
            // the newest arc. alphaMultiplier: 1f for prior arcs; traceProgress for fade-in.
            fun drawGlowArc(
                fromIndex: Int,
                toIndex: Int,
                dir: JoinDirection,
                sweepFraction: Float = 1f,
                alphaMultiplier: Float = 1f,
            ) {
                val arcParams = arcForStep(fromIndex, dir) ?: return
                val (startAngle, sweepAngleFull) = arcParams
                val sweepAngle = sweepAngleFull * sweepFraction

                // Arc bounding box: a square inscribed at the ring radius, centered.
                val diameter = size.width
                val topLeft = Offset(0f, 0f)
                val arcSize = Size(diameter, diameter)

                // Halo stroke — Auramite, dim
                drawArc(
                    color = Auramite.copy(alpha = alphaHalo * alphaMultiplier),
                    startAngle = startAngle,
                    sweepAngle = sweepAngle,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = Stroke(width = strokeHaloPx, cap = StrokeCap.Round),
                )
                // Body stroke — Auramite, mid
                drawArc(
                    color = Auramite.copy(alpha = alphaBody * alphaMultiplier),
                    startAngle = startAngle,
                    sweepAngle = sweepAngle,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = Stroke(width = strokeBodyPx, cap = StrokeCap.Round),
                )
                // Core stroke — WarmWhiteAccent (white-gold hot center, not orange)
                drawArc(
                    color = WarmWhiteAccent.copy(alpha = alphaCore * alphaMultiplier),
                    startAngle = startAngle,
                    sweepAngle = sweepAngle,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = Stroke(width = strokeCorePx, cap = StrokeCap.Round),
                )
            }

            // Direction must be locked (CW or CCW) before arcs are drawn.
            // The chain always has at most one member before direction is locked, so
            // the arc loop naturally produces zero arcs in the UNKNOWN state.
            //
            // Trace-in: all arcs except the NEWEST draw at
            // full sweep + full alpha (already inscribed). The newest arc (chain[size-2]
            // → chain[size-1]) traces from the prior node to the new node by drawing
            // `fullSweep * traceProgress`, with alpha also scaled by traceProgress.
            if (chain.size >= 2 && direction != JoinDirection.UNKNOWN) {
                val newestArcIndex = chain.size - 2  // index of the arc's fromIndex
                for (i in 0 until chain.size - 1) {
                    if (i == newestArcIndex) {
                        // Newest segment: trace in (partial sweep + fade)
                        drawGlowArc(
                            fromIndex = chain[i],
                            toIndex = chain[i + 1],
                            dir = direction,
                            sweepFraction = traceProgress,
                            alphaMultiplier = traceProgress,
                        )
                    } else {
                        // Prior segments: fully inscribed
                        drawGlowArc(
                            fromIndex = chain[i],
                            toIndex = chain[i + 1],
                            dir = direction,
                        )
                    }
                }
            }

            // The newest node (chain.last()) fades in with traceProgress.
            // All prior nodes (including chain[0]) render at full alpha.
            // On a single-node chain (first tap or after START_OVER) the sole node
            // fades in with traceProgress — the "first tap" entry affordance.
            val newestNodeIndex = chain.size - 1
            for ((i, dotIndex) in chain.withIndex()) {
                val alphaMultiplier = if (i == newestNodeIndex) traceProgress else 1f
                drawGlowNode(dotIndex, alphaMultiplier)
            }
        },
    )
}
