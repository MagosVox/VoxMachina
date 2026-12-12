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

package com.voxmachinaaudio.player.ui.components

import androidx.compose.animation.core.withInfiniteAnimationFrameNanos
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PointMode
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.voxmachinaaudio.player.audio.diagnostics.PlaybackDiagnostics
import com.voxmachinaaudio.player.audio.diagnostics.RenderTruth
import com.voxmachinaaudio.player.audio.diagnostics.DsdTransportMode
import com.voxmachinaaudio.player.audio.diagnostics.EqStatus
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.ui.theme.AuramiteDim
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.GraphiteMetal
import com.voxmachinaaudio.player.ui.theme.KindledApex
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxScreenClass
import com.voxmachinaaudio.player.ui.util.rememberReduceMotion
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import com.voxmachinaaudio.player.ui.util.formatDb
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

//  The Witnessed Consignment (Reel M: WIDE / SOURCE_MATCHING)
//
//  An animated, truth-driven witness of the Engine's PCM word-packing. The cog
//  drives a schematic assembly line: source bits decode and ride an upper belt,
//  lift and fall through the float→quantize transform, and seat into the output
//  container on a lower belt before being sent to the wire.
//
//  TRUTH CONTRACT: every label, cell count, and which stage-cards
//  appear are derived from the session-build PlaybackDiagnostics — never canned. Float
//  is shown as FUZZ (a continuous band), never as more cells (it is not added resolution).
//  Dither is an ADDED shimmer; The Burr is a clean slice. Schematic cadence — one
//  loop is one witness tick, NOT literal throughput.
//
//  The horizontal `TheConsignment` renders Reel M only (PCM transform). The vertical
//  `TheDescent` (below) renders ALL reels: M (transform elevator), B (bit-perfect pipe),
//  D1/D2 (DSD native / DoP pipe), and D3 (DSD-decimated elevator). When the session is not
//  a reel we can witness, both fall back to the bare driver cog + readout (no transform to show).

/** One full schematic cycle of the line, in seconds. Tuned on glass. */
private const val CYCLE_SECONDS = 10.5f
/** The vertical Descent is deliberately slower than the horizontal line — the descent breathes. */
private const val DESCENT_CYCLE_SECONDS = 24f
// Descent phase windows (shared by the canvas AND the overlay labels, so captions track the cargo).
private const val DESC_RIDE_END = 0.18f      // source word rolls out on the feed
private const val DESC_START    = 0.24f      // detaches; the descent proper begins
private const val DESC_END      = 0.90f      // last stop reached; the funnel cascade follows
private const val DESC_TRAVEL_FRAC = 0.35f   // per level: travel (short) then dwell (long)
/** Phase at which the line PAUSES for the resample inspection (within the RESAMP window,
 *  past the float→band transition so the band + grid are fully formed when it freezes). */
private const val RESAMP_DWELL = 0.54f
/** How long the line lingers, frozen, while the magnifying glass inspects the grid. */
private const val DWELL_SECONDS = 2f
/** Ease rate for the gradual decelerate-into / accelerate-out-of the dwell (≈0.4s). */
private const val DWELL_EASE_PER_SEC = 2.5f
/** Cog angular velocity at full speed (deg/sec). */
private const val COG_DEG_PER_SEC = 26f
/** Velocity ease rate (0→1 in ~0.5s) for smooth start/stop. */
private const val ACCEL_PER_SEC = 2f

private const val COG_TEETH = 12

// ── Phase windows (normalized p ∈ [0,1)) — the storyboard beats ─────────────────
// The descent (FLOAT…QUANT) owns a wider share of the loop than the ride/seat/send
// so the transform reads slowly and deliberately — the processing is the message.
private const val RIDE_END    = 0.18f   // source word travels the upper belt
private const val HANG_END    = 0.24f   // hovers; target slots reveal
private const val FLOAT_START = 0.24f
private const val FLOAT_END   = 0.40f
private const val RESAMP_S    = 0.44f   // widened to span the dwell; [0.40,0.44) gap = intentional float-band lead-in
private const val RESAMP_E    = 0.60f
private const val HEAD_S      = 0.60f
private const val HEAD_E      = 0.66f
private const val DSP_S       = 0.66f
private const val DSP_E       = 0.72f
private const val QUANT_S     = 0.72f
private const val QUANT_E     = 0.80f
private const val SEAT_END    = 0.90f   // cells seat into the container
// SEND: [0.90, 1.0) — filled frame rides off to the wire


/** Which choreography the witness draws — selects the reel. */
enum class ReelKind {
    /** WIDE / SOURCE_MATCHING PCM — the full transform line (Reel M). */
    Transform,
    /** BIT_PERFECT PCM — bits pass as witnessed; the transform line lies dead, bridged over (Reel B). */
    Bypass,
    /** DSD native — a raw 1-bit pulse train crossing the bridge untouched (Reel D1). */
    DsdNative,
    /** DSD-over-PCM — that same train, frame-stamped with 05/FA markers on the bridge (Reel D2). */
    DsdDop,
    /** DSD decimated to PCM — the 1-bit torrent hits a decimator level (density collapse), then rides
     *  the normal PCM levels down to package (Reel D3). NOT bit-perfect; it stops at levels. */
    DsdDecimated,
}

/** The bypass family — bit-perfect reels that bridge over a dead transform line (B / D1 / D2). */
private fun ReelKind.isBypass(): Boolean =
    this == ReelKind.Bypass || this == ReelKind.DsdNative || this == ReelKind.DsdDop

/** The elevator family — reels that ride the shaft and stop at levels (M / D3). */
private fun ReelKind.usesElevator(): Boolean =
    this == ReelKind.Transform || this == ReelKind.DsdDecimated

/** "DSD64", "DSD128", … from the raw DSD rate; "DSD" if unknown. (DSD-n = n × 44.1 kHz.) */
private fun dsdLabel(rateHz: Long?): String {
    if (rateHz == null || rateHz <= 0L) return "DSD"
    val mult = (rateHz / 44_100L).toInt()
    return if (mult > 0) "DSD$mult" else "DSD"
}

/**
 * Derived, truth-bearing reel description — read from the session-build diagnostic
 * fields the Pipeline Card is also fed.
 *
 * Agreement with the card is structural AT SESSION BUILD: both surfaces witness the
 * same `PcmRender` truth captured when the session was constructed. The card additionally
 * tracks some live mid-session hot-toggles (EQ master, convolver enable) via ViewModel
 * projections that this reel does not; a mid-session toggle can therefore lag here until
 * the next session rebuild. Not a fabrication — a known session-truth-vs-live-state tier.
 *
 * Null when the session is not a WIDE/SM PCM transform (BP / DSD / lossy-null-depth
 * / no session) — the witness then shows the bare cog, never a fabricated transform.
 */
data class ConsignmentReel(
    val sourceBits: Int,
    val sourceRateHz: Int,
    val outputBits: Int,
    val outputRateHz: Int,
    val resample: Boolean,
    /** EQ (band-processing or gain-staging) is instantiated and owns the headroom floor. */
    val eqOwnsHeadroom: Boolean,
    /** HeadroomApplier applied a real (non-zero) headroom step — EQ is NOT the owner. (holds because SessionFactory sets headroomDb=null whenever EQ owns the gain; not independently enforced here). */
    val headroomApplied: Boolean,
    /** A non-EQ signal processor (convolver / crossfeed / auditory comp) is in the chain. */
    val otherDsp: Boolean,
    val headroomDb: Float?,
    /** true = Honed (TPDF shimmer); false = The Burr (round without dither). */
    val dither: Boolean,
    /** output depth < source depth — low bits sheared off. */
    val shear: Boolean,
    /** output depth > source depth — spare slots are dim zero-pad. */
    val pad: Boolean,
    /** Which choreography to draw (Transform = the full line; Bypass = BIT_PERFECT, bridged). */
    val kind: ReelKind = ReelKind.Transform,
    /** Raw DSD bit rate (Hz) for the DSD reels — null for PCM. Labels the train; not a speed input. */
    val dsdRateHz: Long? = null,
    /** DSD-decimated two-stage path only: the decimator's intermediate rate (Iron Furnace inserted
     *  between decimator and DAC). Null = one-stage decimation (decimator output == DAC rate). */
    val dsdIntermediateRateHz: Int? = null,
    /**
     * The session's clamp count at derivation (G-CLIP / I13b, `PlaybackDiagnostics.clipCounts.total`): a
     * confession carried onto the line's existing cards as a suffix, never a stage of its own and never a tier.
     * Zero draws nothing. Like the rest of the reel, a session-build reading.
     */
    val clamped: Long = 0L,
)

/**
 * Pure derivation: the no-contradiction invariant lands here.
 * Reads the `PcmRender` session-build truth; agreement with the card holds at build
 * time (see [ConsignmentReel] for the live-tier caveat).
 *
 * [activePolicy] is the WITNESS: the policy the PLAYING session was built under (`sessionPolicyOf`, the session lock base),
 * never the configured policy. The Bypass reel (BIT_PERFECT) and the Transform gate key on it, so a policy flip with the
 * Annex open mid-track leaves the reel naming the session that is actually sounding. Null (no
 * render) draws the bare cog. The parameter keeps its name for its callers.
 */
fun deriveConsignmentReel(
    diag: PlaybackDiagnostics,
    activePolicy: FidelityPolicy?,
): ConsignmentReel? {
    // DSD → the train reels (D1 native / D2 DoP): a fast 1-bit pulse stream crossing the
    // bridge untouched. transportMode picks the kind; dsdRateHz labels the train. The DSD
    // truth is the DsdRender itself, independent of the PCM policy gating below.
    // A ModulatedDsdRender is a SIBLING of DsdRender and does NOT
    // match this cast, nor the PcmRender cast below: the Consignment draws no reel for it (null)
    // until a modulated reel is designed. Declared fail-closed - it never draws a modulated wire as
    // an untouched native-DSD train.
    (diag.render as? RenderTruth.DsdRender)?.let { dsd ->
        return ConsignmentReel(
            kind = if (dsd.transportMode == DsdTransportMode.DOP) ReelKind.DsdDop else ReelKind.DsdNative,
            sourceBits = 1, sourceRateHz = dsd.outputSampleRateHz,
            outputBits = 1, outputRateHz = dsd.outputSampleRateHz,
            resample = false, eqOwnsHeadroom = false, headroomApplied = false,
            otherDsp = false, headroomDb = null, dither = false, shear = false, pad = false,
            dsdRateHz = dsd.dsdRateHz,
        )
    }

    val render = diag.render as? RenderTruth.PcmRender ?: return null   // (DSD handled above)

    // DSD → PCM decimation (Reel D3): a DSD source played as PCM (the Wide policy, EQ / digital volume / no
    // native support). dsdOutputRateHz is the final PCM rate. A SECOND (resample) stage exists only when the
    // decimator's intermediate rate GENUINELY differs from output (Iron Furnace) — an intermediate
    // equal to output is a one-stage, direct-to-output decimation (collapse it to null). Captured
    // regardless of policy — this is what the engine DID, not what was asked. (NOT bit-perfect.)
    val dsdOut = render.dsdOutputRateHz
    if (dsdOut != null) {
        val eqOwns = diag.eqStatus == EqStatus.ACTIVE || diag.eqStatus == EqStatus.GAIN_STAGING_ONLY
        val intermediate = render.dsdIntermediateRateHz?.takeIf { it != dsdOut }   // null unless a real 2nd stage
        return ConsignmentReel(
            kind = ReelKind.DsdDecimated,
            sourceBits = 1,
            sourceRateHz = diag.source?.sampleRateHz ?: dsdOut,   // the raw DSD rate (labels the torrent)
            outputBits = render.outputBitDepth,
            outputRateHz = dsdOut,
            resample = intermediate != null,                      // two-stage = a final resample after decimation
            eqOwnsHeadroom = eqOwns,
            headroomApplied = (render.headroomDb ?: 0f) != 0f,
            otherDsp = render.convolverActive || render.crossfeedActive || render.auditoryCompActive,
            headroomDb = render.headroomDb,
            dither = render.programDitherApplied,
            shear = false,   // the PCM is freshly decimated at output depth — no source word to shear
            pad = false,     // …and none to zero-pad
            dsdRateHz = (diag.source?.sampleRateHz)?.toLong(),
            dsdIntermediateRateHz = intermediate,
            clamped = diag.clipCounts?.total ?: 0L,
        )
    }

    val srcBits = diag.source?.bitDepth ?: return null   // null for lossy — degrade, don't fabricate
    val srcRate = diag.source?.sampleRateHz ?: render.outputSampleRateHz
    val outBits = render.outputBitDepth
    val outRate = render.outputSampleRateHz

    // BIT_PERFECT PCM → the bypass reel (Reel B): the bits pass as witnessed; the
    // transform line lies dead, bridged over. No float / resample / dither — by
    // definition. Source and output are the same container (drawn matched — that identity
    // IS the bit-perfect proof). DSD-native BP is a DsdRender, filtered out by the cast.
    // Keyed on the witness (the playing session's policy), never the configured one.
    if (activePolicy == FidelityPolicy.BIT_PERFECT) {
        // (Decimation — dsdOutputRateHz != null — is handled above as Reel D3, never reaches here.)
        return ConsignmentReel(
            kind = ReelKind.Bypass,
            sourceBits = srcBits, sourceRateHz = srcRate,
            outputBits = outBits, outputRateHz = outRate,
            resample = false, eqOwnsHeadroom = false, headroomApplied = false,
            otherDsp = false, headroomDb = null,
            dither = false, shear = false, pad = false,
            clamped = diag.clipCounts?.total ?: 0L,
        )
    }

    // WIDE / SOURCE_MATCHING → the full transform line (Reel M).
    if (activePolicy != FidelityPolicy.WIDE && activePolicy != FidelityPolicy.SOURCE_MATCHING) return null
    // (Decimation — dsdOutputRateHz != null — is handled above as Reel D3, never reaches here.)
    // EQ instantiated (active bands OR gain-staging-only) ⇒ the EqProcessor owns the
    // headroom floor; headroomDb is null in that case. HeadroomApplier's real −2 dB
    // step only exists when EQ is NOT the owner.
    val eqOwnsHeadroom = diag.eqStatus == EqStatus.ACTIVE || diag.eqStatus == EqStatus.GAIN_STAGING_ONLY
    val headroomApplied = (render.headroomDb ?: 0f) != 0f
    val otherDsp = render.convolverActive || render.crossfeedActive || render.auditoryCompActive
    return ConsignmentReel(
        kind = ReelKind.Transform,
        sourceBits = srcBits,
        sourceRateHz = srcRate,
        outputBits = outBits,
        outputRateHz = outRate,
        // A resampler is only a real RESAMPLE stage when the rate actually changes. SOURCE_MATCHING
        // can instantiate a resampler that is a no-op at matched rates (44.1→44.1) — drawing a stage
        // for it would witness a transform that never happened. Gate on a genuine rate change.
        resample = diag.resamplerConfig != null && srcRate != outRate,
        eqOwnsHeadroom = eqOwnsHeadroom,
        headroomApplied = headroomApplied,
        otherDsp = otherDsp,
        headroomDb = render.headroomDb,
        dither = render.programDitherApplied,
        shear = outBits < srcBits,
        pad = outBits > srcBits,
        clamped = diag.clipCounts?.total ?: 0L,
    )
}

/**
 * "1,234 CLAMPED" when the session's carrier counted clamps (G-CLIP / I13b), else null. A confession, not a tier.
 * It is drawn on a [ReelLabel] line of its OWN beneath the label it belongs to, never appended to a one-line label
 * (the ellipsis would eat the confession itself).
 */
private fun clampedLine(reel: ConsignmentReel): String? =
    if (reel.clamped > 0L) "%,d CLAMPED".format(java.util.Locale.US, reel.clamped) else null

/** A stage-card: label + the phase window over which it fades in/out; [clamp] is its own line beneath, when set. */
private data class StageCard(val label: String, val startP: Float, val endP: Float, val clamp: String? = null)

/**
 * A friction spark — copied from the Now-Playing cog (TurningSpark in TurningKinematics.kt):
 * position, velocity, gravity-decayed life. Here it is emitted as a random trickle
 * WHILE the cog spins (not on the pause edge as on the player screen).
 * MAINTENANCE DEBT: this is a hand-copy (not extracted); any physics/HDPI fix here must be mirrored in NowPlayingScreen and vice-versa.
 */
private class Spark(
    var x: Float, var y: Float, var vx: Float, var vy: Float,
    var life: Float, val maxLife: Float, val size: Float,
)

/**
 * The Witnessed Consignment reel.
 *
 * @param reel        Derived truth, or null to render the bare driver cog.
 * @param isPlaying   Engine session active and not paused — drives the line.
 * @param positionMs  Playback position (readout).
 * @param durationMs  Track duration (readout); 0 = unknown.
 * @param onPlayPause Dispatches togglePlayPause from the caller.
 */
@Composable
fun TheConsignment(
    reel: ConsignmentReel?,
    isPlaying: Boolean,
    positionMs: Long,
    durationMs: Long,
    onPlayPause: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val voxDims = LocalVoxDimensions.current
    val reduceMotion = rememberReduceMotion()

    // ── Master timeline: phase p + cog angle, advanced only while playing ───────
    val phase = remember { mutableFloatStateOf(0f) }
    val cogAngle = remember { mutableFloatStateOf(0f) }
    val velocity = remember { mutableFloatStateOf(if (isPlaying) 1f else 0f) }
    // Resample inspection: the line FREEZES at RESAMP_DWELL for DWELL_SECONDS while the
    // magnifying glass reveals the sample grid. dwellProgress 0→1 drives the glass;
    // dwellLatched ensures it fires once per loop (reset on wrap).
    val dwellProgress = remember { mutableFloatStateOf(0f) }
    val dwellLatched = remember { mutableStateOf(false) }
    val dwellMotion = remember { mutableFloatStateOf(1f) }   // 1 = full line speed, 0 = frozen
    val reelState by rememberUpdatedState(reel)

    LaunchedEffect(isPlaying, reduceMotion) {
        if (reduceMotion) return@LaunchedEffect
        val target = if (isPlaying) 1f else 0f
        var last = 0L
        while (isPlaying || velocity.floatValue > 0.001f) {
            withInfiniteAnimationFrameNanos { nanos ->
                if (last != 0L) {
                    val dt = (nanos - last) / 1_000_000_000f
                    val v = velocity.floatValue
                    velocity.floatValue = when {
                        v < target -> min(v + ACCEL_PER_SEC * dt, target)
                        v > target -> maxOf(v - ACCEL_PER_SEC * dt, target)
                        else -> v
                    }
                    val eased = velocity.floatValue * velocity.floatValue
                    // Dwell: when resampling and we reach the trigger, the line eases to a stop
                    // (dwellMotion → 0), the glass runs, then it eases back up — gradual both ways.
                    val resampleActive = reelState?.resample == true
                    val atDwell = resampleActive && !dwellLatched.value && phase.floatValue >= RESAMP_DWELL
                    val motionTarget = if (atDwell) 0f else 1f
                    val dm = dwellMotion.floatValue
                    dwellMotion.floatValue = when {
                        dm < motionTarget -> min(dm + DWELL_EASE_PER_SEC * dt, motionTarget)
                        dm > motionTarget -> maxOf(dm - DWELL_EASE_PER_SEC * dt, motionTarget)
                        else -> dm
                    }
                    val motion = dwellMotion.floatValue
                    // Whole-line speed: play/pause ease × dwell freeze × post-resample slowdown.
                    // The bypass has no resample/transform cards to breathe for, so it skips the
                    // slowdown and runs one cadence — the second-conveyor pause matches the first.
                    val postSpeed = if (reelState?.kind == ReelKind.Bypass) 1f else postResampleSpeed(phase.floatValue)
                    val factor = eased * motion * postSpeed
                    val np = (phase.floatValue + dt / CYCLE_SECONDS * factor) % 1f
                    phase.floatValue = np
                    // NOT wrapped at 360: the geared train rotates at non-integer ratios of this
                    // angle, so a 360→0 snap here would jump every wheel (the loop seam).
                    cogAngle.floatValue += dt * COG_DEG_PER_SEC * factor
                    // Advance the glass once the line has (nearly) stopped at the dwell.
                    if (atDwell && motion < 0.12f) {
                        dwellProgress.floatValue = (dwellProgress.floatValue + dt / DWELL_SECONDS * eased).coerceAtMost(1f)
                        if (dwellProgress.floatValue >= 1f) dwellLatched.value = true
                    }
                    // Re-arm once the loop has wrapped past the trigger (back up to speed).
                    if (dwellLatched.value && np < RESAMP_DWELL && motion > 0.95f) {
                        dwellLatched.value = false; dwellProgress.floatValue = 0f
                    }
                }
                last = nanos
            }
        }
        if (!isPlaying) velocity.floatValue = 0f
    }

    // Static stage-card set — built once from the reel; only active stages appear.
    val stageCards: List<StageCard> = remember(reel) {
        when {
            reel == null -> emptyList()
            // BIT_PERFECT bypass: one calm card — the bits pass as witnessed, no transform.
            reel.kind == ReelKind.Bypass -> listOf(
                StageCard("BIT-PERFECT · BITS PASS AS WITNESSED", 0.12f, 0.90f, clampedLine(reel)),
            )
            // DSD native / DoP: text is a dedicated STEADY left/right split (+ DoP blurb) in
            // the overlay below — NOT phase-windowed stage cards (the train is continuous).
            reel.kind == ReelKind.DsdNative || reel.kind == ReelKind.DsdDop -> emptyList()
            else -> buildList {
                // The clamp confession rides the HEADROOM / EQ-owns card; with neither, it rides this one.
                val floatClamp = if (reel.eqOwnsHeadroom || reel.headroomApplied) null else clampedLine(reel)
                add(StageCard("FLOAT32 · PROCESSING DOMAIN", FLOAT_START, FLOAT_END, floatClamp))
                if (reel.resample) {
                    add(StageCard("RESAMPLE · ${khz(reel.sourceRateHz)} → ${khz(reel.outputRateHz)}", RESAMP_S, RESAMP_E))
                }
                // Headroom truth: EQ owns the floor when instantiated; otherwise the
                // HeadroomApplier's real −2 dB step is named for what it is. (Never claim
                // "EQ OWNS HEADROOM" when EQ is not the owner.)
                when {
                    reel.eqOwnsHeadroom -> add(StageCard("DSP · EQ OWNS HEADROOM", HEAD_S, HEAD_E, clampedLine(reel)))
                    reel.headroomApplied -> add(StageCard("HEADROOM · ${fmtDb(reel.headroomDb)}", HEAD_S, HEAD_E, clampedLine(reel)))
                }
                // Non-EQ signal processing is always announced when present — the EQ-owns card (HEAD window) and this DSP card (DSP window) are distinct, non-overlapping slots.
                if (reel.otherDsp) {
                    add(StageCard("DSP · SIGNAL PATH", DSP_S, DSP_E))
                }
                // The float→int conversion. programDitherApplied is AUTHORITATIVE and checked
                // FIRST: any float processing (EQ/gain/resample) leaves fractional samples, so
                // the conversion dithers even into a WIDER container — not only when narrowing.
                // Otherwise: narrowing-without-dither truncates (The Burr); widening is a lossless
                // zero-pad; equal depth is a clean repack (no card).
                when {
                    reel.dither -> add(StageCard("DITHER · TPDF", QUANT_S, QUANT_E))
                    reel.shear -> add(StageCard("QUANTIZE · NO DITHER", QUANT_S, QUANT_E))
                    reel.pad -> add(StageCard("ZERO-PAD · ${reel.outputBits}-BIT CONTAINER", QUANT_S, QUANT_E))
                }
            }
        }
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Spacer(modifier = Modifier.height(voxDims.spacerSm))

        BoxWithConstraints(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .fillMaxWidth()
                .height(voxDims.cogOrnamentSize * 2.42f),
        ) {
            val density = LocalDensity.current
            val wPx = constraints.maxWidth.toFloat()
            val hPx = constraints.maxHeight.toFloat()
            // ONE geometry, shared by the Canvas and the labels — so they can never drift.
            val geo = remember(wPx, hPx) {
                with(density) {
                    computeConsignmentGeo(wPx, hPx, voxDims.spacerSm.toPx(), voxDims.spacerSm.toPx())
                }
            }
            // The background movement — pre-built once per geometry (no per-frame alloc).
            val bg = remember(geo) { buildBackgroundMovement(geo.cogCx, geo.cogCy, geo.cogR, geo.w, geo.h) }
            val labelHPx = with(density) { 16.dp.toPx() }

            // ── Friction sparks (physics copied from the Now-Playing cog) — a SPARSE
            //    trickle scattered across the WHOLE movement (cog + every gear rim),
            //    only while it spins, with real velocity + gravity. ──
            val sparks = remember { mutableListOf<Spark>() }
            val sparkFrame = remember { mutableIntStateOf(0) }
            // Emitter rims: the play cog plus every background gear → {cx, cy, r}.
            val emitters = remember(geo, bg) {
                buildList {
                    add(floatArrayOf(geo.cogCx, geo.cogCy, geo.cogR))
                    for (g in bg.gears) add(floatArrayOf(g.cx, g.cy, g.outerR))
                }
            }
            LaunchedEffect(geo, isPlaying, reduceMotion) {
                if (reduceMotion) return@LaunchedEffect
                sparks.clear()
                val dt = 0.016f
                val gravity = geo.cogR * 30f
                while (isPlaying || sparks.isNotEmpty()) {
                    kotlinx.coroutines.delay(16L)
                    // Rare emission from a random point on a random part of the mechanism.
                    // No sparks on the BIT_PERFECT bypass — the processing machinery is
                    // de-instantiated (still, dimmed); friction comes only from a running line.
                    if (isPlaying && velocity.floatValue > 0.05f && reelState?.kind?.isBypass() != true && Math.random() < 0.035) {
                        val e = emitters[(Math.random() * emitters.size).toInt().coerceIn(0, emitters.lastIndex)]
                        val ang = Math.random().toFloat() * (Math.PI.toFloat() * 2f)
                        val px = e[0] + cos(ang) * e[2]
                        val py = e[1] + sin(ang) * e[2]
                        val speed = geo.cogR * (3f + Math.random().toFloat() * 6f)
                        val tangent = ang + Math.PI.toFloat() / 2f + (Math.random().toFloat() - 0.5f) * 0.9f
                        val vx = cos(tangent) * speed
                        val vy = sin(tangent) * speed - geo.cogR * 2f
                        sparks.add(
                            Spark(px, py, vx, vy, 1f, 0.4f + Math.random().toFloat() * 0.4f, geo.cogR * (0.05f + Math.random().toFloat() * 0.05f)),
                        )
                    }
                    val it = sparks.iterator()
                    while (it.hasNext()) {
                        val s = it.next()
                        s.vy += gravity * dt
                        s.x += s.vx * dt
                        s.y += s.vy * dt
                        s.life -= dt / s.maxLife
                        if (s.life <= 0f) it.remove()
                    }
                    sparkFrame.intValue++
                }
            }

            // ── The mechanism (Canvas) — reads phase only in the draw lambda ────
            Canvas(modifier = Modifier.fillMaxSize()) {
                val p = if (reduceMotion) 0.50f else phase.floatValue
                val ang = if (reduceMotion) 0f else cogAngle.floatValue
                drawConsignment(this, reel, geo, bg, p, ang, isPlaying, if (reduceMotion) 0f else dwellProgress.floatValue)
            }

            // ── Spark overlay — drawn over the mechanism; reads sparkFrame to redraw. ──
            Canvas(modifier = Modifier.fillMaxSize()) {
                sparkFrame.intValue
                for (s in sparks) {
                    val a = s.life.coerceIn(0f, 1f)
                    if (a <= 0f) continue
                    drawCircle(KindledApex.copy(alpha = a), s.size, Offset(s.x, s.y))
                    drawCircle(WarmWhiteAccent.copy(alpha = (a * 0.9f).coerceAtMost(1f)), s.size * 0.5f, Offset(s.x, s.y))
                }
            }

            // ── Tap target — ONLY the driver cog (it is the play/pause control), not
            //    the whole panel. Sized to the cog, floored to the 48dp touch minimum. ──
            val cogRDp = with(density) { geo.cogR.toDp() }
            val cogCxDp = with(density) { geo.cogCx.toDp() }
            val cogCyDp = with(density) { geo.cogCy.toDp() }
            Box(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .offset(x = cogCxDp - cogRDp, y = cogCyDp - cogRDp)
                    .size(cogRDp * 2)
                    .clip(CircleShape)
                    .clickable(onClick = onPlayPause)
                    .minimumInteractiveComponentSize()
                    .semantics { role = Role.Button },
            )

            // ── Overlay text — anchored to the shared geometry, all left-aligned at
            //    the same column right of the cog (consistent), each at its belt's row.
            if (reel != null) {
                val labelX = geo.textLeftPx.roundToInt()
                val srcY = (geo.upperBeltY - geo.edge - labelHPx - 2f).roundToInt()
                // TARGET sits BELOW the lower belt — clear of the packaging that rides above it.
                val tgtY = (geo.lowerBeltY + geo.edge + 3f).roundToInt()
                val stageY = ((geo.upperBeltY + geo.lowerBeltY) / 2f - labelHPx / 2f).roundToInt()

                if (reel.kind == ReelKind.DsdNative || reel.kind == ReelKind.DsdDop) {
                    // DSD: ONE steady label above the conveyor (where PCM SOURCE sat) — rendered
                    // like every other label, fading in at playback start and out at EOF (tied to
                    // the line velocity, not the loop phase, since the train is continuous).
                    val transport = if (reel.kind == ReelKind.DsdDop) "DoP · 1-BIT IN PCM" else "NATIVE · DIRECT 1-BIT"
                    ReelLabel(
                        text = "${dsdLabel(reel.dsdRateHz)} · $transport",
                        emphasis = true,
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .offset { IntOffset(labelX, srcY) }
                            .graphicsLayer { alpha = if (reduceMotion) 0.85f else velocity.floatValue.coerceIn(0f, 1f) },
                    )
                } else {
                    // SOURCE / TARGET carry bit-depth + rate — the PCM reels (Transform / Bypass).
                    ReelLabel(
                        text = "SOURCE → DECODE · ${reel.sourceBits}-BIT · ${khz(reel.sourceRateHz)}",
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .offset { IntOffset(labelX, srcY) }
                            .graphicsLayer { alpha = if (reduceMotion) 0.85f else windowAlpha(phase.floatValue, 0.02f, FLOAT_END, fade = 0.06f) },
                    )
                    ReelLabel(
                        text = "TARGET OUTPUT · ${reel.outputBits}-BIT · ${khz(reel.outputRateHz)}",
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .offset { IntOffset(labelX, tgtY) }
                            .graphicsLayer { alpha = if (reduceMotion) 0.85f else windowAlpha(phase.floatValue, HANG_END - 0.04f, 0.97f, fade = 0.06f) },
                    )
                    stageCards.forEachIndexed { i, card ->
                        val cardY = if (reduceMotion) {
                            (geo.upperBeltY + labelHPx * (1.2f + i * 1.5f)).roundToInt()
                        } else {
                            stageY
                        }
                        val cardAlpha = if (reduceMotion) 0.85f else windowAlpha(phase.floatValue, card.startP, card.endP)
                        ReelLabel(
                            text = card.label,
                            emphasis = true,
                            modifier = Modifier
                                .align(Alignment.TopStart)
                                .offset { IntOffset(labelX, cardY) }
                                .graphicsLayer { alpha = cardAlpha },
                        )
                        // The clamp confession: its own line, one label-height beneath its card, fading with it.
                        card.clamp?.let { clamp ->
                            ReelLabel(
                                text = clamp,
                                modifier = Modifier
                                    .align(Alignment.TopStart)
                                    .offset { IntOffset(labelX, cardY + labelHPx.roundToInt()) }
                                    .graphicsLayer { alpha = cardAlpha },
                            )
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(voxDims.spacerXs))

        // Readout.
        Row(horizontalArrangement = Arrangement.Center, modifier = Modifier.fillMaxWidth()) {
            Text(
                text = buildString {
                    append(fmtMs(positionMs)); append(" / ")
                    append(if (durationMs > 0L) fmtMs(durationMs) else "--:--")
                },
                style = MaterialTheme.typography.bodySmall,
                color = DimWhite,
            )
        }

        Spacer(modifier = Modifier.height(voxDims.spacerSm))
    }
}

@Composable
private fun ReelLabel(
    text: String,
    modifier: Modifier = Modifier,
    emphasis: Boolean = false,
    maxLines: Int = 1,
    smaller: Boolean = false,
) {
    // Captions scale with screen class so they track the canvas (which sizes off w/h/cogR). The
    // delta is additive sp (mirrors the trackTitle/labelLarge delta idiom) and still honours the
    // user's font-scale setting. Regular = 0 (the baseline).
    val classDeltaSp = when (LocalVoxDimensions.current.screenClass) {
        VoxScreenClass.Compact -> -1
        VoxScreenClass.Regular -> 0
        // XLarge/XXLarge fall through to the Large
        // delta: this surface has no tablet-pane treatment.
        VoxScreenClass.Large, VoxScreenClass.XLarge, VoxScreenClass.XXLarge -> 1
    }
    val baseSp = if (smaller) 9 else if (emphasis) 11 else 10
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall.copy(
            fontSize = (baseSp + classDeltaSp).sp,
            letterSpacing = if (smaller) 1.1.sp else 1.5.sp,
            fontWeight = if (emphasis) FontWeight.Medium else FontWeight.Normal,
        ),
        color = if (emphasis) WarmWhiteAccent.copy(alpha = 0.92f) else DimWhite.copy(alpha = 0.75f),
        textAlign = TextAlign.Center,
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
        softWrap = maxLines > 1,
        modifier = modifier,
    )
}

// ── Shared mechanism geometry ─────────────────────────────────────────────────
// Computed ONCE (in the composable) and handed to both the Canvas and the text
// labels, so the apparatus and its captions are anchored to the same coordinates
// and cannot drift apart.

private class ConsignmentGeo(
    val w: Float, val h: Float,
    val cogCx: Float, val cogCy: Float, val cogR: Float,
    val rollerR: Float, val edge: Float,
    val upperBeltY: Float, val lowerBeltY: Float,
    val frameLeft: Float, val frameRight: Float,
    val rideStartX: Float, val descendX: Float,
    val textLeftPx: Float,
)

private fun computeConsignmentGeo(w: Float, h: Float, padPx: Float, textInsetPx: Float): ConsignmentGeo {
    val cogR = min(w, h) * 0.11f
    val cogCx = padPx + cogR
    val cogCy = padPx + cogR
    val rollerR = cogR * 0.22f
    val edge = rollerR * 0.62f
    return ConsignmentGeo(
        w = w, h = h,
        cogCx = cogCx, cogCy = cogCy, cogR = cogR,
        rollerR = rollerR, edge = edge,
        // Top belt sits so its UPPER rail kisses the cog's bottom tooth-tips → meshing.
        upperBeltY = cogCy + cogR + edge,
        lowerBeltY = h - padPx - cogR * 0.6f,
        frameLeft = padPx,
        frameRight = w - padPx,
        rideStartX = cogCx + cogR,   // the word emerges at the cog's right edge
        descendX = w * 0.58f,
        textLeftPx = cogCx + cogR + textInsetPx,
    )
}

// ── Background movement — the exposed watch-plate ────────────────────────────────
// A dim, intricate train of gears, a flat belt, and reciprocating pistons living
// BEHIND the legible assembly line. It asserts no truth — it is the engine's
// "movement", pure ornament. But it is kinematically real: every element's angle is
// a pure function of the single play cog (ω_i = ω_cog · cogR/R_i, direction alternating
// per mesh), so the whole apparatus is driven by — and freezes with — the one cog.

private class BgGear(
    val cx: Float, val cy: Float, val outerR: Float,
    val ratio: Float, val dir: Float, val phase: Float, val path: Path,
)

private class BgPiston(
    val cx: Float, val cy: Float, val crankR: Float,
    val ratio: Float, val dir: Float, val phase: Float,
    val axisDeg: Float, val rodLen: Float,
    val cylStart: Float, val cylEnd: Float, val bore: Float,
)

private class BgBelt(val ax: Float, val ay: Float, val bx: Float, val by: Float, val off: Float)

/** A balance wheel — oscillates ±[ampDeg] (driven, regulated motion), never spins through. */
private class BgBalance(val cx: Float, val cy: Float, val r: Float, val ampDeg: Float, val freq: Float, val phase: Float)

/** An escapement lever — rocks about a pivot in lockstep with a balance. */
private class BgLever(val cx: Float, val cy: Float, val len: Float, val baseDeg: Float, val ampDeg: Float, val freq: Float, val phase: Float)

/** A mainspring barrel — a slowly-rotating Archimedean spiral inside its housing. */
private class BgSpiral(val cx: Float, val cy: Float, val rMax: Float, val ratio: Float, val dir: Float, val phase: Float, val path: Path)

/** A graduated dial-ring — a slow rotating circle of radial ticks (astrolabe register). */
private class BgRing(val cx: Float, val cy: Float, val r: Float, val ticks: Int, val ratio: Float, val dir: Float, val phase: Float)

private class BackgroundMovement(
    val gears: List<BgGear>,
    val belts: List<BgBelt>,
    val pistons: List<BgPiston>,
    val balances: List<BgBalance>,
    val levers: List<BgLever>,
    val spirals: List<BgSpiral>,
    val rings: List<BgRing>,
)

/** Archimedean spiral path (mainspring coil), built once and rotated at draw. */
private fun buildSpiralPath(rMax: Float, turns: Int): Path {
    val path = Path()
    val steps = turns * 48
    val maxT = turns * 2.0 * PI
    for (i in 0..steps) {
        val t = maxT * i / steps
        val r = (rMax * (t / maxT)).toFloat()
        val x = (r * cos(t)).toFloat(); val y = (r * sin(t)).toFloat()
        if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
    }
    return path
}

/**
 * Hand-laid gear train, belt, pistons, and arcane organs (balance, escapement,
 * mainspring barrels, dial-rings) — ALL geared off the play cog. Built ONCE per
 * geometry (paths pre-built, never re-allocated per frame). Pieces may run off the
 * panel edge — like a movement larger than its window — and clip cleanly.
 */
private fun buildBackgroundMovement(cogCx: Float, cogCy: Float, cogR: Float, w: Float, h: Float): BackgroundMovement {
    val c0x = cogCx; val c0y = cogCy
    fun pitch(r: Float) = r * 0.94f
    fun mesh(a: Float, b: Float) = pitch(a) + pitch(b)
    fun cosD(d: Double) = cos(d * PI / 180.0).toFloat()
    fun sinD(d: Double) = sin(d * PI / 180.0).toFloat()
    fun gearPath(teeth: Int, outerR: Float) = buildCogPath(teeth, outerR, outerR * 0.88f)

    // Radii (cog-relative so they hold across screen widths).
    val r1 = cogR * 1.55f; val r2 = cogR * 1.05f; val r3 = cogR * 2.15f
    val r4 = cogR * 1.25f; val r5 = cogR * 1.30f; val r6 = cogR * 0.72f
    val r7 = cogR * 0.85f; val r8 = cogR * 0.62f; val r9 = cogR * 0.95f
    val r10 = cogR * 0.50f; val r11 = cogR * 1.75f; val r12 = cogR * 0.66f

    // Centres — each placed a true mesh-distance from its parent so teeth appear engaged.
    val c1x = c0x + mesh(cogR, r1) * cosD(52.0); val c1y = c0y + mesh(cogR, r1) * sinD(52.0)
    val c2x = c1x + mesh(r1, r2) * cosD(-6.0);   val c2y = c1y + mesh(r1, r2) * sinD(-6.0)
    val c3x = c1x + mesh(r1, r3) * cosD(88.0);   val c3y = c1y + mesh(r1, r3) * sinD(88.0)
    val c4x = c2x + mesh(r2, r4) * cosD(22.0);   val c4y = c2y + mesh(r2, r4) * sinD(22.0)
    val c5x = w * 0.82f;                         val c5y = h * 0.52f       // G5 — belt-driven from G4
    val c6x = c3x + mesh(r3, r6) * cosD(152.0);  val c6y = c3y + mesh(r3, r6) * sinD(152.0)
    val c7x = c2x + mesh(r2, r7) * cosD(-128.0); val c7y = c2y + mesh(r2, r7) * sinD(-128.0)
    val c8x = c4x + mesh(r4, r8) * cosD(96.0);   val c8y = c4y + mesh(r4, r8) * sinD(96.0)
    val c9x = c5x + mesh(r5, r9) * cosD(128.0);  val c9y = c5y + mesh(r5, r9) * sinD(128.0)
    val c10x = c6x + mesh(r6, r10) * cosD(206.0); val c10y = c6y + mesh(r6, r10) * sinD(206.0)
    val c11x = c3x + mesh(r3, r11) * cosD(133.0); val c11y = c3y + mesh(r3, r11) * sinD(133.0)
    val c12x = c5x + mesh(r5, r12) * cosD(-118.0); val c12y = c5y + mesh(r5, r12) * sinD(-118.0)

    val gears = listOf(
        // direction flips each mesh from the cog; ratio magnitude = cogR / R.
        BgGear(c1x, c1y, r1, cogR / r1, -1f, 0f, gearPath(18, r1)),
        BgGear(c2x, c2y, r2, cogR / r2, +1f, 11f, gearPath(13, r2)),
        BgGear(c3x, c3y, r3, cogR / r3, +1f, 5f, gearPath(24, r3)),
        BgGear(c4x, c4y, r4, cogR / r4, -1f, 7f, gearPath(15, r4)),
        BgGear(c5x, c5y, r5, cogR / r5, -1f, 3f, gearPath(16, r5)),   // belt keeps G4's sign
        BgGear(c6x, c6y, r6, cogR / r6, -1f, 13f, gearPath(11, r6)),  // mesh G3
        BgGear(c7x, c7y, r7, cogR / r7, -1f, 4f, gearPath(13, r7)),   // mesh G2
        BgGear(c8x, c8y, r8, cogR / r8, +1f, 9f, gearPath(9, r8)),    // mesh G4
        BgGear(c9x, c9y, r9, cogR / r9, +1f, 17f, gearPath(14, r9)),  // mesh G5
        BgGear(c10x, c10y, r10, cogR / r10, +1f, 2f, gearPath(8, r10)),  // mesh G6
        BgGear(c11x, c11y, r11, cogR / r11, -1f, 6f, gearPath(20, r11)), // mesh G3
        BgGear(c12x, c12y, r12, cogR / r12, +1f, 8f, gearPath(10, r12)), // mesh G5
    )

    val belts = listOf(BgBelt(c4x, c4y, c5x, c5y, min(r4, r5) * 0.92f))

    val pistons = listOf(
        BgPiston(c3x, c3y, r3 * 0.46f, cogR / r3, +1f, 5f, 207f, r3 * 1.7f, r3 * 0.70f, r3 * 2.05f, cogR * 0.24f),
        BgPiston(c5x, c5y, r5 * 0.50f, cogR / r5, -1f, 3f, 2f, r5 * 1.8f, r5 * 0.65f, r5 * 2.0f, cogR * 0.22f),
        BgPiston(c11x, c11y, r11 * 0.42f, cogR / r11, -1f, 11f, 95f, r11 * 1.6f, r11 * 0.62f, r11 * 1.9f, cogR * 0.22f),
    )

    // Arcane organs — a beating balance, its escapement lever, two mainspring barrels,
    // and graduated dial-rings. All freq/ratio scaled off the cog.
    val balances = listOf(
        BgBalance(w * 0.45f, h * 0.76f, cogR * 1.4f, 15f, 20f, 0f),
        BgBalance(w * 0.90f, h * 0.20f, cogR * 0.95f, 13f, 31f, 1.3f),
    )
    val levers = listOf(
        BgLever(w * 0.45f - cogR * 1.9f, h * 0.76f, cogR * 1.5f, 8f, 11f, 20f, PI.toFloat()),
    )
    val spirals = listOf(
        BgSpiral(w * 0.66f, h * 0.28f, cogR * 1.5f, 0.17f, +1f, 0f, buildSpiralPath(cogR * 1.5f, 5)),
        BgSpiral(w * 0.16f, h * 0.82f, cogR * 1.1f, 0.24f, -1f, 1f, buildSpiralPath(cogR * 1.1f, 4)),
    )
    val rings = listOf(
        BgRing(w * 0.80f, h * 0.74f, cogR * 1.95f, 48, 0.10f, +1f, 0f),
        BgRing(w * 0.80f, h * 0.74f, cogR * 1.38f, 24, 0.16f, -1f, 0f),
        BgRing(w * 0.30f, h * 0.30f, cogR * 1.55f, 36, 0.13f, +1f, 7f),
    )
    return BackgroundMovement(gears, belts, pistons, balances, levers, spirals, rings)
}

private fun DrawScope.drawBackgroundMovement(bg: BackgroundMovement, cogAngle: Float, dim: Float = 1f) {
    val line = GraphiteMetal.copy(alpha = 0.40f * dim)
    val gearStroke = DimWhite.copy(alpha = 0.085f * dim)
    val spoke = DimWhite.copy(alpha = 0.06f * dim)
    val jewel = AuramiteDim.copy(alpha = 0.22f * dim)
    val arcane = AuramiteDim.copy(alpha = 0.09f * dim)

    // Dial-rings — deepest layer (graduated registers behind the train).
    for (rg in bg.rings) {
        val ang = cogAngle * rg.ratio * rg.dir + rg.phase
        drawCircle(arcane, rg.r, Offset(rg.cx, rg.cy), style = Stroke(width = 1f))
        withTransform({ translate(rg.cx, rg.cy); rotate(ang, Offset.Zero) }) {
            val inner = rg.r * 0.91f
            for (k in 0 until rg.ticks) {
                val a = k * 2.0 * PI / rg.ticks
                drawLine(
                    arcane,
                    Offset(cos(a).toFloat() * inner, sin(a).toFloat() * inner),
                    Offset(cos(a).toFloat() * rg.r, sin(a).toFloat() * rg.r),
                    strokeWidth = 1f,
                )
            }
        }
    }

    // Mainspring barrels — rotating spirals in their housings.
    for (sp in bg.spirals) {
        val ang = cogAngle * sp.ratio * sp.dir + sp.phase
        drawCircle(line, sp.rMax * 1.10f, Offset(sp.cx, sp.cy), style = Stroke(width = 1.2f))
        withTransform({ translate(sp.cx, sp.cy); rotate(ang, Offset.Zero) }) {
            drawPath(sp.path, arcane, style = Stroke(width = 1f))
        }
        drawCircle(jewel, sp.rMax * 0.08f, Offset(sp.cx, sp.cy))
    }

    // Flat belts (behind gears) — twin tangent lines spanning two pulleys.
    for (b in bg.belts) {
        val dx = b.bx - b.ax; val dy = b.by - b.ay
        val len = sqrt(dx * dx + dy * dy).coerceAtLeast(1f)
        val px = -dy / len * b.off; val py = dx / len * b.off
        drawLine(line, Offset(b.ax + px, b.ay + py), Offset(b.bx + px, b.by + py), strokeWidth = 1.1f)
        drawLine(line, Offset(b.ax - px, b.ay - py), Offset(b.bx - px, b.by - py), strokeWidth = 1.1f)
    }

    // Gears — stroked (skeletal), rotated off the cog, with hub + spokes.
    for (g in bg.gears) {
        val ang = cogAngle * g.ratio * g.dir + g.phase
        val innerR = g.outerR * 0.88f
        withTransform({ translate(g.cx, g.cy); rotate(ang, Offset.Zero) }) {
            drawPath(g.path, gearStroke, style = Stroke(width = 1.2f))
            drawCircle(gearStroke, innerR * 0.78f, Offset.Zero, style = Stroke(width = 1f))
            for (k in 0 until 4) {
                val a = k * (PI / 2)
                drawLine(
                    spoke,
                    Offset(cos(a).toFloat() * innerR * 0.2f, sin(a).toFloat() * innerR * 0.2f),
                    Offset(cos(a).toFloat() * innerR * 0.74f, sin(a).toFloat() * innerR * 0.74f),
                    strokeWidth = 1f,
                )
            }
        }
        drawCircle(jewel, g.outerR * 0.085f, Offset(g.cx, g.cy))   // pivot jewel
    }

    // Balance wheels — oscillate ±amp (regulated, never spinning through).
    for (bal in bg.balances) {
        val osc = bal.ampDeg * sin((cogAngle * bal.freq) * PI / 180.0 + bal.phase).toFloat()
        withTransform({ translate(bal.cx, bal.cy); rotate(osc, Offset.Zero) }) {
            drawCircle(gearStroke, bal.r, Offset.Zero, style = Stroke(width = 1.3f))
            drawCircle(gearStroke, bal.r * 0.60f, Offset.Zero, style = Stroke(width = 0.9f))
            for (k in 0 until 4) {
                val a = k * (PI / 2)
                drawLine(
                    spoke,
                    Offset(cos(a).toFloat() * bal.r * 0.16f, sin(a).toFloat() * bal.r * 0.16f),
                    Offset(cos(a).toFloat() * bal.r * 0.94f, sin(a).toFloat() * bal.r * 0.94f),
                    strokeWidth = 1f,
                )
            }
            // Two timing screws on the rim.
            drawCircle(jewel, bal.r * 0.09f, Offset(bal.r, 0f))
            drawCircle(jewel, bal.r * 0.09f, Offset(-bal.r, 0f))
        }
        drawCircle(jewel, bal.r * 0.10f, Offset(bal.cx, bal.cy))
    }

    // Escapement levers — rock about a pivot in lockstep with a balance.
    for (lv in bg.levers) {
        val osc = lv.ampDeg * sin((cogAngle * lv.freq) * PI / 180.0 + lv.phase).toFloat()
        withTransform({ translate(lv.cx, lv.cy); rotate(lv.baseDeg + osc, Offset.Zero) }) {
            drawLine(line, Offset.Zero, Offset(lv.len, 0f), strokeWidth = 1.4f)            // pallet arm
            drawLine(line, Offset(lv.len, 0f), Offset(lv.len + lv.len * 0.14f, -lv.len * 0.12f), strokeWidth = 1.1f)
            drawLine(line, Offset(lv.len, 0f), Offset(lv.len + lv.len * 0.14f, lv.len * 0.12f), strokeWidth = 1.1f)
            drawLine(line, Offset.Zero, Offset(-lv.len * 0.42f, 0f), strokeWidth = 1.2f)   // counter-tail
            drawCircle(gearStroke, lv.len * 0.10f, Offset(-lv.len * 0.42f, 0f), style = Stroke(width = 1f))
        }
        drawCircle(jewel, lv.len * 0.06f, Offset(lv.cx, lv.cy))   // pivot jewel
    }

    // Pistons — inline slider-crank: crank pin on the driver gear, rod to a piston
    // sliding in a cylinder whose axis passes through the gear centre.
    for (pst in bg.pistons) {
        val theta = (cogAngle * pst.ratio * pst.dir + pst.phase) * PI / 180.0
        val cx = pst.cx; val cy = pst.cy
        val pinX = cx + pst.crankR * cos(theta).toFloat()
        val pinY = cy + pst.crankR * sin(theta).toFloat()
        val ux = cosD(pst.axisDeg); val uy = sinD(pst.axisDeg)
        val perpX = -uy; val perpY = ux
        val dX = pinX - cx; val dY = pinY - cy
        val aPar = dX * ux + dY * uy
        val aPerp = dX * perpX + dY * perpY
        val s = aPar + sqrt((pst.rodLen * pst.rodLen - aPerp * aPerp).coerceAtLeast(0f))
        val qX = cx + ux * s; val qY = cy + uy * s

        // Cylinder walls.
        val cs0X = cx + ux * pst.cylStart; val cs0Y = cy + uy * pst.cylStart
        val cs1X = cx + ux * pst.cylEnd;   val cs1Y = cy + uy * pst.cylEnd
        drawLine(line, Offset(cs0X + perpX * pst.bore, cs0Y + perpY * pst.bore), Offset(cs1X + perpX * pst.bore, cs1Y + perpY * pst.bore), strokeWidth = 1.1f)
        drawLine(line, Offset(cs0X - perpX * pst.bore, cs0Y - perpY * pst.bore), Offset(cs1X - perpX * pst.bore, cs1Y - perpY * pst.bore), strokeWidth = 1.1f)
        drawLine(line, Offset(cs1X + perpX * pst.bore, cs1Y + perpY * pst.bore), Offset(cs1X - perpX * pst.bore, cs1Y - perpY * pst.bore), strokeWidth = 1.1f)
        // Crank arm + connecting rod.
        drawLine(line, Offset(cx, cy), Offset(pinX, pinY), strokeWidth = 1.2f)
        drawLine(DimWhite.copy(alpha = 0.10f), Offset(pinX, pinY), Offset(qX, qY), strokeWidth = 1.2f)
        // Piston head (a short bar across the bore).
        drawLine(DimWhite.copy(alpha = 0.13f), Offset(qX + perpX * pst.bore, qY + perpY * pst.bore), Offset(qX - perpX * pst.bore, qY - perpY * pst.bore), strokeWidth = 2.4f)
        drawCircle(jewel, pst.bore * 0.18f, Offset(pinX, pinY))   // crank-pin jewel
    }
}

private fun cosD(d: Float) = cos(d * PI / 180.0).toFloat()
private fun sinD(d: Float) = sin(d * PI / 180.0).toFloat()


private fun drawConsignment(
    scope: DrawScope,
    reel: ConsignmentReel?,
    geo: ConsignmentGeo,
    bg: BackgroundMovement,
    p: Float,
    cogAngle: Float,
    isPlaying: Boolean,
    dwellProgress: Float,
) = with(scope) {
    val cogR = geo.cogR
    val cogCx = geo.cogCx
    val cogCy = geo.cogCy
    val upperBeltY = geo.upperBeltY
    val lowerBeltY = geo.lowerBeltY
    val frameLeft = geo.frameLeft
    val frameRight = geo.frameRight
    val descendX = geo.descendX
    val rollerR = geo.rollerR
    val edge = geo.edge
    val bypass = reel?.kind?.isBypass() == true

    // ── The exposed movement (dim, behind everything; geared off the cog). On the
    //    BIT_PERFECT bypass the processing is de-instantiated — the movement is FROZEN
    //    and dimmed further; only the cog + transport (belts, bridge) keep running. ──
    drawBackgroundMovement(bg, if (bypass) 0f else cogAngle, if (bypass) 0.5f else 1f)

    val cell = (cogR * 0.42f).coerceIn(6f, 11f)
    val gap = cell * 0.48f
    // Crates are bigger than the bit they receive. SOURCE bits ride at the SAME pitch as
    // the crates, so a source word and its package row share width and visibly align —
    // a 24-bit source sits directly over a 24-bit package, each bit above its crate.
    val boxCell = cell * 1.7f
    val boxGap = cell * 0.55f
    val boxPitch = boxCell + boxGap
    val srcRowW = if (reel != null) reel.sourceBits * boxPitch - boxGap else 0f
    val pkgRowW = if (reel != null) reel.outputBits * boxPitch - boxGap else 0f

    // ── Belts — both span the SAME [frameLeft, frameRight] → identical length. The
    //    top belt now has a drive pulley at its left end, fed by a belt off the cog;
    //    the bottom belt idles on rollers at both ends. A descent chute ties them. ────
    val railColor = DimWhite.copy(alpha = 0.18f)
    drawConveyor(frameLeft, upperBeltY, frameRight, railColor, p, rollerR, leftRoller = true)
    // Drive belt — the play cog turns the conveyor's left drive pulley (the visible
    // power transmission: cog → belt → pulley → conveyor).
    drawDriveBelt(cogCx, cogCy, cogR, frameLeft, upperBeltY, rollerR, WarmWhiteAccent.copy(alpha = 0.30f), p)
    if (reel != null) {
        drawConveyor(frameLeft, lowerBeltY, frameRight, railColor, p, rollerR, leftRoller = true)
        // Descent chute — faint vertical guides connecting upper → lower at the transform.
        val chuteHalf = maxOf(srcRowW, pkgRowW) / 2f + edge
        val chuteColor = DimWhite.copy(alpha = 0.10f)
        drawLine(chuteColor, Offset(descendX - chuteHalf, upperBeltY), Offset(descendX - chuteHalf, lowerBeltY), strokeWidth = 1.1f)
        drawLine(chuteColor, Offset(descendX + chuteHalf, upperBeltY), Offset(descendX + chuteHalf, lowerBeltY), strokeWidth = 1.1f)
    }

    // ── Soft warm bloom behind the driver — the cog is the line's light source ──
    val bloomR = cogR * 2.7f
    drawCircle(
        brush = Brush.radialGradient(
            0f to WarmWhiteAccent.copy(alpha = if (isPlaying) 0.15f else 0.06f),
            0.55f to WarmWhiteAccent.copy(alpha = if (isPlaying) 0.05f else 0.02f),
            1f to Color.Transparent,
            center = Offset(cogCx, cogCy),
            radius = bloomR,
        ),
        radius = bloomR,
        center = Offset(cogCx, cogCy),
    )

    // ── Driver cog (top-left) — the canonical Now-Playing profile + play glyph ──
    drawDriverCog(cogCx, cogCy, cogR, cogAngle, isPlaying)

    if (reel == null) return@with

    // Bits ride ABOVE the upper belt; packaging (bigger crates) rides ABOVE the lower
    // belt. Bit centres and box centres coincide (both reduce to the same row math),
    // so a bit at box-pitch lands dead-centre in its crate.
    val bitRideY = upperBeltY - edge - cell * 0.7f
    val boxRideY = lowerBeltY - edge - boxCell * 0.62f
    val warmOut = min(reel.sourceBits, reel.outputBits)
    // Float32 is float32 — the float band is a FIXED size, NOT scaled to the target bit
    // depth (a wider band for 32-bit output would falsely imply float = more resolution).
    // The legitimate widening happens only at the output crates (bit-depth-sized).
    val floatBandW = cogR * 5.5f

    // BYPASS (Reel B — BIT_PERFECT PCM): bits pass as witnessed. The transform line lies
    // DEAD and dimmed; an early bridge carries the word straight from the upper belt to
    // the output dock, untouched. Source and output are the same container (identical
    // crates) — that identity IS the bit-perfect proof.
    if (bypass) {
        val dockX = descendX
        val bridgeStartX = lerp(geo.rideStartX + srcRowW / 2f, dockX, 0.5f)
        val dsd = reel.kind == ReelKind.DsdNative || reel.kind == ReelKind.DsdDop
        // The dead transform line: the descent that does NOT happen — a shut, dim trap
        // door at the old drop point, and faint inert station shelves (where float /
        // headroom / quantize would be), present and unlit, bridged over.
        drawTrapDoor(dockX, upperBeltY, srcRowW + boxGap, 0f, DimWhite.copy(alpha = 0.14f))
        val deadHalf = floatBandW * 0.34f
        for (i in 0..2) {
            val sy = lerp(upperBeltY + edge * 2f, lowerBeltY - edge * 2f, (i + 1) / 4f)
            drawLine(GraphiteMetal.copy(alpha = 0.14f), Offset(dockX - deadHalf, sy), Offset(dockX + deadHalf, sy), strokeWidth = 1.1f)
        }

        // The bridge — a hinged conveyor segment swung down from the upper belt to meet the
        // lower belt, drawn in the belts' own language (rails, links, pivot rollers) so it
        // reads as the transport ramping down. The word rides its deck across, untouched.
        drawBridge(bridgeStartX, upperBeltY, dockX, lowerBeltY, railColor, p, rollerR)

        if (dsd) {
            // DSD: a fast, unending 1-bit pulse train flowing the whole path — conveyor 1 →
            // bridge → conveyor 2 → off — UNTOUCHED. DoP stamps a two-colour 05/FA marker at
            // each frame boundary (a transport escort on the sealed bridge, not a transform).
            drawDsdTrain(
                Offset(geo.rideStartX, bitRideY),
                Offset(bridgeStartX, bitRideY),
                Offset(dockX, boxRideY),
                Offset(frameRight, boxRideY),
                p, dop = reel.kind == ReelKind.DsdDop, cell = cell,
            )
        } else {
            val cross0 = 0.30f      // word leaves the upper belt, onto the bridge
            val arriveP = 0.62f     // word reaches the dock; the crate receives it and rides off
            // The crate rides in along the lower belt, parks at the dock to receive the crossing
            // word, then rides off — NO stationary dwell once filled (the smooth ride-off ease is
            // the only beat, matching the cross-onto-conveyor-1 ease). Source == output (BP).
            val pkgX: Float; val pkgWithBits: Boolean; val pkgAlpha: Float; val pkgReveal: Float
            when {
                p < cross0 -> {
                    pkgX = lerp(frameLeft + rollerR + pkgRowW / 2f, dockX, smooth(p / cross0))
                    pkgWithBits = false; pkgAlpha = 1f; pkgReveal = smooth(p / cross0)
                }
                p < arriveP -> { pkgX = dockX; pkgWithBits = false; pkgAlpha = 1f; pkgReveal = 1f }
                else -> {
                    val t = smooth((p - arriveP) / (1f - arriveP))
                    pkgX = lerp(dockX, frameRight + pkgRowW, t); pkgWithBits = true
                    pkgAlpha = (1f - t).coerceIn(0f, 1f); pkgReveal = 1f
                    if (t > 0.4f) drawCircle(WarmWhiteAccent.copy(alpha = (t - 0.4f) * 1.6f), cell * 0.4f, Offset(frameRight, boxRideY))
                }
            }
            drawPackaging(pkgX, boxRideY, reel.outputBits, reel.outputBits, boxCell, boxPitch, pkgAlpha, padDim = false, withBits = pkgWithBits, revealFrac = pkgReveal)

            // The travelling word: rides conveyor 1, crosses the bridge UNTOUCHED (crisp cells
            // throughout — no float, no requantize), then hands off to the riding-off crate.
            when {
                p < cross0 -> {
                    val t = smooth(p / cross0)
                    val cx = lerp(geo.rideStartX + srcRowW / 2f, bridgeStartX, t)
                    drawWord(cx, bitRideY, reel.sourceBits, reel.sourceBits, cell, gap, 1f, pitch = boxPitch, revealFrac = t)
                }
                p < arriveP -> {
                    val t = smooth((p - cross0) / (arriveP - cross0))
                    val cx = lerp(bridgeStartX, dockX, t)
                    val cy = lerp(bitRideY, boxRideY, t)
                    drawWord(cx, cy, reel.sourceBits, reel.sourceBits, cell, gap, 1f, pitch = boxPitch)
                }
                else -> Unit   // handed off; rides with the packaging above
            }
        }
        return@with
    }

    // ── Packaging — empty crates ride in along the lower belt (fading in one by one) and
    //    PARK at the drop point in time to receive the fall; then ride off full. ──
    val pkgX: Float
    val pkgWithBits: Boolean
    val pkgAlpha: Float
    val pkgReveal: Float
    when {
        p < HANG_END -> {                       // riding in to the drop point
            pkgX = lerp(frameLeft + rollerR + pkgRowW / 2f, descendX, smooth(p / HANG_END))
            pkgWithBits = false; pkgAlpha = 1f; pkgReveal = smooth(p / HANG_END)
        }
        p < QUANT_E -> { pkgX = descendX; pkgWithBits = false; pkgAlpha = 1f; pkgReveal = 1f }   // parked, receiving
        p < SEAT_END -> { pkgX = descendX; pkgWithBits = true; pkgAlpha = 1f; pkgReveal = 1f }   // filled, settling
        else -> {                               // riding off full to the wire
            val t = smooth((p - SEAT_END) / (1f - SEAT_END))
            pkgX = lerp(descendX, frameRight + pkgRowW, t); pkgWithBits = true
            pkgAlpha = (1f - t).coerceIn(0f, 1f); pkgReveal = 1f
            if (t > 0.4f) drawCircle(WarmWhiteAccent.copy(alpha = (t - 0.4f) * 1.6f), cell * 0.4f, Offset(frameRight, boxRideY))
        }
    }
    drawPackaging(pkgX, boxRideY, reel.outputBits, warmOut, boxCell, boxPitch, pkgAlpha, reel.pad, pkgWithBits, pkgReveal)

    // ── Trap door in the upper belt at the drop point — sized to the source word,
    //    swings open as the bits begin to descend, closes once they are through. ──
    val doorOpen = when {
        p < HANG_END - 0.03f -> 0f
        p < FLOAT_START + 0.05f -> smooth((p - (HANG_END - 0.03f)) / ((FLOAT_START + 0.05f) - (HANG_END - 0.03f)))
        p < QUANT_E -> 1f
        p < QUANT_E + 0.06f -> 1f - smooth((p - QUANT_E) / 0.06f)
        else -> 0f
    }
    drawTrapDoor(descendX, upperBeltY, srcRowW + boxGap, doorOpen, WarmWhiteAccent.copy(alpha = 0.42f))

    // ── The travelling word (rides at CRATE pitch so it aligns with the packaging) ──
    val bandH = cell * 2.0f
    when {
        // RIDE — source cells extrude from the cog one by one and ride ON TOP of the belt.
        p < RIDE_END -> {
            val t = smooth(p / RIDE_END)
            val cx = lerp(geo.rideStartX + srcRowW / 2f, descendX, t)
            drawWord(cx, bitRideY, reel.sourceBits, reel.sourceBits, cell, gap, 1f, pitch = boxPitch, revealFrac = t)
        }
        // HANG — hovers over the trap door.
        p < HANG_END -> drawWord(descendX, bitRideY, reel.sourceBits, reel.sourceBits, cell, gap, 1f, pitch = boxPitch)
        // DESCEND — fall down INTO the waiting crates, melting through float on the way.
        p < QUANT_E -> {
            val t = smooth((p - HANG_END) / (QUANT_E - HANG_END))
            val cy = lerp(bitRideY, boxRideY, t)
            val clearY = upperBeltY + edge + cell                 // fully below the belt/door
            if (reel.resample && dwellProgress > 0.001f && dwellProgress < 0.999f) {
                // ACTIVE resample inspection — line frozen here: full float band + sample grid
                // + the magnifying glass, drawn robustly wherever the freeze landed.
                drawFuzz(descendX, cy, floatBandW, bandH, p, intensity = 1f)
                val curRate = if (dwellProgress >= 0.5f) reel.outputRateHz else reel.sourceRateHz
                drawSamplePoints(descendX, cy, floatBandW, bandH, curRate, p)
                drawResampleGlass(descendX, cy, bandH, dwellProgress, reel.sourceRateHz, reel.outputRateHz, p)
            } else if (cy < clearY) {
                // Source word still passing through the door — crisp cells, no float yet.
                drawWord(descendX, cy, reel.sourceBits, reel.sourceBits, cell, gap, 1f, pitch = boxPitch)
            } else {
                val fall = ((cy - clearY) / (boxRideY - clearY)).coerceIn(0f, 1f)
                val decompEnd = 0.26f      // cells MELT into float over this span
                val compStart = 0.72f      // float CRYSTALLISES into cells past this span
                when {
                    // DECOMPOSE — cells dissolve out while the float band swells in (and the
                    //   band eases from the word's width to the fixed float width).
                    fall < decompEnd -> {
                        val m = smooth(fall / decompEnd)
                        drawWord(descendX, cy, reel.sourceBits, reel.sourceBits, cell, gap, 1f - m, pitch = boxPitch)
                        drawFuzz(descendX, cy, lerp(srcRowW, floatBandW, m), bandH, p, intensity = m)
                    }
                    // PURE FLOAT — fixed width (float32 is float32). The signal carries its
                    //   sample grid (≈ rate ÷ 100 points); at the resample beat the line freezes
                    //   and the magnifying glass reveals the grid re-pitching. DSP sweeps if active.
                    fall < compStart -> {
                        drawFuzz(descendX, cy, floatBandW, bandH, p, intensity = 1f)
                        if (reel.resample) {
                            val curRate = if (dwellProgress >= 0.5f) reel.outputRateHz else reel.sourceRateHz
                            drawSamplePoints(descendX, cy, floatBandW, bandH, curRate, p)
                            if (dwellProgress > 0f) {
                                drawResampleGlass(descendX, cy, bandH, dwellProgress, reel.sourceRateHz, reel.outputRateHz, p)
                            }
                        }
                        if ((reel.otherDsp || reel.eqOwnsHeadroom) && p in DSP_S..DSP_E) {
                            drawDspShaping(descendX, cy, floatBandW, bandH, p)
                        }
                    }
                    // COMPOSE — float collapses out while output cells crystallise in (one by
                    //   one) at CRATE pitch, the band easing to the bit-depth-sized output row.
                    else -> {
                        val m = smooth((fall - compStart) / (1f - compStart))
                        drawFuzz(descendX, cy, lerp(floatBandW, pkgRowW, m), bandH, p, intensity = 1f - m)
                        drawWord(descendX, cy, reel.outputBits, warmOut, cell, gap, m, padDim = reel.pad, pitch = boxPitch, revealFrac = m)
                        // Shimmer when dithered (authoritative), slice when truncating; nothing
                        // for a lossless zero-pad. (Dither can fire even on a widening path.)
                        if (reel.dither || reel.shear) drawQuantizeFinish(descendX, cy, pkgRowW, cell, reel.dither, p)
                    }
                }
            }
        }
        // SEAT / SEND — the bits are now seated; they ride with the packaging (above).
        else -> Unit
    }
}

/**
 * A schematic conveyor: twin rails (the belt's top/bottom edges), an end roller at
 * each terminus with a spinning spoke, and scrolling belt-link segments between the
 * rails. The mechanical detail sells the transport without implying literal throughput.
 */
private fun DrawScope.drawConveyor(
    x0: Float, y: Float, x1: Float, color: Color, p: Float, rollerR: Float,
    leftRoller: Boolean = true,
) {
    val edge = rollerR * 0.62f
    // Twin rails — the belt edges.
    drawLine(color, Offset(x0, y - edge), Offset(x1, y - edge), strokeWidth = 1.5f)
    drawLine(color, Offset(x0, y + edge), Offset(x1, y + edge), strokeWidth = 1.5f)

    // End rollers with a rotating spoke (cue the drive direction). The left roller is
    // omitted when the cog is the drive pulley for this belt.
    val spin = (p * 6.2832f * 4f)
    val ends = if (leftRoller) listOf(x0, x1) else listOf(x1)
    for (rx in ends) {
        drawCircle(color.copy(alpha = 0.55f), rollerR, Offset(rx, y), style = Stroke(width = 1.3f))
        drawCircle(color.copy(alpha = 0.30f), rollerR * 0.30f, Offset(rx, y))
        drawLine(
            color.copy(alpha = 0.45f), Offset(rx, y),
            Offset(rx + cos(spin.toDouble()).toFloat() * rollerR, y + sin(spin.toDouble()).toFloat() * rollerR),
            strokeWidth = 1f,
        )
    }

    // Scrolling belt-link segments — vertical struts riding between the rails.
    val spacing = edge * 2.6f
    val scroll = (p * spacing * 4f) % spacing
    var x = (if (leftRoller) x0 + rollerR else x0) + scroll
    while (x < x1 - rollerR) {
        drawLine(color.copy(alpha = 0.45f), Offset(x, y - edge), Offset(x, y + edge), strokeWidth = 1f)
        x += spacing
    }
}

/**
 * Drive belt — two external tangent strands wrapping the play cog (radius [r1]) and
 * the conveyor's drive pulley (radius [r2]), with running ticks so the band visibly
 * transmits the cog's turn to the line. The cog → belt → pulley is the visible power path.
 */
private fun DrawScope.drawDriveBelt(
    c1x: Float, c1y: Float, r1: Float,
    c2x: Float, c2y: Float, r2: Float,
    color: Color, p: Float,
) {
    val dx = c2x - c1x; val dy = c2y - c1y
    val d = sqrt(dx * dx + dy * dy).coerceAtLeast(0.001f)
    val vx = dx / d; val vy = dy / d
    val c = (r1 - r2) / d
    if (c * c >= 1f) return
    val hh = sqrt(1f - c * c)
    for (sign in intArrayOf(-1, 1)) {
        val nx = vx * c - sign * hh * vy
        val ny = vy * c + sign * hh * vx
        val ax = c1x + r1 * nx; val ay = c1y + r1 * ny
        val bx = c2x + r2 * nx; val by = c2y + r2 * ny
        drawLine(color, Offset(ax, ay), Offset(bx, by), strokeWidth = 1.6f)
        // Running ticks along the strand — the belt is moving.
        val segLen = sqrt((bx - ax) * (bx - ax) + (by - ay) * (by - ay)).coerceAtLeast(0.001f)
        val tux = (bx - ax) / segLen; val tuy = (by - ay) / segLen
        val perpx = -tuy; val perpy = tux
        val tickColor = color.copy(alpha = 0.35f)
        val spacing = 11f
        var t = (p * spacing * 4f) % spacing
        while (t < segLen) {
            val mx = ax + tux * t; val my = ay + tuy * t
            drawLine(tickColor, Offset(mx - perpx * 2.4f, my - perpy * 2.4f), Offset(mx + perpx * 2.4f, my + perpy * 2.4f), strokeWidth = 1f)
            t += spacing
        }
    }
}

private fun DrawScope.drawWord(
    cx: Float, cy: Float, count: Int, warmCount: Int,
    cell: Float, gap: Float, alpha: Float, padDim: Boolean = false, pitch: Float = cell + gap,
    revealFrac: Float = 1f,
) {
    if (count <= 0 || alpha <= 0f) return
    val total = count * pitch - (pitch - cell)
    var x = cx - total / 2f
    val y = cy - cell / 2f
    val radius = androidx.compose.ui.geometry.CornerRadius(cell * 0.24f)
    for (i in 0 until count) {
        // Sequential fade-in (left→right) so cells materialise one by one, not all at once.
        val a = alpha * (revealFrac * count - i).coerceIn(0f, 1f)
        if (a <= 0.001f) { x += pitch; continue }
        val warm = i < warmCount
        if (warm) {
            // Emissive halo — the bit carries its own faint light.
            drawRoundRect(
                color = WarmWhiteAccent.copy(alpha = a * 0.16f),
                topLeft = Offset(x - cell * 0.14f, y - cell * 0.14f),
                size = Size(cell * 1.28f, cell * 1.28f),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(cell * 0.42f),
            )
            // Body.
            drawRoundRect(WarmWhiteAccent.copy(alpha = a), Offset(x, y), Size(cell, cell), radius)
            // Lit top edge — a cheap top-light highlight (no per-cell Brush alloc).
            drawRoundRect(
                color = Color.White.copy(alpha = a * 0.26f),
                topLeft = Offset(x, y),
                size = Size(cell, cell * 0.34f),
                cornerRadius = radius,
            )
        } else {
            // Empty socket — a thin outline awaiting a bit (honest: empty, not a grey lump).
            val socket = if (padDim) DimWhite.copy(alpha = a * 0.22f) else DimWhite.copy(alpha = a * 0.34f)
            drawRoundRect(
                color = socket,
                topLeft = Offset(x, y),
                size = Size(cell, cell),
                cornerRadius = radius,
                style = Stroke(width = 1.2f),
            )
        }
        x += pitch
    }
}

/**
 * Packaging — a row of open-top crates (each bigger than the bit it receives), riding
 * ABOVE the lower belt. Box centres are computed identically to a box-pitch [drawWord]
 * row, so a falling bit lands dead-centre. With [withBits], the seated bits are drawn
 * inside (warm up to [warmCount]; the remainder dim zero-pad when [padDim]).
 */
private fun DrawScope.drawPackaging(
    cx: Float, cy: Float, count: Int, warmCount: Int,
    boxCell: Float, boxPitch: Float, alpha: Float, padDim: Boolean, withBits: Boolean,
    revealFrac: Float = 1f,
) {
    if (count <= 0 || alpha <= 0f) return
    for (i in 0 until count) {
        // Sequential fade-in as the crates ride in — not all at once.
        val a = alpha * (revealFrac * count - i).coerceIn(0f, 1f)
        if (a <= 0.001f) continue
        val bxc = cx - count * boxPitch / 2f + boxPitch / 2f + i * boxPitch
        drawCrate(bxc, cy, boxCell, warm = i < warmCount, padDim = padDim, withBit = withBits, a = a)
    }
}

/** One open-top crate (bigger than the bit it holds) centred at [bxc],[cy], with its optional
 *  seated bit (warm, or dim zero-pad when [padDim]). The output container — what crosses the wire. */
private fun DrawScope.drawCrate(bxc: Float, cy: Float, boxCell: Float, warm: Boolean, padDim: Boolean, withBit: Boolean, a: Float) {
    if (a <= 0.001f) return
    val lip = boxCell * 0.16f
    val seated = boxCell * 0.56f                 // the bit is smaller than its crate
    val seatedR = androidx.compose.ui.geometry.CornerRadius(seated * 0.24f)
    val boxColor = DimWhite.copy(alpha = a * 0.50f)
    val left = bxc - boxCell / 2f; val right = bxc + boxCell / 2f
    val top = cy - boxCell / 2f; val bottom = cy + boxCell / 2f
    // Open-top crate: left wall, bottom, right wall, + outward top lips.
    drawLine(boxColor, Offset(left, top), Offset(left, bottom), strokeWidth = 1.5f)
    drawLine(boxColor, Offset(right, top), Offset(right, bottom), strokeWidth = 1.5f)
    drawLine(boxColor, Offset(left, bottom), Offset(right, bottom), strokeWidth = 1.5f)
    drawLine(boxColor, Offset(left, top), Offset(left - lip, top - lip), strokeWidth = 1.3f)
    drawLine(boxColor, Offset(right, top), Offset(right + lip, top - lip), strokeWidth = 1.3f)
    if (withBit) {
        if (warm) {
            drawRoundRect(
                WarmWhiteAccent.copy(alpha = a * 0.16f),
                Offset(bxc - seated * 0.62f, cy - seated * 0.62f),
                Size(seated * 1.24f, seated * 1.24f),
                androidx.compose.ui.geometry.CornerRadius(seated * 0.5f),
            )
            drawRoundRect(WarmWhiteAccent.copy(alpha = a), Offset(bxc - seated / 2f, cy - seated / 2f), Size(seated, seated), seatedR)
        } else if (padDim) {
            drawRoundRect(DimWhite.copy(alpha = a * 0.28f), Offset(bxc - seated / 2f, cy - seated / 2f), Size(seated, seated), seatedR)
        }
    }
}

/**
 * Trap door — a twin-leaf hatch in the upper belt at the drop point, hinged at its
 * outer edges. [openFrac] 0 = flush (part of the belt); 1 = both leaves swung ~80°
 * downward, the gap yawning open for the word to fall through. [doorW] tracks the
 * source word so a 16-bit hatch is narrower than a 32-bit one.
 */
private fun DrawScope.drawTrapDoor(cx: Float, beltY: Float, doorW: Float, openFrac: Float, color: Color) {
    val leafLen = doorW / 2f
    val theta = (openFrac * 80.0 * PI / 180.0)
    val ct = cos(theta).toFloat(); val st = sin(theta).toFloat()
    val hxL = cx - leafLen; val hxR = cx + leafLen
    drawLine(color, Offset(hxL, beltY), Offset(hxL + leafLen * ct, beltY + leafLen * st), strokeWidth = 2.4f)
    drawLine(color, Offset(hxR, beltY), Offset(hxR - leafLen * ct, beltY + leafLen * st), strokeWidth = 2.4f)
    drawCircle(color.copy(alpha = color.alpha * 0.8f), 1.8f, Offset(hxL, beltY))   // hinge pins
    drawCircle(color.copy(alpha = color.alpha * 0.8f), 1.8f, Offset(hxR, beltY))
}

/**
 * The bypass bridge — a hinged conveyor segment swung down from the upper belt to meet the
 * lower belt (Reel B; future D1·D2 cross the same span). Drawn in the conveyor's OWN
 * language — twin rails at the belt's half-height, scrolling belt-links, and a pivot roller
 * at each belt — so it reads as the transport itself ramping down, not a slab laid over the
 * line. A faint warm underglow marks the live, sealed path. The word rides its deck across,
 * untouched. Geometry mirrors [drawConveyor] so the bridge and belts share one visual idiom.
 */
private fun DrawScope.drawBridge(x0: Float, y0: Float, x1: Float, y1: Float, color: Color, p: Float, rollerR: Float) {
    val edge = rollerR * 0.62f
    val dx = x1 - x0; val dy = y1 - y0
    val len = sqrt(dx * dx + dy * dy).coerceAtLeast(1f)
    val ux = dx / len; val uy = dy / len
    val px = -uy; val py = ux                        // unit perpendicular to the deck

    // Warm underglow — the live, sealed path carries its own faint light.
    drawLine(WarmWhiteAccent.copy(alpha = 0.10f), Offset(x0, y0), Offset(x1, y1), strokeWidth = edge * 1.6f)

    // Twin rails (the belt edges, ramped).
    drawLine(color, Offset(x0 + px * edge, y0 + py * edge), Offset(x1 + px * edge, y1 + py * edge), strokeWidth = 1.5f)
    drawLine(color, Offset(x0 - px * edge, y0 - py * edge), Offset(x1 - px * edge, y1 - py * edge), strokeWidth = 1.5f)

    // Scrolling belt-links riding down the ramp (continuation of the conveyor).
    val spacing = edge * 2.6f
    val scroll = (p * spacing * 4f) % spacing
    var d = rollerR + scroll
    while (d < len - rollerR) {
        val mx = x0 + ux * d; val my = y0 + uy * d
        drawLine(color.copy(alpha = 0.45f), Offset(mx + px * edge, my + py * edge), Offset(mx - px * edge, my - py * edge), strokeWidth = 1f)
        d += spacing
    }

    // Pivot rollers at each belt — the joints that tie the ramp into the conveyors.
    val spin = p * 6.2832f * 4f
    for (e in listOf(Offset(x0, y0), Offset(x1, y1))) {
        drawCircle(color.copy(alpha = 0.55f), rollerR, e, style = Stroke(width = 1.3f))
        drawCircle(color.copy(alpha = 0.30f), rollerR * 0.30f, e)
        drawLine(color.copy(alpha = 0.45f), e, Offset(e.x + cos(spin.toDouble()).toFloat() * rollerR, e.y + sin(spin.toDouble()).toFloat() * rollerR), strokeWidth = 1f)
    }
}

/**
 * The DSD pulse train — a fast, unending stream of 1-bit cells flowing the whole path
 * (conveyor 1 → bridge → conveyor 2 → off, cog → exit), riding the belts and bridge deck
 * UNTOUCHED (Reels D1 native / D2 DoP). The cells are the SAME warm bit-cells the PCM word
 * uses. For DoP a two-colour 05/FA marker cell lands at each frame boundary — a transport
 * escort on the sealed bridge, never a transform. Cell identity is keyed to absolute arc
 * position so markers flow WITH the train. "DSD is just fast" — one quick cadence, no ladder.
 */
private fun DrawScope.drawDsdTrain(p0: Offset, p1: Offset, p2: Offset, p3: Offset, p: Float, dop: Boolean, cell: Float) {
    val s01 = (p1 - p0).getDistance()
    val s12 = (p2 - p1).getDistance()
    val s23 = (p3 - p2).getDistance()
    val total = (s01 + s12 + s23).coerceAtLeast(1f)
    val spacing = cell * 1.5f
    val scrollAbs = p * total * 5f                       // fast: five path-lengths per loop
    val kStart = ((scrollAbs - total) / spacing).toInt() - 2
    val kEnd = (scrollAbs / spacing).toInt() + 2
    for (k in kStart..kEnd) {
        val s = scrollAbs - k * spacing                  // cog → exit (forward)
        if (s < 0f || s > total) continue
        val pos = when {
            s < s01 -> { val t = s / s01.coerceAtLeast(1f); Offset(lerp(p0.x, p1.x, t), lerp(p0.y, p1.y, t)) }
            s < s01 + s12 -> { val t = (s - s01) / s12.coerceAtLeast(1f); Offset(lerp(p1.x, p2.x, t), lerp(p1.y, p2.y, t)) }
            else -> { val t = (s - s01 - s12) / s23.coerceAtLeast(1f); Offset(lerp(p2.x, p3.x, t), lerp(p2.y, p3.y, t)) }
        }
        if (dop && k % 14 == 0) {
            // Frame marker — alternating 05 / FA (two colours), a touch larger.
            val col = if ((k / 14) % 2 == 0) KindledApex else Color.White
            drawBitCell(pos.x, pos.y, cell * 1.12f, 1f, col)
        } else {
            drawBitCell(pos.x, pos.y, cell, 0.95f, WarmWhiteAccent)
        }
    }
}

/** One warm bit-cell — the same emissive rounded square the PCM word uses (halo + body + lit top). */
private fun DrawScope.drawBitCell(cx: Float, cy: Float, cell: Float, alpha: Float, color: Color) {
    val x = cx - cell / 2f; val y = cy - cell / 2f
    val radius = androidx.compose.ui.geometry.CornerRadius(cell * 0.24f)
    drawRoundRect(color.copy(alpha = alpha * 0.16f), Offset(x - cell * 0.14f, y - cell * 0.14f), Size(cell * 1.28f, cell * 1.28f), androidx.compose.ui.geometry.CornerRadius(cell * 0.42f))
    drawRoundRect(color.copy(alpha = alpha), Offset(x, y), Size(cell, cell), radius)
    drawRoundRect(Color.White.copy(alpha = alpha * 0.26f), Offset(x, y), Size(cell, cell * 0.34f), radius)
}

/**
 * DSP shaping — a bright processing bar sweeps across the float band during the DSP
 * window, trailing a raised-cosine "shaping" bump in the band envelope: the signal is
 * visibly being worked, not merely labelled.
 */
private fun DrawScope.drawDspShaping(cx: Float, cy: Float, width: Float, height: Float, p: Float) {
    val left = cx - width / 2f
    val t = ((p - DSP_S) / (DSP_E - DSP_S)).coerceIn(0f, 1f)
    val scanX = left + width * t
    val halfBump = width * 0.18f
    val bump = Path()
    val steps = 24
    for (i in 0..steps) {
        val tt = i / steps.toFloat()
        val x = left + width * tt
        val d = x - scanX
        val env = if (d > -halfBump && d < halfBump) 0.5f * (1f + cos((d / halfBump * PI).toDouble()).toFloat()) else 0f
        val y = cy - env * height * 0.5f
        if (i == 0) bump.moveTo(x, y) else bump.lineTo(x, y)
    }
    drawPath(bump, KindledApex.copy(alpha = 0.38f), style = Stroke(width = 1.4f))
    drawLine(KindledApex.copy(alpha = 0.55f), Offset(scanX, cy - height * 0.6f), Offset(scanX, cy + height * 0.6f), strokeWidth = 2f)
    drawCircle(WarmWhiteAccent.copy(alpha = 0.55f), 2f, Offset(scanX, cy))
}

/**
 * Sample grid — the signal carries its actual (scaled) sample density: ≈ rate ÷ 100
 * points riding ON the float wave. At common rates this is dense enough to read as a
 * stipple/smear (high-res files look richer); the magnifying glass resolves it. The
 * per-frame point list is capped so the stipple stays cheap — the lens shows the true
 * proportional grid.
 */
private fun DrawScope.drawSamplePoints(cx: Float, cy: Float, width: Float, height: Float, rateHz: Int, p: Float) {
    val n = (rateHz / 100).coerceIn(2, 1100)
    val left = cx - width / 2f
    val amp = height * 0.30f
    val scroll = p * 6.2832f * 2f
    val pts = ArrayList<Offset>(n)
    for (i in 0 until n) {
        val t = i / (n - 1f)
        val x = left + width * t
        val y = cy + amp * sin((t * 2.2f * 6.2832f + scroll).toDouble()).toFloat()
        pts.add(Offset(x, y))
    }
    drawPoints(pts, PointMode.Points, WarmWhiteAccent.copy(alpha = 0.50f), strokeWidth = 1.6f)
}

/**
 * The resample magnifying glass — an in-place lens that zooms in on the frozen float
 * wave, resolves the dense grid into countable sample dots, and over the middle of the
 * dwell shows the grid RE-PITCH: new samples materialise between the old (upsample) or
 * thin out (downsample), proportional to the real rate ratio. Same wave throughout —
 * only the sampling resolution changes.
 */
private fun DrawScope.drawResampleGlass(cx: Float, cy: Float, height: Float, dwell: Float, srcRate: Int, outRate: Int, p: Float) {
    // Zoom magnitude — trapezoid: in over [0,0.15], hold, out over [0.85,1].
    val zoom = when {
        dwell < 0.15f -> dwell / 0.15f
        dwell > 0.85f -> (1f - dwell) / 0.15f
        else -> 1f
    }.coerceIn(0f, 1f)
    if (zoom <= 0.01f) return
    val r = height * 2.6f * zoom
    val center = Offset(cx, cy)
    drawCircle(MatteBlack.copy(alpha = 0.62f * zoom), r, center)
    drawCircle(WarmWhiteAccent.copy(alpha = 0.55f * zoom), r, center, style = Stroke(width = 2.2f))
    drawLine(
        WarmWhiteAccent.copy(alpha = 0.5f * zoom),
        Offset(cx + r * 0.72f, cy + r * 0.72f), Offset(cx + r * 1.5f, cy + r * 1.5f), strokeWidth = 3.5f,
    )
    // Local dot count eases from the source grid to the output grid across the dwell middle.
    val mat = ((dwell - 0.4f) / 0.2f).coerceIn(0f, 1f)
    val srcDots = 8
    val outDots = (srcDots * outRate.toFloat() / srcRate).roundToInt().coerceIn(2, 40)
    val nLocal = lerp(srcDots.toFloat(), outDots.toFloat(), mat).roundToInt().coerceAtLeast(2)
    val amp = r * 0.5f
    clipPath(Path().apply { addOval(Rect(cx - r, cy - r, cx + r, cy + r)) }) {
        val slice = Path()
        val steps = 44
        for (i in 0..steps) {
            val t = i / steps.toFloat()
            val lx = cx - r + 2f * r * t
            val ly = cy + amp * sin((t * 3f * 6.2832f + p * 5f).toDouble()).toFloat()
            if (i == 0) slice.moveTo(lx, ly) else slice.lineTo(lx, ly)
        }
        drawPath(slice, WarmWhiteAccent.copy(alpha = 0.40f * zoom), style = Stroke(width = 1.6f))
        for (k in 0 until nLocal) {
            val t = (k + 0.5f) / nLocal
            val lx = cx - r + 2f * r * t
            val ly = cy + amp * sin((t * 3f * 6.2832f + p * 5f).toDouble()).toFloat()
            drawCircle(WarmWhiteAccent.copy(alpha = 0.92f * zoom), 2.6f, Offset(lx, ly))
        }
    }
}

/**
 * Float processing domain — the discrete cells dissolve into a continuous, flowing
 * signal. Rendered as overlapping luminous sine waves over a soft band: it reads as a
 * continuous real-valued signal (which float32 IS) rather than added resolution. Kept
 * abstract (several superimposed waves) so it never poses as an oscilloscope of the
 * actual track — schematic, not literal sample values. The flow IS the float.
 * The scrolling overlapping non-harmonic waves carry NO real sample values and are schematic ornament, not a literal waveform/throughput claim.
 */
private fun DrawScope.drawFuzz(cx: Float, cy: Float, width: Float, height: Float, p: Float, intensity: Float = 1f) {
    if (intensity <= 0.001f || width <= 0f) return
    val left = cx - width / 2f
    val k = intensity.coerceIn(0f, 1f)
    // Soft envelope band — the residual "fuzz" the waves swim through. Wave amplitude AND
    // alpha scale with [intensity], so the band swells out of / collapses back into the cells.
    drawRoundRect(
        brush = Brush.verticalGradient(
            0f to WarmWhiteAccent.copy(alpha = 0.04f * k),
            0.5f to WarmWhiteAccent.copy(alpha = 0.16f * k),
            1f to WarmWhiteAccent.copy(alpha = 0.04f * k),
        ),
        topLeft = Offset(left, cy - height / 2f),
        size = Size(width, height),
        cornerRadius = androidx.compose.ui.geometry.CornerRadius(height * 0.5f),
    )
    val scroll = p * 6.2832f * 2f
    fun wave(freq: Float, amp: Float, phase: Float, color: Color, sw: Float) {
        val path = Path()
        val steps = 30
        for (i in 0..steps) {
            val t = i / steps.toFloat()
            val x = left + width * t
            val y = cy + amp * k * sin((t * freq * 6.2832f + phase).toDouble()).toFloat()
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        drawPath(path, color.copy(alpha = color.alpha * 0.4f * k), style = Stroke(width = sw * 2.6f))  // glow
        drawPath(path, color.copy(alpha = color.alpha * k), style = Stroke(width = sw))
    }
    wave(2.2f, height * 0.30f, scroll, WarmWhiteAccent.copy(alpha = 0.55f), 1.6f)
    wave(3.3f, height * 0.18f, scroll * 1.4f + 1.7f, WarmWhiteAccent.copy(alpha = 0.30f), 1.2f)
    wave(1.4f, height * 0.36f, -scroll * 0.8f + 0.5f, KindledApex.copy(alpha = 0.20f), 1.2f)  // warm undertone
}

/** Honed = a TPDF shimmer raining INTO the cells; The Burr = a clean cutting-edge slice.
 *  [sweep]∈[0,1] drives the Burr slice position; defaults to the horizontal-Consignment
 *  QUANT window, but the descent passes its dwell fraction so the slice keys to the stop. */
private fun DrawScope.drawQuantizeFinish(
    cx: Float, cy: Float, width: Float, cell: Float, dither: Boolean, p: Float,
    sweep: Float = ((p - QUANT_S) / (QUANT_E - QUANT_S)).coerceIn(0f, 1f),
) {
    val left = cx - width / 2f
    if (dither) {
        // A warm sprinkle of fine TPDF noise falling into the row and mixing in.
        val n = 24
        for (k in 0 until n) {
            val fx = left + ((k * 0.61803f) % 1f) * width                // golden-ratio scatter
            val fall = (p * 6f + k * 0.37f) % 1f                          // staggered fall 0..1
            val fy = cy - cell * 1.4f + fall * cell * 2.0f
            val jitter = sin((p * 13f + k * 1.7f).toDouble()).toFloat()
            drawCircle(
                WarmWhiteAccent.copy(alpha = (1f - fall) * 0.5f),
                cell * (0.09f + 0.05f * (jitter * 0.5f + 0.5f)),
                Offset(fx, fy),
            )
        }
    } else {
        // The Burr — a hard bright slice sweeping across, a cutting edge shearing the low part.
        val t = sweep.coerceIn(0f, 1f)
        val sx = left + width * t
        drawLine(WarmWhiteAccent.copy(alpha = 0.85f), Offset(left, cy + cell * 0.7f), Offset(sx, cy + cell * 0.7f), strokeWidth = 2f)
        drawCircle(WarmWhiteAccent.copy(alpha = 0.9f), 2.2f, Offset(sx, cy + cell * 0.7f))   // the cutting edge
    }
}

/** Driver cog — canonical Now-Playing profile (warm tooth-ring + black bore + glyph). */
private fun DrawScope.drawDriverCog(cx: Float, cy: Float, outerR: Float, angle: Float, isPlaying: Boolean) {
    val toothDepth = outerR * 0.06f
    val innerR = outerR - 2f * toothDepth   // = outerR * 0.88f
    val path = buildCogPath(COG_TEETH, outerR, innerR)
    withTransform({ translate(cx, cy) }) {
        rotate(angle, Offset.Zero) {
            drawPath(path, WarmWhiteAccent.copy(alpha = 0.85f))
            drawCircle(Color.Black, innerR * 0.92f, Offset.Zero)
        }
        // Play/pause glyph — drawn outside rotation so it stays upright.
        val g = innerR * 0.45f
        val gc = WarmWhiteAccent.copy(alpha = 0.92f)
        if (isPlaying) {
            val barW = g * 0.34f; val barH = g * 1.1f; val gap = g * 0.40f
            drawRect(gc, Offset(-gap / 2f - barW, -barH / 2f), Size(barW, barH))
            drawRect(gc, Offset(gap / 2f, -barH / 2f), Size(barW, barH))
        } else {
            val nudge = g * 0.12f
            val tri = Path().apply {
                moveTo(-g * 0.5f + nudge, -g); lineTo(-g * 0.5f + nudge, g); lineTo(g * 0.92f + nudge, 0f); close()
            }
            drawPath(tri, gc)
        }
    }
}

/** Canonical cog tooth profile — mirrors TheMovement.buildGearPath / the Now-Playing cog. */
private fun buildCogPath(toothCount: Int, outerR: Float, innerR: Float): Path {
    val path = Path()
    val arc = (2.0 * PI / toothCount).toFloat()
    val half = arc * 0.35f
    var first = true
    for (i in 0 until toothCount) {
        val a = i * arc
        val pts = listOf(
            cos((a - half).toDouble()).toFloat() * innerR to sin((a - half).toDouble()).toFloat() * innerR,
            cos((a - half * 0.6f).toDouble()).toFloat() * outerR to sin((a - half * 0.6f).toDouble()).toFloat() * outerR,
            cos((a + half * 0.6f).toDouble()).toFloat() * outerR to sin((a + half * 0.6f).toDouble()).toFloat() * outerR,
            cos((a + half).toDouble()).toFloat() * innerR to sin((a + half).toDouble()).toFloat() * innerR,
        )
        pts.forEachIndexed { idx, (x, y) ->
            if (first) { path.moveTo(x, y); first = false }
            else if (idx == 0) path.lineTo(x, y) else path.lineTo(x, y)
        }
    }
    path.close()
    return path
}


private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t

/** Smooth ease-in-out (Hermite smoothstep) — graceful start and settle vs linear slide. */
private fun smooth(t: Float): Float = t.coerceIn(0f, 1f).let { it * it * (3f - 2f * it) }

/**
 * Line-speed profile: eases the whole line SLOWER beginning mid-descent (within the
 * resample window) and holds through the post-float transform stages (HEADROOM / DSP /
 * ZERO-PAD / DITHER) so those cards have time to breathe, then eases back up for the
 * pack-and-send. Phase-only — fires every session, not resample-conditional. Smooth at
 * both edges (no speed jerk).
 */
private fun postResampleSpeed(p: Float): Float {
    val lo = 0.58f; val hi = 0.80f; val ramp = 0.04f; val slow = 0.55f
    return when {
        p <= lo - ramp || p >= hi + ramp -> 1f
        p < lo + ramp -> 1f + (slow - 1f) * smooth((p - (lo - ramp)) / (2f * ramp))
        p > hi - ramp -> slow + (1f - slow) * smooth((p - (hi - ramp)) / (2f * ramp))
        else -> slow
    }
}

/** Triangular fade over [start,end]; if [hold], stays at full alpha after the rise. */
private fun windowAlpha(p: Float, start: Float, end: Float, fade: Float = 0.035f, hold: Boolean = false): Float {
    if (p < start || p > end) return 0f
    val rise = ((p - start) / fade).coerceIn(0f, 1f)
    if (hold) return rise
    val fall = ((end - p) / fade).coerceIn(0f, 1f)
    return min(rise, fall)
}

private fun khz(rateHz: Int): String {
    val k = rateHz / 1000.0
    return if (k == k.toLong().toDouble()) "${k.toLong()} kHz" else "%.1f kHz".format(k)
}

private fun fmtDb(db: Float?): String {
    if (db == null) return "—"
    return "${formatDb(db, decimals = if (db % 1f == 0f) 0 else 1)} dB"
}

private fun fmtMs(ms: Long): String {
    val s = (ms / 1000L).coerceAtLeast(0L)
    return "%d:%02d".format(s / 60L, s % 60L)
}

// THE WITNESSED DESCENT — the VERTICAL mechanism
// The signal descends from the source/decoder at the top to the DAC at the bottom, where
// the USB port physically is. Reuses the play cog, the watch-plate backdrop, the bit-cells,
// the sparks; re-lays the choreography vertically. Layout: the static skeleton
// (cog top-centre, source/decoder lower-left, the shaft + levels, the funnel, the DAC
// circuit-board).

private class DescentGeo(
    val w: Float, val h: Float,
    val cogCx: Float, val cogCy: Float, val cogR: Float,
    val srcCx: Float, val srcCy: Float, val srcR: Float,
    val boxLeft: Float, val boxTop: Float, val boxRight: Float, val boxBottom: Float,
    val feedY: Float,
    val shaftCx: Float, val shaftHalf: Float, val shaftTop: Float, val shaftBottom: Float,
    val dacCx: Float, val dacTop: Float, val dacW: Float, val dacH: Float,
    val rollerR: Float, val edge: Float,
)

private fun computeDescentGeo(w: Float, h: Float, pad: Float): DescentGeo {
    val cogR = (w * 0.105f).coerceAtMost(h * 0.07f)
    val cogCx = w * 0.5f
    val cogCy = pad + cogR
    val rollerR = cogR * 0.22f
    val edge = rollerR * 0.62f

    // The central shaft — WIDE (sized to seat a 32-bit word), CENTRED. The feed runs symmetric
    // across this centre so the elevator and the funnel split clean down the middle.
    val shaftCx = w * 0.5f
    val shaftHalf = w * 0.32f
    val feedY = cogCy + cogR * 1.45f

    // The decoder cog sits at the feed's LEFT end (= the shaft's left edge); the source factory
    // is pushed further to the LEFT of it.
    val srcR = cogR * 0.5f
    val srcCx = shaftCx - shaftHalf
    val srcCy = feedY
    val boxH = cogR * 1.55f
    val boxLeft = pad
    val boxRight = srcCx - srcR * 0.6f
    val boxTop = feedY - boxH / 2f
    val boxBottom = feedY + boxH / 2f

    val shaftTop = feedY + cogR * 1.1f

    // The DAC circuit-board — flush to the bottom (where the USB port is, at the nav border).
    val dacW = w * 0.62f
    val dacH = cogR * 1.5f
    val dacTop = h - dacH
    val dacCx = w * 0.5f
    val shaftBottom = dacTop - cogR * 1.4f          // funnel gap above the board

    return DescentGeo(
        w, h, cogCx, cogCy, cogR, srcCx, srcCy, srcR,
        boxLeft, boxTop, boxRight, boxBottom, feedY,
        shaftCx, shaftHalf, shaftTop, shaftBottom,
        dacCx, dacTop, dacW, dacH, rollerR, edge,
    )
}

/**
 * The Witnessed Descent — vertical mechanism.
 * Reuses the play cog, the watch-plate backdrop, the sparks. Same
 * signature as [TheConsignment] so it swaps cleanly in the Annex.
 */
@Composable
fun TheDescent(
    reel: ConsignmentReel?,
    isPlaying: Boolean,
    positionMs: Long,
    durationMs: Long,
    onPlayPause: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val voxDims = LocalVoxDimensions.current
    val reduceMotion = rememberReduceMotion()

    val cogAngle = remember { mutableFloatStateOf(0f) }
    val phase = remember { mutableFloatStateOf(0f) }
    val velocity = remember { mutableFloatStateOf(if (isPlaying) 1f else 0f) }

    LaunchedEffect(isPlaying, reduceMotion) {
        if (reduceMotion) return@LaunchedEffect
        val target = if (isPlaying) 1f else 0f
        var last = 0L
        while (isPlaying || velocity.floatValue > 0.001f) {
            withInfiniteAnimationFrameNanos { nanos ->
                if (last != 0L) {
                    val dt = (nanos - last) / 1_000_000_000f
                    val v = velocity.floatValue
                    velocity.floatValue = when {
                        v < target -> min(v + ACCEL_PER_SEC * dt, target)
                        v > target -> maxOf(v - ACCEL_PER_SEC * dt, target)
                        else -> v
                    }
                    val eased = velocity.floatValue * velocity.floatValue
                    cogAngle.floatValue += dt * COG_DEG_PER_SEC * eased
                    phase.floatValue = (phase.floatValue + dt / DESCENT_CYCLE_SECONDS * eased) % 1f
                }
                last = nanos
            }
        }
        if (!isPlaying) velocity.floatValue = 0f
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Spacer(modifier = Modifier.height(voxDims.spacerSm))

        // Duration readout — above the cog, centred.
        Row(horizontalArrangement = Arrangement.Center, modifier = Modifier.fillMaxWidth()) {
            Text(
                text = buildString {
                    append(fmtMs(positionMs)); append(" / ")
                    append(if (durationMs > 0L) fmtMs(durationMs) else "--:--")
                },
                style = MaterialTheme.typography.bodySmall,
                color = DimWhite,
            )
        }

        Spacer(modifier = Modifier.height(voxDims.spacerXs))

        BoxWithConstraints(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .fillMaxWidth()
                .height(voxDims.cogOrnamentSize * 5.0f),
        ) {
            val density = LocalDensity.current
            val wPx = constraints.maxWidth.toFloat()
            val hPx = constraints.maxHeight.toFloat()
            val geo = remember(wPx, hPx) {
                with(density) { computeDescentGeo(wPx, hPx, voxDims.spacerSm.toPx()) }
            }
            val bg = remember(geo) { buildBackgroundMovement(geo.cogCx, geo.cogCy, geo.cogR, geo.w, geo.h) }
            val levels = remember(reel, geo) { descentLevels(reel, geo) }

            // Friction sparks — the same sparse trickle, scattered across the cog + gears while it spins.
            val sparks = remember { mutableListOf<Spark>() }
            val sparkFrame = remember { mutableIntStateOf(0) }
            val emitters = remember(geo, bg) {
                buildList {
                    add(floatArrayOf(geo.cogCx, geo.cogCy, geo.cogR))
                    for (g in bg.gears) add(floatArrayOf(g.cx, g.cy, g.outerR))
                }
            }
            LaunchedEffect(geo, isPlaying, reduceMotion) {
                if (reduceMotion) return@LaunchedEffect
                sparks.clear()
                val dt = 0.016f
                val gravity = geo.cogR * 30f
                while (isPlaying || sparks.isNotEmpty()) {
                    kotlinx.coroutines.delay(16L)
                    if (isPlaying && velocity.floatValue > 0.05f && Math.random() < 0.035) {
                        val e = emitters[(Math.random() * emitters.size).toInt().coerceIn(0, emitters.lastIndex)]
                        val ang = Math.random().toFloat() * (Math.PI.toFloat() * 2f)
                        val px = e[0] + cos(ang) * e[2]
                        val py = e[1] + sin(ang) * e[2]
                        val speed = geo.cogR * (3f + Math.random().toFloat() * 6f)
                        val tangent = ang + Math.PI.toFloat() / 2f + (Math.random().toFloat() - 0.5f) * 0.9f
                        sparks.add(
                            Spark(px, py, cos(tangent) * speed, sin(tangent) * speed - geo.cogR * 2f, 1f, 0.4f + Math.random().toFloat() * 0.4f, geo.cogR * (0.05f + Math.random().toFloat() * 0.05f)),
                        )
                    }
                    val it = sparks.iterator()
                    while (it.hasNext()) {
                        val s = it.next()
                        s.vy += gravity * dt; s.x += s.vx * dt; s.y += s.vy * dt
                        s.life -= dt / s.maxLife
                        if (s.life <= 0f) it.remove()
                    }
                    sparkFrame.intValue++
                }
                if (!isPlaying) velocity.floatValue = 0f
            }

            Canvas(modifier = Modifier.fillMaxSize()) {
                val ang = if (reduceMotion) 0f else cogAngle.floatValue
                val p = if (reduceMotion) 0.5f else phase.floatValue
                drawDescent(this, geo, bg, ang, isPlaying, p, reel, levels)
            }

            // Spark overlay.
            Canvas(modifier = Modifier.fillMaxSize()) {
                sparkFrame.intValue
                for (s in sparks) {
                    val a = s.life.coerceIn(0f, 1f)
                    if (a <= 0f) continue
                    drawCircle(KindledApex.copy(alpha = a), s.size, Offset(s.x, s.y))
                    drawCircle(WarmWhiteAccent.copy(alpha = (a * 0.9f).coerceAtMost(1f)), s.size * 0.5f, Offset(s.x, s.y))
                }
            }

            // Tap target — the play cog (the play/pause control).
            val cogRDp = with(density) { geo.cogR.toDp() }
            val cogCxDp = with(density) { geo.cogCx.toDp() }
            val cogCyDp = with(density) { geo.cogCy.toDp() }
            Box(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .offset(x = cogCxDp - cogRDp, y = cogCyDp - cogRDp)
                    .size(cogRDp * 2)
                    .clip(CircleShape)
                    .clickable(onClick = onPlayPause)
                    .minimumInteractiveComponentSize()
                    .semantics { role = Role.Button },
            )

            // ── Captions — ALL centred; each fades in/out with its stage, anchored to the same
            //    geometry as the canvas. Reuses the horizontal Consignment's copy + ReelLabel. ──
            if (reel != null) {
                val labelHPx = with(density) { 16.dp.toPx() }
                val pNow = if (reduceMotion) 0.5f else phase.floatValue
                val steadyA = if (reduceMotion) 0.85f else velocity.floatValue.coerceIn(0f, 1f)   // pipe captions: steady, fade with playback
                fun capAlpha(start: Float, end: Float, fade: Float = 0.04f) =
                    if (reduceMotion) 0.85f else windowAlpha(pNow, start, end, fade)
                fun yOff(yPx: Float) = (yPx - labelHPx / 2f).roundToInt()

                when {
                    reel.kind.usesElevator() && levels.isNotEmpty() -> {
                        val rowH = if (levels.size >= 2) levels[1].y - levels[0].y else geo.cogR
                        val packY = levels.last().y
                        val n = levels.size
                        // Captions are timed to the ACTUAL descent: decimated runs from p=0 (continuous),
                        // PCM transform from DESC_START. Using the wrong start mistimes every caption.
                        val dStart = if (reel.kind == ReelKind.DsdDecimated) 0f else DESC_START

                        // SOURCE — beneath the feed, while the bits roll out. Decimated shows the DSD torrent.
                        val sourceText = if (reel.kind == ReelKind.DsdDecimated)
                            "${dsdLabel(reel.dsdRateHz)} · DSD → PCM"
                        else "SOURCE · ${reel.sourceBits}-BIT · ${khz(reel.sourceRateHz)}"
                        ReelLabel(
                            text = sourceText,
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .offset { IntOffset(0, yOff(geo.feedY + geo.cogR * 0.5f)) }
                                .graphicsLayer { alpha = capAlpha(0.01f, DESC_RIDE_END + 0.05f, fade = 0.05f) },
                        )

                        // Per-stage captions — FLOAT one row above its bits; succeeding stages in the
                        // PRECEDING level's (now-vacated) row, so the caption never overlaps live cargo.
                        levels.forEachIndexed { k, lv ->
                            val text = descentLevelLabel(lv, reel) ?: return@forEachIndexed
                            val labelY = if (k == 0) levels[0].y - rowH else levels[k - 1].y
                            val (enterP, leaveP) = levelDwellWindow(k, n, dStart)
                            ReelLabel(
                                text = text,
                                emphasis = true,
                                smaller = text.startsWith("ZERO-PAD"),   // the longest caption — shrink to fit
                                modifier = Modifier
                                    .align(Alignment.TopCenter)
                                    .offset { IntOffset(0, yOff(labelY)) }
                                    .graphicsLayer { alpha = capAlpha(enterP - 0.01f, leaveP) },
                            )
                        }

                        // TARGET OUTPUT — beneath the pre-staged packaging, standing from the first frame.
                        ReelLabel(
                            text = "TARGET OUTPUT · ${reel.outputBits}-BIT · ${khz(reel.outputRateHz)}",
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .offset { IntOffset(0, yOff(packY + geo.cogR * 0.55f)) }
                                .graphicsLayer { alpha = capAlpha(0.02f, DESC_END, fade = 0.05f) },
                        )
                        // The clamp confession (the descent's stage labels are one-line and full): its own line
                        // beneath TARGET OUTPUT, standing as long as it does.
                        clampedLine(reel)?.let { clamp ->
                            ReelLabel(
                                text = clamp,
                                modifier = Modifier
                                    .align(Alignment.TopCenter)
                                    .offset { IntOffset(0, yOff(packY + geo.cogR * 0.55f + labelHPx)) }
                                    .graphicsLayer { alpha = capAlpha(0.02f, DESC_END, fade = 0.05f) },
                            )
                        }
                    }

                    reel.kind == ReelKind.DsdNative || reel.kind == ReelKind.DsdDop -> {
                        // ONE steady label for the DSD train — rate + transport, like the horizontal line.
                        val transport = if (reel.kind == ReelKind.DsdDop) "DoP · 1-BIT IN PCM" else "NATIVE · DIRECT 1-BIT"
                        ReelLabel(
                            text = "${dsdLabel(reel.dsdRateHz)} · $transport",
                            emphasis = true,
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .offset { IntOffset(0, yOff(geo.feedY + geo.cogR * 0.5f)) }
                                .graphicsLayer { alpha = steadyA },
                        )
                        if (reel.kind == ReelKind.DsdDop) {
                            // A wrapped side annotation in the left gutter — clear of the arms + train.
                            // Width is PROPORTIONAL (scales across screen classes) and ≥ the longest word
                            // so it wraps at spaces, never mid-word, and never dominates a Compact panel.
                            ReelLabel(
                                text = "05 / FA MARKERS INSERTED",
                                maxLines = 3,
                                modifier = Modifier
                                    .align(Alignment.TopStart)
                                    .width(with(density) { (geo.cogR * 2.4f).toDp() })
                                    .offset { IntOffset((geo.edge * 2f).roundToInt(), yOff(lerp(geo.feedY, geo.dacTop, 0.5f) - geo.cogR * 0.5f)) }
                                    .graphicsLayer { alpha = steadyA },
                            )
                        }
                    }

                    reel.kind == ReelKind.Bypass -> {
                        // SOURCE == TARGET (the bit-perfect identity), with the witness in the middle.
                        ReelLabel(
                            text = "SOURCE · ${reel.sourceBits}-BIT · ${khz(reel.sourceRateHz)}",
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .offset { IntOffset(0, yOff(geo.feedY + geo.cogR * 0.5f)) }
                                .graphicsLayer { alpha = steadyA },
                        )
                        ReelLabel(
                            text = "BIT-PERFECT · BITS PASS AS WITNESSED",
                            emphasis = true,
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .offset { IntOffset(0, yOff(lerp(geo.feedY, geo.dacTop, 0.5f))) }
                                .graphicsLayer { alpha = steadyA },
                        )
                        clampedLine(reel)?.let { clamp ->
                            ReelLabel(
                                text = clamp,
                                modifier = Modifier
                                    .align(Alignment.TopCenter)
                                    .offset { IntOffset(0, yOff(lerp(geo.feedY, geo.dacTop, 0.5f) + labelHPx)) }
                                    .graphicsLayer { alpha = steadyA },
                            )
                        }
                        ReelLabel(
                            text = "TARGET OUTPUT · ${reel.outputBits}-BIT · ${khz(reel.outputRateHz)}",
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .offset { IntOffset(0, yOff(geo.dacTop - geo.cogR * 0.35f)) }
                                .graphicsLayer { alpha = steadyA },
                        )
                    }
                }
            }
        }

    }
}

private fun drawDescent(
    scope: DrawScope,
    geo: DescentGeo,
    bg: BackgroundMovement,
    cogAngle: Float,
    isPlaying: Boolean,
    phase: Float,
    reel: ConsignmentReel?,
    levels: List<DescentLevel>,
) = with(scope) {
    // BIT_PERFECT / DSD-native / DoP = the bits pass untouched: the processing machinery is
    // de-instantiated (dead), and the elevator shaft reforms into a single straight pipe.
    val pipe = reel != null && reel.kind.isBypass()

    // The exposed movement — frozen + extra-dimmed for the pipe reels (dead processing).
    drawBackgroundMovement(bg, if (pipe) 0f else cogAngle, dim = if (pipe) 0.4f else 1f)

    if (!pipe) {
        // The shaft + funnel (the structure the elevator cargo descends).
        drawShaft(geo)
        // Level shelves at the ACTIVE stops only (data-driven; a stage that didn't run gets no shelf).
        for (lv in levels) {
            drawLine(DimWhite.copy(alpha = 0.10f), Offset(geo.shaftCx - geo.shaftHalf, lv.y), Offset(geo.shaftCx + geo.shaftHalf, lv.y), strokeWidth = 1f)
        }
    }
    // The source + decoder (lower-left) feeding the shaft/pipe.
    drawSourceDecoder(geo, cogAngle)
    // The DAC circuit-board at the bottom.
    drawDacBoard(geo)

    // The descending cargo. Elevator (Transform / DSD-decimated) = stops at levels; pipe = straight flow.
    if (reel != null && reel.kind.usesElevator()) {
        drawTransformDescent(geo, phase, reel, levels)
    } else if (pipe) {
        drawPipeDescent(geo, phase, reel!!)
    }

    // Soft warm bloom + the driver cog (top-centre; the line's light source).
    val bloomR = geo.cogR * 2.7f
    drawCircle(
        brush = Brush.radialGradient(
            0f to WarmWhiteAccent.copy(alpha = if (isPlaying) 0.15f else 0.06f),
            0.55f to WarmWhiteAccent.copy(alpha = if (isPlaying) 0.05f else 0.02f),
            1f to Color.Transparent,
            center = Offset(geo.cogCx, geo.cogCy),
            radius = bloomR,
        ),
        radius = bloomR, center = Offset(geo.cogCx, geo.cogCy),
    )
    drawDriverCog(geo.cogCx, geo.cogCy, geo.cogR, cogAngle, isPlaying)
}

/** Source + decoder — a factory box (lower-left), its cog meshing toward the play cog, and a
 *  feed conveyor carrying the bits out to the shaft. */
private fun DrawScope.drawSourceDecoder(geo: DescentGeo, cogAngle: Float) {
    val boxColor = DimWhite.copy(alpha = 0.34f)
    drawRoundRect(
        color = boxColor,
        topLeft = Offset(geo.boxLeft, geo.boxTop),
        size = Size(geo.boxRight - geo.boxLeft, geo.boxBottom - geo.boxTop),
        cornerRadius = androidx.compose.ui.geometry.CornerRadius(geo.cogR * 0.18f),
        style = Stroke(width = 1.6f),
    )
    // Internal detail — stacked "decoder" shelves + a faintly-lit window.
    val innerL = geo.boxLeft + geo.cogR * 0.3f
    val innerR = geo.boxRight - geo.cogR * 0.3f
    for (i in 1..2) {
        val y = lerp(geo.boxTop, geo.boxBottom, i / 3f)
        drawLine(DimWhite.copy(alpha = 0.18f), Offset(innerL, y), Offset(innerR, y), strokeWidth = 1f)
    }
    drawRoundRect(
        WarmWhiteAccent.copy(alpha = 0.12f),
        Offset(innerL, geo.boxTop + geo.cogR * 0.25f),
        Size((innerR - innerL) * 0.4f, geo.cogR * 0.4f),
        androidx.compose.ui.geometry.CornerRadius(geo.cogR * 0.1f),
    )
    // The decoder cog at the box's top-right — geared, spins off the play cog.
    val srcAngle = -cogAngle * (geo.cogR / geo.srcR)
    withTransform({ translate(geo.srcCx, geo.srcCy); rotate(srcAngle, Offset.Zero) }) {
        drawPath(buildCogPath(11, geo.srcR, geo.srcR * 0.86f), DimWhite.copy(alpha = 0.4f), style = Stroke(width = 1.4f))
        drawCircle(DimWhite.copy(alpha = 0.3f), geo.srcR * 0.5f, Offset.Zero, style = Stroke(width = 1f))
    }
    // A drive belt from the play cog down to the decoder cog (the visible power path).
    drawLine(WarmWhiteAccent.copy(alpha = 0.22f), Offset(geo.cogCx, geo.cogCy), Offset(geo.srcCx, geo.srcCy), strokeWidth = 1.2f)
    // The feed conveyor — runs symmetric across the shaft centre (left edge → right edge), so
    // the word seats centred and the elevator/funnel split clean down the middle.
    drawConveyor(geo.srcCx, geo.feedY, geo.shaftCx + geo.shaftHalf, DimWhite.copy(alpha = 0.18f), 0f, geo.rollerR, leftRoller = true)
}

/** The shaft — twin vertical rails the elevator descends, faint level shelves, and the funnel
 *  mouth above the DAC. */
private fun DrawScope.drawShaft(geo: DescentGeo) {
    val rail = DimWhite.copy(alpha = 0.16f)
    val lx = geo.shaftCx - geo.shaftHalf
    val rx = geo.shaftCx + geo.shaftHalf
    drawLine(rail, Offset(lx, geo.shaftTop), Offset(lx, geo.shaftBottom), strokeWidth = 1.5f)
    drawLine(rail, Offset(rx, geo.shaftTop), Offset(rx, geo.shaftBottom), strokeWidth = 1.5f)
    // The funnel mouth above the DAC.
    val funnelBotHalf = geo.dacW * 0.12f
    drawLine(rail, Offset(lx, geo.shaftBottom), Offset(geo.shaftCx - funnelBotHalf, geo.dacTop), strokeWidth = 1.4f)
    drawLine(rail, Offset(rx, geo.shaftBottom), Offset(geo.shaftCx + funnelBotHalf, geo.dacTop), strokeWidth = 1.4f)
}

/** The DAC — a circuit-board at the bottom (where the USB port is): substrate, traces, pads,
 *  a central IC. The cascade will land on its top-edge pads. */
private fun DrawScope.drawDacBoard(geo: DescentGeo) {
    val l = geo.dacCx - geo.dacW / 2f
    val t = geo.dacTop
    val r = geo.dacCx + geo.dacW / 2f
    val b = geo.dacTop + geo.dacH
    drawRoundRect(
        GraphiteMetal.copy(alpha = 0.5f),
        Offset(l, t), Size(geo.dacW, geo.dacH),
        androidx.compose.ui.geometry.CornerRadius(geo.cogR * 0.16f),
    )
    drawRoundRect(
        WarmWhiteAccent.copy(alpha = 0.35f),
        Offset(l, t), Size(geo.dacW, geo.dacH),
        androidx.compose.ui.geometry.CornerRadius(geo.cogR * 0.16f),
        style = Stroke(width = 1.6f),
    )
    val trace = KindledApex.copy(alpha = 0.4f)
    for (i in 1..3) {
        val y = lerp(t, b, i / 4f)
        drawLine(trace, Offset(l + geo.cogR * 0.3f, y), Offset(r - geo.cogR * 0.3f, y), strokeWidth = 1f)
    }
    // Central IC.
    val icW = geo.dacW * 0.3f; val icH = geo.dacH * 0.4f
    val icL = geo.dacCx - icW / 2f; val icT = t + (geo.dacH - icH) / 2f
    drawRoundRect(MatteBlack.copy(alpha = 0.7f), Offset(icL, icT), Size(icW, icH), androidx.compose.ui.geometry.CornerRadius(geo.cogR * 0.08f))
    drawRoundRect(WarmWhiteAccent.copy(alpha = 0.45f), Offset(icL, icT), Size(icW, icH), androidx.compose.ui.geometry.CornerRadius(geo.cogR * 0.08f), style = Stroke(width = 1.2f))
    val pins = 5
    for (i in 0 until pins) {
        val px = lerp(icL, icL + icW, (i + 0.5f) / pins)
        drawLine(trace, Offset(px, icT), Offset(px, icT - geo.cogR * 0.18f), strokeWidth = 1f)
        drawLine(trace, Offset(px, icT + icH), Offset(px, icT + icH + geo.cogR * 0.18f), strokeWidth = 1f)
    }
    // Solder pads along the top edge (where the cascade lands).
    for (i in 0 until 6) {
        val px = lerp(l + geo.cogR * 0.4f, r - geo.cogR * 0.4f, i / 5f)
        drawCircle(KindledApex.copy(alpha = 0.5f), 2.4f, Offset(px, t + geo.cogR * 0.18f))
    }
}

/** What the arms DO at a given stop — drives the per-level cargo transform. */
private enum class DescentLevelKind { DECIMATE, FLOAT, RESAMPLE, DSP, QUANTIZE, PACKAGE }

/** A descent stop: its Y on the shaft + the transform the arms perform there. */
private class DescentLevel(val y: Float, val kind: DescentLevelKind)

/** The active descent stops (data-driven), top→bottom. PCM transform: FLOAT (always) · [RESAMPLE] ·
 *  [DSP] · [QUANTIZE] · PACKAGE. DSD-decimated prepends DECIMATE: DECIMATE · FLOAT · [RESAMPLE] ·
 *  [DSP] · [QUANTIZE] · PACKAGE. Y-positions distributed down the shaft; PACKAGE at the bottom.
 *  Empty for non-ELEVATOR reels (Bypass / DsdNative / DsdDop — those get the straight pipe). */
private fun descentLevels(reel: ConsignmentReel?, geo: DescentGeo): List<DescentLevel> {
    if (reel == null || !reel.kind.usesElevator()) return emptyList()
    val decimated = reel.kind == ReelKind.DsdDecimated
    val kinds = buildList {
        // Decimated: DECIMATE (density-collapse glass, DSD→PCM rate) FIRST, then the decimated PCM
        // enters the float32 domain just like any transform — so FLOAT follows. PCM transform lifts
        // straight to FLOAT.
        if (decimated) add(DescentLevelKind.DECIMATE)
        add(DescentLevelKind.FLOAT)
        if (reel.resample) add(DescentLevelKind.RESAMPLE)                       // decimated: the two-stage final resample
        if (reel.eqOwnsHeadroom || reel.headroomApplied || reel.otherDsp) add(DescentLevelKind.DSP)
        if (reel.dither || reel.shear || reel.pad) add(DescentLevelKind.QUANTIZE)
        add(DescentLevelKind.PACKAGE)                                           // always — the bottom seating
    }
    val n = kinds.size
    return kinds.mapIndexed { i, k ->
        DescentLevel(lerp(geo.shaftTop + geo.cogR * 0.6f, geo.shaftBottom, (i + 1f) / n), k)
    }
}

/** The caption for a descent stop — reuses the horizontal Consignment's exact stage copy.
 *  PACKAGE has no inline caption (TARGET OUTPUT is rendered beneath the packaging instead). */
private fun descentLevelLabel(level: DescentLevel, reel: ConsignmentReel): String? = when (level.kind) {
    DescentLevelKind.DECIMATE ->
        "DECIMATE · ${dsdLabel(reel.dsdRateHz)} → ${khz(reel.dsdIntermediateRateHz ?: reel.outputRateHz)}"
    DescentLevelKind.FLOAT -> "FLOAT32 · PROCESSING DOMAIN"
    DescentLevelKind.RESAMPLE ->
        // Decimated two-stage: the final resample runs intermediate → output, not source → output.
        if (reel.kind == ReelKind.DsdDecimated)
            "RESAMPLE · ${khz(reel.dsdIntermediateRateHz ?: reel.outputRateHz)} → ${khz(reel.outputRateHz)}"
        else "RESAMPLE · ${khz(reel.sourceRateHz)} → ${khz(reel.outputRateHz)}"
    DescentLevelKind.DSP -> when {
        reel.eqOwnsHeadroom -> "DSP · EQ OWNS HEADROOM"
        reel.headroomApplied -> "HEADROOM · ${fmtDb(reel.headroomDb)}"
        else -> "DSP · SIGNAL PATH"
    }
    DescentLevelKind.QUANTIZE -> when {
        reel.dither -> "DITHER · TPDF"
        reel.shear -> "QUANTIZE · NO DITHER"
        reel.pad -> "ZERO-PAD · ${reel.outputBits}-BIT CONTAINER"
        else -> null
    }
    DescentLevelKind.PACKAGE -> null
}

/** The phase window during which the elevator DWELLS at level [k] of [n] — the caption fades in as
 *  the cargo arrives and out as it leaves. [dStart] is the phase the descent begins (DESC_START for
 *  PCM transform, 0 for the continuous decimated reel).
 *  LOCKSTEP: this re-derives the same travel/dwell partition as [descentState] from DESC_TRAVEL_FRAC
 *  and n. The two are independent computations of ONE cadence — caption timing here, cargo motion
 *  there. Retune one and you MUST retune the other, or captions drift off their stage. */
private fun levelDwellWindow(k: Int, n: Int, dStart: Float): Pair<Float, Float> {
    val span = DESC_END - dStart
    val enterP = dStart + ((k + DESC_TRAVEL_FRAC) / n) * span
    val leaveP = dStart + ((k + 1f) / n) * span
    return enterP to leaveP
}

/** Elevator state for descent progress [t]∈[0,1]: stop-and-go (travel to each level, dwell, repeat).
 *  dwellFrac ∈ (0,1] while paused at a level (the arms work), 0 during travel.
 *  LOCKSTEP: the travel/dwell partition here (DESC_TRAVEL_FRAC, per-level allotment) MUST stay in
 *  sync with [levelDwellWindow], which re-derives the same split for caption timing. */
private class DescentState(val y: Float, val levelIdx: Int, val dwellFrac: Float)

private fun descentState(t: Float, startY: Float, levels: List<DescentLevel>): DescentState {
    val n = levels.size
    if (n == 0) return DescentState(startY, -1, 0f)
    val travelFrac = DESC_TRAVEL_FRAC            // travel is short; the dwell (rest) is long
    val perLevel = 1f / n
    val raw = t / perLevel
    val levelIdx = raw.toInt().coerceIn(0, n - 1)
    val local = (raw - levelIdx).coerceIn(0f, 1f)   // [0,1] within this level's allotment
    val prevY = if (levelIdx == 0) startY else levels[levelIdx - 1].y
    val curY = levels[levelIdx].y
    return if (local < travelFrac) {
        DescentState(lerp(prevY, curY, smooth(local / travelFrac)), levelIdx, 0f)
    } else {
        DescentState(curY, levelIdx, ((local - travelFrac) / (1f - travelFrac)).coerceIn(0f, 1f))
    }
}

/** A chunky industrial articulated arm sliding in from a shaft edge to work the car: a bolted base
 *  mount, a thick upper arm + forearm with highlighted edges, prominent shoulder/elbow joints, and a
 *  two-prong gripper tool head sparking at the weld. [extend]∈[0,1] reaches it toward the piece;
 *  [unit] sizes it (= cogR). */
private fun DrawScope.drawRobotArm(baseX: Float, baseY: Float, tipX: Float, tipY: Float, extend: Float, spark: Float, unit: Float) {
    val metal = GraphiteMetal.copy(alpha = 0.82f)
    val hi = WarmWhiteAccent.copy(alpha = 0.45f)
    val joint = DimWhite.copy(alpha = 0.66f)
    val side = if (tipX >= baseX) 1f else -1f
    val rad = androidx.compose.ui.geometry.CornerRadius(unit * 0.06f)

    // Parked (folded) at reach 0.16; reaches the piece at full extend. Always rendered.
    val reach = lerp(0.16f, 1f, extend.coerceIn(0f, 1f))
    val ex = lerp(baseX, tipX, reach)
    val ey = lerp(baseY, tipY, reach)
    val dxv = ex - baseX
    val adx = if (dxv < 0f) -dxv else dxv
    val mx = (baseX + ex) / 2f
    val my = (baseY + ey) / 2f - (adx * 0.30f + unit * 0.22f)   // elbow bows up over the piece

    // Bolted base mount, anchored at the shaft edge, facing inward.
    val bw = unit * 0.46f; val bh = unit * 0.36f
    val bx = if (side > 0f) baseX else baseX - bw
    drawRoundRect(metal, Offset(bx, baseY - bh / 2f), Size(bw, bh), rad)
    drawRoundRect(joint, Offset(bx, baseY - bh / 2f), Size(bw, bh), rad, style = Stroke(width = 1.3f))
    drawCircle(joint, unit * 0.05f, Offset(bx + bw * 0.5f, baseY - bh * 0.3f))   // mount bolt
    drawCircle(joint, unit * 0.05f, Offset(bx + bw * 0.5f, baseY + bh * 0.3f))

    // Upper arm (shoulder → elbow) + forearm (elbow → tool), thick with a lit edge.
    drawLine(metal, Offset(baseX, baseY), Offset(mx, my), strokeWidth = unit * 0.15f)
    drawLine(hi, Offset(baseX, baseY), Offset(mx, my), strokeWidth = unit * 0.04f)
    drawLine(metal, Offset(mx, my), Offset(ex, ey), strokeWidth = unit * 0.11f)
    drawLine(hi, Offset(mx, my), Offset(ex, ey), strokeWidth = unit * 0.03f)

    // Joints.
    drawCircle(metal, unit * 0.14f, Offset(baseX, baseY)); drawCircle(joint, unit * 0.14f, Offset(baseX, baseY), style = Stroke(width = 1.5f))
    drawCircle(metal, unit * 0.11f, Offset(mx, my)); drawCircle(joint, unit * 0.11f, Offset(mx, my), style = Stroke(width = 1.3f))

    // Gripper tool head — a wrist block + two prongs at the weld point.
    val tdx = ex - mx; val tdy = ey - my
    val tl = sqrt(tdx * tdx + tdy * tdy).coerceAtLeast(1f)
    val ux = tdx / tl; val uy = tdy / tl
    val pxp = -uy; val pyp = ux
    val prong = unit * 0.16f
    drawCircle(metal, unit * 0.085f, Offset(ex, ey))
    drawLine(WarmWhiteAccent.copy(alpha = 0.7f), Offset(ex, ey), Offset(ex + ux * prong + pxp * prong * 0.5f, ey + uy * prong + pyp * prong * 0.5f), strokeWidth = unit * 0.045f)
    drawLine(WarmWhiteAccent.copy(alpha = 0.7f), Offset(ex, ey), Offset(ex + ux * prong - pxp * prong * 0.5f, ey + uy * prong - pyp * prong * 0.5f), strokeWidth = unit * 0.045f)

    // Working glow + sparks at the weld — a warm bloom that swells with the work intensity.
    if (spark > 0.05f) {
        val glowR = unit * (0.42f + 0.22f * spark)
        drawCircle(
            brush = Brush.radialGradient(
                0f to KindledApex.copy(alpha = 0.55f * spark),
                0.4f to WarmWhiteAccent.copy(alpha = 0.30f * spark),
                1f to Color.Transparent,
                center = Offset(ex, ey), radius = glowR,
            ),
            radius = glowR, center = Offset(ex, ey),
        )
        for (k in 0 until 4) {
            val a = (k * 1.9f + ex) % 6.2832f
            val ln = (unit * 0.14f + (k * 3) % 7) * spark
            drawLine(KindledApex.copy(alpha = 0.85f * spark), Offset(ex, ey), Offset(ex + cos(a) * ln, ey + sin(a) * ln), strokeWidth = 1.4f)
        }
    }
}

/** The cargo's state of matter as it descends: the DSD torrent (decimated reel only), the source
 *  word, the float band it dissolves into, the output word it recrystallises to, and the final crates. */
private enum class CargoState { DSD, SOURCE, FLOAT, OUTPUT, CRATES }

/** The ELEVATOR-reel descent (PCM transform AND DSD-decimated). The cargo rides the feed (PCM word)
 *  or loads as a batch off the belt (decimated DSD torrent), rides the shaft DOWN, the arms "poof" the
 *  per-level transform at each stop → it seats into its output crates at PACKAGE → funnel cascade into
 *  the DAC. Decimated runs continuously (descends from p=0; the next batch loads behind it). */
private fun DrawScope.drawTransformDescent(geo: DescentGeo, p: Float, reel: ConsignmentReel, levels: List<DescentLevel>) {
    val rideEnd = DESC_RIDE_END
    val descStart = DESC_START
    val descEnd = DESC_END
    val descPitch = (geo.shaftHalf * 1.5f) / 32f    // fixed pitch — source & container render at one scale (pad bits read true)
    val descCell = descPitch * 0.70f
    val descGap = descPitch - descCell
    val decimated = reel.kind == ReelKind.DsdDecimated
    val outBits = reel.outputBits.coerceIn(1, 32)
    // For decimated, the cargo arrives as a DSD torrent (no source PCM word); the word it becomes is
    // the OUTPUT word, all warm (freshly decimated — nothing padded or sheared).
    val bits = if (decimated) outBits else reel.sourceBits.coerceIn(1, 32)
    val warmOut = if (decimated) outBits else min(bits, outBits)
    val carHalf = (maxOf(bits, outBits) * descPitch) / 2f + geo.edge * 1.5f   // deck spans the wider of in/out
    val outWidth = outBits * descPitch - descGap     // the drawn span of the OUTPUT word
    val wordDy = geo.edge + descCell * 0.6f          // the word rides ABOVE the car deck
    val floatW = geo.shaftHalf * 1.1f                // the float band — fixed width (float32 is float32)
    val bandH = geo.cogR * 0.42f                     // tall enough to read as flowing waves

    // The cargo dissolves into the float band AT the FLOAT stop (the visible conversion): for PCM the
    // source word, for decimated the DSD torrent (which rides DECIMATE — the rate-collapse glass —
    // still as a torrent, then dissolves at FLOAT). It recrystallises at QUANTIZE, or at PACKAGE.
    val packIdx = levels.lastIndex
    val quantIdx = levels.indexOfFirst { it.kind == DescentLevelKind.QUANTIZE }
    val crystalIdx = if (quantIdx >= 0) quantIdx else packIdx
    val liftIdx = levels.indexOfFirst { it.kind == DescentLevelKind.FLOAT }   // DSD/cells dissolve here
    val floorState = if (decimated) CargoState.DSD else CargoState.SOURCE     // before the FLOAT stop
    // The state the cargo RESTS in after completing level [j]'s dwell (j < liftIdx → before the lift).
    fun restAfter(j: Int): CargoState = when {
        j < liftIdx -> floorState
        j >= packIdx -> CargoState.CRATES
        j >= crystalIdx -> CargoState.OUTPUT
        else -> CargoState.FLOAT
    }

    // Where the elevator is (if descending), which level it works, how far the arms have reached.
    // Decimated runs CONTINUOUSLY: the batch that filled last cycle is already staged at the top and
    // descends from p=0 (no fill-gap), while the next batch fills behind it — so it loops seamlessly.
    val dStart = if (decimated) 0f else descStart
    var carY = geo.feedY
    var descending = false
    var curLevel = -1
    var armLevel = -1
    var armExt = 0f
    var dwellFrac = 0f
    if (p in dStart..descEnd) {
        val t = (p - dStart) / (descEnd - dStart)
        val st = descentState(t, geo.feedY, levels)
        carY = st.y; descending = true; curLevel = st.levelIdx
        if (st.dwellFrac > 0f) {
            armLevel = st.levelIdx
            dwellFrac = st.dwellFrac
            val d2 = st.dwellFrac - 0.5f
            armExt = (1f - d2 * d2 * 4f).coerceIn(0f, 1f)   // reach in → full → retract over the dwell
        }
    }

    // Robot arms — PERMANENT fixtures at every level, parked (folded) at the sides; only the level
    // the elevator is working reaches in + sparks. Drawn first; the car/word render over them.
    for (i in levels.indices) {
        val ly = levels[i].y
        val ext = if (i == armLevel) armExt else 0f
        drawRobotArm(geo.shaftCx - geo.shaftHalf - geo.edge, ly, geo.shaftCx - carHalf, ly, ext, ext, geo.cogR)
        drawRobotArm(geo.shaftCx + geo.shaftHalf + geo.edge, ly, geo.shaftCx + carHalf, ly, ext, ext, geo.cogR)
    }

    // Render the cargo in a given matter-state at [alpha], centred at [cx],[cy].
    fun renderCargo(state: CargoState, cx: Float, cy: Float, alpha: Float) {
        if (alpha <= 0.001f) return
        when (state) {
            CargoState.DSD -> drawDsdRow(cx, cy, floatW, alpha, revealFrac = 1f, factoryX = geo.srcCx)
            CargoState.SOURCE -> drawWord(cx, cy, bits, bits, descCell, descGap, alpha, pitch = descPitch)
            CargoState.FLOAT -> drawFuzz(cx, cy, floatW, bandH, p, intensity = alpha)
            CargoState.OUTPUT -> drawWord(cx, cy, outBits, warmOut, descCell, descGap, alpha, padDim = reel.pad, pitch = descPitch)
            CargoState.CRATES -> drawPackaging(cx, cy, outBits, warmOut, descCell * 1.3f, descPitch, alpha, reel.pad, withBits = true)
        }
    }

    // Pre-staged TARGET packaging — the output container is settled BEFORE runtime, so the empty
    // crates stand waiting at the bottom from the first frame, revealing in sync with the source
    // roll-out. During the PACKAGE dwell the arriving word fills them; in the cascade they launch.
    val packY = levels.last().y
    val packFilling = descending && curLevel >= packIdx && dwellFrac > 0f
    if (p < descEnd && !packFilling) {
        // Decimated's output container is settled before runtime AND production is continuous, so its
        // crates simply STAND (no per-loop re-reveal). PCM transform reveals in sync with the roll-out.
        val reveal = if (decimated) 1f else if (p < rideEnd) smooth(p / rideEnd) else 1f
        drawPackaging(geo.shaftCx, packY - wordDy, outBits, warmOut, descCell * 1.3f, descPitch, 1f, reel.pad, withBits = false, revealFrac = reveal)
    }

    // Continuous-production / batched-processing (decimated reel): while the staged batch descends, the
    // NEXT batch loads on the belt across the WHOLE cycle (factory feeding). At the loop it is full and
    // becomes the descending batch — seamless, no disappear-and-repopulate.
    if (decimated) {
        drawDsdRow(geo.shaftCx, geo.feedY - wordDy, floatW, 1f, revealFrac = p, factoryX = geo.srcCx)
    }

    // The cargo — the descending word/float, drawn over the arms.
    when {
        !decimated && p < rideEnd -> {
            // RIDE — the word rides the feed from the factory to the shaft centre (PCM transform only).
            val t = smooth(p / rideEnd)
            val cx = lerp(geo.srcCx + carHalf, geo.shaftCx, t)
            drawWord(cx, geo.feedY - wordDy, bits, bits, descCell, descGap, 1f, pitch = descPitch, revealFrac = t)
        }
        !decimated && p < descStart -> {
            // DETACH — the word settles at the shaft centre, ready to descend (PCM transform only).
            drawWord(geo.shaftCx, geo.feedY - wordDy, bits, bits, descCell, descGap, 1f, pitch = descPitch)
        }
        descending -> {
            // DESCEND — the cargo rides the rails down. It holds its matter-state while travelling and
            // transmutes during the dwell as the arms work the stop's transform.
            val wy = carY - wordDy
            val before = restAfter(curLevel - 1)
            if (dwellFrac <= 0f) {
                renderCargo(before, geo.shaftCx, wy, 1f)       // travelling — hold the incoming state
            } else {
                val after = restAfter(curLevel)
                val m = smooth(dwellFrac)
                if (before != after) {
                    renderCargo(before, geo.shaftCx, wy, 1f - m)
                    renderCargo(after, geo.shaftCx, wy, m)
                } else {
                    renderCargo(before, geo.shaftCx, wy, 1f)
                }
                // The stop's flourish, drawn over the (float) cargo. DECIMATE and RESAMPLE both use the
                // resample glass (decimation IS a density-collapse downsample) — only the rates differ.
                when (levels[curLevel].kind) {
                    DescentLevelKind.DECIMATE -> {
                        val srcR = reel.sourceRateHz                          // the raw DSD rate
                        val outR = reel.dsdIntermediateRateHz ?: reel.outputRateHz
                        val curRate = if (dwellFrac >= 0.5f) outR else srcR
                        drawSamplePoints(geo.shaftCx, wy, floatW, bandH, curRate, p)
                        drawResampleGlass(geo.shaftCx, wy, bandH, dwellFrac, srcR, outR, p)
                    }
                    DescentLevelKind.RESAMPLE -> {
                        // Decimated two-stage: the final resample runs intermediate → output. (The
                        // RESAMPLE level only exists when intermediate != null, so the ?: is unreachable;
                        // it falls back to output, not the raw DSD rate, if ever made reachable.)
                        val srcR = if (decimated) (reel.dsdIntermediateRateHz ?: reel.outputRateHz) else reel.sourceRateHz
                        val outR = reel.outputRateHz
                        val curRate = if (dwellFrac >= 0.5f) outR else srcR
                        drawSamplePoints(geo.shaftCx, wy, floatW, bandH, curRate, p)
                        drawResampleGlass(geo.shaftCx, wy, bandH, dwellFrac, srcR, outR, p)
                    }
                    DescentLevelKind.DSP -> drawDspShaping(geo.shaftCx, wy, floatW, bandH, p)
                    DescentLevelKind.QUANTIZE ->
                        if (reel.dither || reel.shear) drawQuantizeFinish(geo.shaftCx, wy, outWidth, descCell, reel.dither, p, sweep = dwellFrac)
                    else -> Unit   // FLOAT / PACKAGE: the crossfade itself IS the work
                }
            }
        }
        else -> {
            // CASCADE — past the last stop, the floor splits into the funnel and the output bits
            // pour left-right-left-right onto the DAC board (where the USB port physically is).
            val y = levels.lastOrNull()?.y ?: geo.shaftBottom
            val cascP = ((p - descEnd) / (1f - descEnd)).coerceIn(0f, 1f)
            drawFunnelCascade(geo, reel, y, wordDy, carHalf, descPitch, descCell, outBits, warmOut, cascP)
        }
    }
}

/** The funnel cascade — at the PACKAGE seating the elevator floor splits down the middle into a
 *  chute, and the output bits pour out left-right-left-right (outside-in) through the funnel mouth
 *  onto the DAC board's top-edge pads (where the USB port physically is). [cascP]∈[0,1] over the
 *  cascade window. */
private fun DrawScope.drawFunnelCascade(
    geo: DescentGeo, reel: ConsignmentReel, packY: Float, wordDy: Float, carHalf: Float,
    descPitch: Float, descCell: Float, outBits: Int, warmOut: Int, cascP: Float,
) {
    val crateCy = packY - wordDy
    val n = outBits.coerceAtLeast(1)
    val mouthHalf = geo.dacW * 0.12f                 // the funnel mouth (matches drawShaft)

    // Two acts: the POUR (floor opens, bits cascade onto the pads) then the SINK (all settled bits
    // drop into the DAC together and fade — nothing left behind).
    val pourEnd = 0.72f
    val pour = (cascP / pourEnd).coerceIn(0f, 1f)
    val sink = smooth(((cascP - pourEnd) / (1f - pourEnd)).coerceIn(0f, 1f))

    // 1) The floor splits at centre — each half swings down into a funnel wall; fades on the sink.
    val split = smooth((pour / 0.28f).coerceIn(0f, 1f))
    val deck = WarmWhiteAccent.copy(alpha = 0.42f * (1f - sink))
    val outerL = Offset(geo.shaftCx - carHalf, packY)
    val outerR = Offset(geo.shaftCx + carHalf, packY)
    val tipL = Offset(lerp(geo.shaftCx, geo.shaftCx - mouthHalf, split), lerp(packY, geo.dacTop, split))
    val tipR = Offset(lerp(geo.shaftCx, geo.shaftCx + mouthHalf, split), lerp(packY, geo.dacTop, split))
    drawLine(deck, outerL, tipL, strokeWidth = 2f)
    drawLine(deck, outerR, tipR, strokeWidth = 2f)
    drawCircle(deck, 2.6f, outerL); drawCircle(deck, 2.6f, outerR)

    // 2) The PACKAGED frames cascade — the container is what crosses the wire, so the crates (bits
    //    sealed inside) descend WITH the bits, not shed at the top. Released INNERMOST first, fanning
    //    outward and alternating L/R so it pours like a stream splitting at the centre; funnelled
    //    through the mouth, fanned to the board's pads, then all sink into the DAC together and fade.
    val boxCell = descCell * 1.3f
    val padL = geo.dacCx - geo.dacW / 2f + geo.cogR * 0.4f
    val padR = geo.dacCx + geo.dacW / 2f - geo.cogR * 0.4f
    val landY = geo.dacTop + geo.cogR * 0.2f
    val sinkDrop = geo.cogR * 0.7f                    // how far the settled frames drop into the board
    val fallDur = 0.5f
    val lead = 0.14f                                  // let the floor open before the first frame drops
    val half = n / 2
    for (i in 0 until n) {
        val crateX = geo.shaftCx - n * descPitch / 2f + descPitch / 2f + i * descPitch
        // Inside-out alternating rank: 0,1 = the two innermost (L then R), … out to the edges.
        val rank = if (n % 2 == 0) {
            if (i < half) (half - 1 - i) * 2 else (i - half) * 2 + 1
        } else {
            when {
                i == half -> 0
                i < half -> (half - i) * 2 - 1
                else -> (i - half) * 2
            }
        }
        val startAt = if (n > 1) lead + (rank.toFloat() / n) * (1f - fallDur - lead) else lead
        val t = ((pour - startAt) / fallDur).coerceIn(0f, 1f)
        // Funnel-mouth waypoint (converge toward the narrow mouth) then fan to a board pad.
        val mouthX = geo.shaftCx + (mouthHalf * 0.7f) * ((i - (n - 1) / 2f) / (n / 2f).coerceAtLeast(1f))
        val landX = if (n > 1) lerp(padL, padR, i / (n - 1f)) else geo.dacCx
        val basePos = if (t < 0.55f) {
            val tt = smooth(t / 0.55f)
            Offset(lerp(crateX, mouthX, tt), lerp(crateCy, geo.dacTop, tt))
        } else {
            val tt = smooth((t - 0.55f) / 0.45f)
            Offset(lerp(mouthX, landX, tt), lerp(geo.dacTop, landY, tt))
        }
        // On the sink, every settled frame drops into the board together and fades.
        val cy = basePos.y + sinkDrop * sink
        val a = 1f - sink
        if (a <= 0.01f) continue
        drawCrate(basePos.x, cy, boxCell, warm = i < warmOut, padDim = reel.pad, withBit = true, a = a)
        if (t >= 1f && sink <= 0f) drawCircle(KindledApex.copy(alpha = 0.5f), boxCell * 0.5f, Offset(landX, landY))   // landed on the pad
    }
}

/** The pipe descent (BIT_PERFECT / DSD-native / DoP): no elevator, no stops, no transform — the
 *  shaft reforms into a single straight conduit from the feed to the DAC, and the bits pour through
 *  UNTOUCHED. PCM-width for bit-perfect (a steady column of the witnessed word), narrow for DSD (the
 *  fast 1-bit train, reusing [drawDsdTrain]); for DoP two arms attend both sides, stamping markers. */
private fun DrawScope.drawPipeDescent(geo: DescentGeo, p: Float, reel: ConsignmentReel) {
    val dsd = reel.kind == ReelKind.DsdNative || reel.kind == ReelKind.DsdDop
    val dop = reel.kind == ReelKind.DsdDop
    val descPitch = (geo.shaftHalf * 1.5f) / 32f
    val descCell = descPitch * 0.70f
    val descGap = descPitch - descCell
    val top = geo.feedY
    val bot = geo.dacTop
    val cx = geo.shaftCx
    val span = (bot - top).coerceAtLeast(1f)
    val bits = reel.outputBits.coerceIn(1, 32)
    val pipeHalf = if (dsd) descCell * 1.5f else (bits * descPitch) / 2f + geo.edge * 1.5f

    // The conduit — two walls straight from the feed to the DAC (the elevator reformed into one pipe).
    val wall = DimWhite.copy(alpha = 0.18f)
    drawLine(wall, Offset(cx - pipeHalf, top), Offset(cx - pipeHalf, bot), strokeWidth = 1.6f)
    drawLine(wall, Offset(cx + pipeHalf, top), Offset(cx + pipeHalf, bot), strokeWidth = 1.6f)
    drawLine(WarmWhiteAccent.copy(alpha = 0.05f), Offset(cx, top), Offset(cx, bot), strokeWidth = 1f)   // faint inner sheen

    if (dsd) {
        // The fast 1-bit pulse train pouring from the FACTORY, along the feed, then straight down the
        // narrow pipe, untouched. (DoP stamps the 05/FA frame markers inline.) Reuses the horizontal
        // line's exact train vocabulary; the path now starts at the decoder so the bits come from it.
        drawDsdTrain(
            Offset(geo.srcCx, top), Offset(cx, top), Offset(cx, bot), Offset(geo.dacCx, bot),
            p, dop = dop, cell = descCell,
        )
        if (dop) {
            // Two arms attend both sides of the pipe, stamping the markers (alternating cadence).
            val midY = lerp(top, bot, 0.5f)
            val extL = sin(((p * 8f) % 1f * PI)).toFloat().coerceIn(0f, 1f)
            val extR = sin(((p * 8f + 0.5f) % 1f * PI)).toFloat().coerceIn(0f, 1f)
            drawRobotArm(cx - pipeHalf - geo.cogR * 0.5f, midY, cx - pipeHalf, midY, extL, extL, geo.cogR)
            drawRobotArm(cx + pipeHalf + geo.cogR * 0.5f, midY, cx + pipeHalf, midY, extR, extR, geo.cogR)
        }
    } else {
        // BIT_PERFECT PCM — ONE witnessed word at a time rides out of the FACTORY along the feed, then
        // descends the pipe untouched into the DAC; the next follows behind it (source == output: the
        // bits pass as witnessed). No stops, no requantise — the bit-perfect proof. Single-file.
        val reps = 7f                                    // a steady single-file cadence
        val feedFrac = 0.22f                             // the word rides the feed before it drops
        val u = (p * reps) % 1f
        if (u < feedFrac) {
            val t = smooth(u / feedFrac)
            // Reveal the cells left→right as the word rolls out of the factory (same as the RIDE phase).
            drawWord(lerp(geo.srcCx, cx, t), top, bits, bits, descCell, descGap, 1f, pitch = descPitch, revealFrac = t)
        } else {
            val t = (u - feedFrac) / (1f - feedFrac)
            val y = lerp(top, bot, t)
            val edge = ((1f - t) / 0.12f).coerceIn(0f, 1f)   // fade out as it enters the DAC
            drawWord(cx, y, bits, bits, descCell, descGap, edge, pitch = descPitch)
        }
    }
}

private const val DSD_BATCH_BITS = 24   // a "beltful" — the batch that drops to be decimated

/** A batch of DSD bits — a row of uniform warm 1-bit cells. [revealFrac] loads it left→right as the
 *  factory feeds: each newly-arriving bit slides OUT of the factory ([factoryX]) into its slot, then
 *  seats. No flicker, no dim — solid bits accumulating on the belt. Reuses the warm bit-cell. */
private fun DrawScope.drawDsdRow(cx: Float, cy: Float, width: Float, alpha: Float, revealFrac: Float, factoryX: Float) {
    if (alpha <= 0.001f || width <= 0f) return
    val pitch = width / DSD_BATCH_BITS
    val cell = pitch * 0.72f
    val left = cx - width / 2f
    val arrived = (revealFrac * DSD_BATCH_BITS).coerceIn(0f, DSD_BATCH_BITS.toFloat())
    val seated = arrived.toInt()
    for (i in 0 until DSD_BATCH_BITS) {
        val slotX = left + pitch * (i + 0.5f)
        when {
            i < seated -> drawBitCell(slotX, cy, cell, alpha, WarmWhiteAccent)                 // seated
            i == seated -> {                                                                    // sliding out of the factory
                val f = smooth(arrived - seated)
                drawBitCell(lerp(factoryX, slotX, f), cy, cell, alpha, WarmWhiteAccent)
            }
        }
    }
}
