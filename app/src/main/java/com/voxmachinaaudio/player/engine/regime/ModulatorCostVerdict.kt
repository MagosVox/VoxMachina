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

package com.voxmachinaaudio.player.engine.regime

import com.voxmachinaaudio.player.audio.diagnostics.DistressCanaryGates
import com.voxmachinaaudio.player.audio.diagnostics.ModulatorAdmissionDiagnostics

/**
 * The typed voice of the modulator: a PURE verdict over what the
 * modulating reader and the transport report, sibling of [evaluateClockProof] - no engine state, no
 * clock, no I/O. The engine seat (`SessionLifecycleManager.observeModulatorCost`) feeds it; the engine
 * decides what a verdict means.
 *
 * WHY A CERTAINTY GATE. The Engine steps down the rate mid-track only if the
 * cause can be determined with certainty, and the step-down is accompanied by an error bubble. A
 * starving transport has many causes (a slow disk, a stalled network read, a decoder that cannot keep
 * up, the modulator itself). The Engine lowers the rate ONLY when the evidence says the MODULATOR is
 * the cause. SUSTAINED starvation is confessed: a starvation is a verdict only when every sample of the
 * watch's window (at least 2.5 s) starves, and such a verdict reaches the listener when the Engine's step-down
 * ([ModulatorStepDown.onVerdict]) holds a MODULATED session to judge - the certain one by a step-down and its
 * bubble (or its floor / policy-left bubble), the uncertain one by a bubble that claims no cause and changes nothing.
 * Two paths there confess nothing: a verdict for a session that is not the modulated family, and a certain verdict
 * whose session rate is unknown. BURSTY starvation that never fills a window is a known limit, not a confession.
 *
 * THE WITNESS IS THE AUDIBLE FACT. A sample is "starving" iff the transport INSERTED SILENCE since the
 * previous sample (`transport.starvationSilenceFrames` advanced) - the witness of the forged
 * [com.voxmachinaaudio.player.audio.diagnostics.DistressCanary], reused, together with its two
 * gates (no verdict inside the startup window - [ModulatorCostPolicy.STARTUP_WINDOW_MS] - nor inside
 * the seek window - [ModulatorCostPolicy.SEEK_WINDOW_MS]; both read from [DistressCanaryGates], so the
 * two cannot drift). The `DistressCanary` CLASS is not reused: it conjoins Annex pacing signals (late
 * chunks, empty reads) that a modulated session does not raise together. A reservoir sitting below a
 * low-water line is NOT the witness: a startup refill, a post-seek ramp or a pause all have a low
 * reservoir and no audible fault.
 *
 * THE CERTAINTY COMES FROM BOUNDS, NOT FROM A CLAIM. Zero decoder zero-reads does NOT mean the
 * decoder never waited (a decoder read can block for a long time and still return frames). What is
 * measured is the producer thread's wall time split three ways - decoder (measured around every feed
 * read, blocking included), modulator (measured around every unit call), and the rest (ring writes,
 * scheduling). Over one window of span S: the decoder may account for at most
 * [ModulatorCostPolicy.DECODER_SHARE_MAX] of S, and the modulator for at least
 * [ModulatorCostPolicy.BUSY_FRACTION_MIN] of what the decoder did not take. Both bounds are
 * HAND-FIGURED, nothing in this gate is measured: the device leg measures.
 */
internal sealed interface ModulatorCostVerdict {

    /** No sustained starvation, or not enough evidence to say so. */
    data object Healthy : ModulatorCostVerdict

    /**
     * CERTAIN cost starvation: the modulator cannot keep the transport fed at this rate.
     * [modulatorLoad] is the evidence: the modulator's share of the producer's non-decoder time for a
     * window verdict, or process time over the audio it produced for the pre-admission verdict
     * (>= 1.0 means slower than real time).
     */
    data class CostStarvation(val modulatorLoad: Double) : ModulatorCostVerdict

    /** The transport starved but the cause is not certainly the modulator: confess, never act. */
    data class UncertainStarvation(val cause: UncertainCause) : ModulatorCostVerdict
}

/**
 * The verdict's stable label for the diagnostics export (`HEALTHY`, `COST_STARVATION`,
 * `UNCERTAIN_STARVATION:<CAUSE>`): a pure function of the kind and cause, never of a measurement.
 */
internal fun ModulatorCostVerdict.label(): String = when (this) {
    ModulatorCostVerdict.Healthy -> "HEALTHY"
    is ModulatorCostVerdict.CostStarvation -> "COST_STARVATION"
    is ModulatorCostVerdict.UncertainStarvation -> "UNCERTAIN_STARVATION:$cause"
}

/** Why a starvation is not certainly the modulator's. */
internal enum class UncertainCause {
    /** The decoder returned empty reads in the window: the input was a limit. */
    DECODER_ZERO_READS,

    /** The decoder held the producer for more than [ModulatorCostPolicy.DECODER_SHARE_MAX] of the window. */
    DECODER_TIME_SHARE,

    /** The modulator was not saturated: something other than the unit held the producer. */
    MODULATOR_NOT_SATURATED,

    /** The reader produced nothing to measure against (pre-admission). */
    NOTHING_PRODUCED,
}

/**
 * One observation. [starving] is already decided by the watch from the transport's silence counter (the
 * canary's witness). The counters are the reader's cumulative
 * [com.voxmachinaaudio.player.audio.dsd.ModulatingDsdByteReader.Diagnostics] values.
 */
internal data class ModulatorCostSample(
    val wallNanos: Long,
    val starving: Boolean,
    val processNanos: Long,
    val decoderNanos: Long,
    val decoderZeroReads: Long,
    val overloads: Long,
)

/** The window and thresholds of the cost verdict, each with its arithmetic. ALL HAND-FIGURED. */
internal object ModulatorCostPolicy {

    /**
     * Snapshot cadence: the pacing loop publishes a session snapshot about every 100 ms
     * (`PacedStreamingSession` `lastSnapshotMs >= 100`), including on starved iterations.
     */
    const val SAMPLE_INTERVAL_MS = 100L

    /**
     * Startup gate: no verdict until this long after the first frame. Read from the canary
     * ([DistressCanaryGates.STARTUP_WINDOW_MS], 2 000 ms) so the two cannot drift.
     */
    const val STARTUP_WINDOW_MS = DistressCanaryGates.STARTUP_WINDOW_MS

    /** Seek gate: no verdict until this long after a seek silence delta. The canary's, 2 000 ms. */
    const val SEEK_WINDOW_MS = DistressCanaryGates.SEEK_WINDOW_MS

    /**
     * The eviction horizon: samples older than 3.0 s (3 000 000 000 ns) leave the window. The window
     * is time-based, never counted in snapshots, so its span does not scale with the snapshot rate.
     * 3.0 s sits 2.0 s under the 5 s local stall fuse (`PacedStreamingSession.STARVATION_TIMEOUT_NS`),
     * so a certain verdict can act before the fuse would trip on a total stall.
     */
    const val WINDOW_NANOS = 3_000_000_000L

    /**
     * A window is judged only with at least this many samples: 10 samples across the 2.5 s minimum span
     * are nine intervals, 2.5 s / 9 = about 278 ms apart at worst, about 2.8 times the 100 ms nominal
     * cadence; fewer samples than that is a snapshot stream too thin to call a sustained fault (a window
     * that thin is Healthy).
     */
    const val MIN_WINDOW_SAMPLES = 10

    /**
     * The span a window must actually cover: 2.5 s (2 500 000 000 ns) = 83 % of the 3.0 s horizon. At
     * the nominal cadence that is 26 samples (25 intervals).
     */
    const val MIN_WINDOW_SPAN_NANOS = 2_500_000_000L

    /**
     * Maximum decoder share of the window: 0.35. Hand-figured with the busy bound below: at the
     * boundary the decoder takes 0.35 S, the modulator at least 0.80 x (S - 0.35 S) = 0.52 S, and the
     * rest (ring writes, scheduling) at most 0.13 S. The unit is then the single largest consumer of the
     * producer thread, 1.5 times the decoder (0.52 / 0.35), and one rate step down (halving the output
     * bits per input sample) returns about half of 0.52 S = 0.26 S to the thread. A decoder above this
     * share makes the cause not certain: [UncertainCause.DECODER_TIME_SHARE].
     */
    const val DECODER_SHARE_MAX = 0.35

    /**
     * Minimum modulator-busy fraction: 0.80 of the window time the decoder did NOT take
     * (`process / (span - decoder)`). Below it, something other than the unit and the decoder is
     * holding the thread and the cause is not certain: [UncertainCause.MODULATOR_NOT_SATURATED].
     */
    const val BUSY_FRACTION_MIN = 0.80

    /**
     * Pre-admission: the first fill took longer than [FILL_OVERRUN_FACTOR] times the audio it
     * produced. The fill target is `dsdRateHz / 16` bytes per channel, which is
     * `(dsdRateHz / 16) / (dsdRateHz / 8) = 0.5` s of audio at every DSD rate; 1.2 x 0.5 s = 0.6 s. A
     * fill at modulator load L takes about 0.5 L s plus the decoder's time, so the overrun fires
     * above L = 1.2 with no decoder time. The overrun is the CERTAINTY CLAUSE of the load verdict only
     * where the steady-state load cannot be measured (no warm-up baseline, see [WARMUP_EXCLUDE_NANOS]);
     * where it can, a load of at least [MODULATOR_LOAD_MIN] is certain by itself, and the overrun only
     * decides whether a load below it is worth a (non-acting) confession.
     */
    const val FILL_OVERRUN_FACTOR = 1.2

    /**
     * Pre-admission: the modulator's own process time over the audio it produced. A load of 1.0 or
     * more is slower than real time by itself - unsustainable whatever the decoder or the network do -
     * so with the decoder never empty and the load measured EXCLUDING the unit's warm-up, it is a
     * CERTAIN cause alone: the unit would starve the transport after (about 5.7 s of buffer) / (L - 1),
     * roughly 81 s at L = 1.07, and the listener would hear about 2.5 s of broken audio before the
     * window verdict. Below 1.0 nothing changes.
     */
    const val MODULATOR_LOAD_MIN = 1.0

    /**
     * Pre-admission: the first 200 ms of produced audio is the unit's WARM-UP (a cold code path, a cold
     * cache, a first-call table fault): the producer captures its counters when it has produced this much
     * (about two 100 ms read chunks into the 0.5 s fill), and the load is measured over the remainder
     * only. Without this exclusion a cold-inflated first chunk would make an otherwise sustainable unit
     * read as slower than real time, and a step-down on an uncertain cause is a seam.
     */
    const val WARMUP_EXCLUDE_NANOS = 200_000_000L

    /**
     * Pre-admission: the least audio the post-warm-up remainder must hold for its load to be judged:
     * 100 ms, one read chunk. A thinner remainder is no steady-state figure, and the verdict then falls back
     * to the overrun-conjoined rule.
     */
    const val MIN_STEADY_AUDIO_NANOS = 100_000_000L

    /**
     * Loop-event confessions are rate-limited to one per this many nanoseconds (3.0 s), EACH of the TWO
     * confessed counters (loop-stability resets, non-finite samples) on its own cursor: a non-finite storm
     * cannot spend the overload cursor's cooldown, nor the other way round. The clip tally counts and is
     * never cooled: a clamped step is never confessed.
     */
    const val CONFESSION_COOLDOWN_NANOS = 3_000_000_000L
}

/**
 * The measurable figures of one window, shared by the verdict and the diagnostics export so the two
 * cannot describe different numbers. Deltas run from the window's first sample to its last.
 */
internal data class ModulatorWindowFigures(
    val samples: Int,
    val spanNanos: Long,
    val allStarving: Boolean,
    val processDelta: Long,
    val decoderDelta: Long,
    val zeroReadDelta: Long,
) {
    /** Decoder time over the span, or null for an empty span. */
    val decoderShare: Double? get() = if (spanNanos > 0L) decoderDelta.toDouble() / spanNanos.toDouble() else null

    /** Modulator time over the span the decoder did not take, or null when that span is not positive. */
    val busyFraction: Double?
        get() {
            val rest = spanNanos - decoderDelta
            return if (rest > 0L) processDelta.toDouble() / rest.toDouble() else null
        }

    /** A counter that went backwards means a different reader: not evidence. */
    val countersMonotonic: Boolean get() = processDelta >= 0L && decoderDelta >= 0L && zeroReadDelta >= 0L
}

/** Measures [window] (oldest first); an empty window has zero figures. */
internal fun windowFigures(window: List<ModulatorCostSample>): ModulatorWindowFigures {
    if (window.isEmpty()) return ModulatorWindowFigures(0, 0L, false, 0L, 0L, 0L)
    val first = window.first()
    val last = window.last()
    return ModulatorWindowFigures(
        samples = window.size,
        spanNanos = last.wallNanos - first.wallNanos,
        allStarving = window.all { it.starving },
        processDelta = last.processNanos - first.processNanos,
        decoderDelta = last.decoderNanos - first.decoderNanos,
        zeroReadDelta = last.decoderZeroReads - first.decoderZeroReads,
    )
}

/**
 * The window verdict. A window of at least [ModulatorCostPolicy.MIN_WINDOW_SAMPLES] samples spanning at
 * least [ModulatorCostPolicy.MIN_WINDOW_SPAN_NANOS] with the transport starving in EVERY sample is a
 * starvation. It is [ModulatorCostVerdict.CostStarvation] only when the decoder never came up empty, held
 * the producer for at most [ModulatorCostPolicy.DECODER_SHARE_MAX] of the span, AND the modulator took at
 * least [ModulatorCostPolicy.BUSY_FRACTION_MIN] of the rest; otherwise it is
 * [ModulatorCostVerdict.UncertainStarvation] naming which bound failed. Counters that went backwards (a
 * different reader) are not evidence: [ModulatorCostVerdict.Healthy].
 */
internal fun evaluateModulatorCost(window: List<ModulatorCostSample>): ModulatorCostVerdict =
    evaluateModulatorCost(windowFigures(window))

/** [evaluateModulatorCost] over already-measured [figures]. */
internal fun evaluateModulatorCost(figures: ModulatorWindowFigures): ModulatorCostVerdict {
    if (figures.samples < ModulatorCostPolicy.MIN_WINDOW_SAMPLES) return ModulatorCostVerdict.Healthy
    if (figures.spanNanos < ModulatorCostPolicy.MIN_WINDOW_SPAN_NANOS) return ModulatorCostVerdict.Healthy
    if (!figures.allStarving) return ModulatorCostVerdict.Healthy
    if (!figures.countersMonotonic) return ModulatorCostVerdict.Healthy

    if (figures.zeroReadDelta > 0L) return ModulatorCostVerdict.UncertainStarvation(UncertainCause.DECODER_ZERO_READS)
    val decoderShare = figures.decoderShare ?: return ModulatorCostVerdict.Healthy
    if (decoderShare > ModulatorCostPolicy.DECODER_SHARE_MAX) {
        return ModulatorCostVerdict.UncertainStarvation(UncertainCause.DECODER_TIME_SHARE)
    }
    val busy = figures.busyFraction ?: return ModulatorCostVerdict.Healthy
    return if (busy >= ModulatorCostPolicy.BUSY_FRACTION_MIN) {
        ModulatorCostVerdict.CostStarvation(busy)
    } else {
        ModulatorCostVerdict.UncertainStarvation(UncertainCause.MODULATOR_NOT_SATURATED)
    }
}

/**
 * The producer's counters at the instant it had produced [ModulatorCostPolicy.WARMUP_EXCLUDE_NANOS] of
 * audio (the unit's warm-up): the baseline the steady-state load is measured from.
 */
internal data class ModulatorWarmupBaseline(
    val processNanos: Long,
    val producedAudioNanos: Long,
)

/**
 * The pre-admission verdict, over the first fill. [fillElapsedNanos] is the measured time from the
 * producer's start to the fill latch's release, or `-1` when no figure exists. [timedOut] says the latch
 * did NOT release within its budget: the fill then took at least the whole budget, which is an overrun
 * by definition, and the verdict is judged on the PARTIAL counters read at that moment - a timeout is
 * never Healthy by default. A `-1` that is NOT a timeout (the producer failed before filling) carries no
 * figure and is [ModulatorCostVerdict.Healthy]: the failure is raised by the reader, typed.
 * [fillAudioNanos] is the audio the fill target holds; [processNanos], [producedAudioNanos] and
 * [decoderZeroReads] are the reader's counters captured at the latch's release (one atomic snapshot).
 *
 * CERTAIN iff the decoder never came up empty AND the modulator's load is at least
 * [ModulatorCostPolicy.MODULATOR_LOAD_MIN]: a unit slower than real time is the cause by itself,
 * whether or not the fill overran (an overrun needs L above 1.2, and the band 1.0-1.2 would otherwise
 * escape admission and starve later). The load is measured over the fill EXCLUDING the unit's warm-up
 * ([warmup]: the counters at the first [ModulatorCostPolicy.WARMUP_EXCLUDE_NANOS] of produced audio;
 * `(process - warmup.process) / (produced - warmup.produced)`), so a cold-inflated first chunk cannot
 * condemn a sustainable unit. When no steady-state load exists ([warmup] null, or fewer than
 * [ModulatorCostPolicy.MIN_STEADY_AUDIO_NANOS] of audio after it) the rule falls back to the older, more
 * guarded one: certain only if the fill ALSO overran (`fill > FILL_OVERRUN_FACTOR x fillAudio`, or timed
 * out) and the whole-fill load (`process / producedAudio`) is at least the minimum. An overrun without
 * certainty is Uncertain (a slow open is not the unit); no overrun and no certainty is Healthy.
 */
internal fun evaluatePreAdmission(
    fillElapsedNanos: Long,
    timedOut: Boolean,
    fillAudioNanos: Long,
    processNanos: Long,
    producedAudioNanos: Long,
    decoderZeroReads: Long,
    warmup: ModulatorWarmupBaseline? = null,
): ModulatorCostVerdict {
    if (fillAudioNanos <= 0L) return ModulatorCostVerdict.Healthy
    if (!timedOut && fillElapsedNanos < 0L) return ModulatorCostVerdict.Healthy
    val overran = timedOut ||
        fillElapsedNanos.toDouble() > ModulatorCostPolicy.FILL_OVERRUN_FACTOR * fillAudioNanos.toDouble()
    val uncertainOrHealthy = { cause: UncertainCause ->
        if (overran) ModulatorCostVerdict.UncertainStarvation(cause) else ModulatorCostVerdict.Healthy
    }
    if (producedAudioNanos <= 0L) return uncertainOrHealthy(UncertainCause.NOTHING_PRODUCED)
    if (decoderZeroReads > 0L) return uncertainOrHealthy(UncertainCause.DECODER_ZERO_READS)

    // The ONE load the verdict reads - and the one the diagnostics export prints ([preAdmissionDiagnostics]).
    val figure = preAdmissionLoadFigure(processNanos, producedAudioNanos, warmup)
        ?: return uncertainOrHealthy(UncertainCause.NOTHING_PRODUCED)
    if (figure.window == AdmissionLoadWindow.STEADY_EXCLUDING_WARMUP) {
        return if (figure.load >= ModulatorCostPolicy.MODULATOR_LOAD_MIN) {
            ModulatorCostVerdict.CostStarvation(figure.load)
        } else {
            uncertainOrHealthy(UncertainCause.MODULATOR_NOT_SATURATED)
        }
    }

    // No steady-state figure: the load is the whole fill's, which includes the warm-up, so it is certain
    // only together with the overrun.
    if (!overran) return ModulatorCostVerdict.Healthy
    return if (figure.load >= ModulatorCostPolicy.MODULATOR_LOAD_MIN) {
        ModulatorCostVerdict.CostStarvation(figure.load)
    } else {
        ModulatorCostVerdict.UncertainStarvation(UncertainCause.MODULATOR_NOT_SATURATED)
    }
}

/** The window a pre-admission load was measured over (the export prints [label]). */
internal enum class AdmissionLoadWindow(val label: String) {
    /** The fill after the unit's first [ModulatorCostPolicy.WARMUP_EXCLUDE_NANOS] of produced audio. */
    STEADY_EXCLUDING_WARMUP("STEADY_EXCLUDING_WARMUP"),

    /** The whole fill, warm-up included: no steady-state figure existed (no baseline, or too little audio after it). */
    WHOLE_FILL("WHOLE_FILL"),
}

/** The load [evaluatePreAdmission] judges and the window it was measured over. */
internal data class AdmissionLoadFigure(val load: Double, val window: AdmissionLoadWindow)

/**
 * The one derivation of the load the pre-admission verdict uses: the STEADY load (the unit's process time over
 * the audio produced after [warmup]) when a baseline exists, at least [ModulatorCostPolicy.MIN_STEADY_AUDIO_NANOS]
 * of audio followed it and the counter did not go backwards; otherwise the whole fill's
 * (`processNanos / producedAudioNanos`). Null when nothing was produced. [evaluatePreAdmission] reads this
 * and [preAdmissionDiagnostics] publishes it, so the export shows the load the verdict used, when the
 * verdict reached the load test. The early exits (no fill target, no fill figure, nothing produced, a
 * decoder that came up empty) return before the load is read; the export still prints the figure there
 * (null when nothing was produced), unused by that verdict.
 */
internal fun preAdmissionLoadFigure(
    processNanos: Long,
    producedAudioNanos: Long,
    warmup: ModulatorWarmupBaseline?,
): AdmissionLoadFigure? {
    if (producedAudioNanos <= 0L) return null
    if (warmup != null) {
        val steadyAudio = producedAudioNanos - warmup.producedAudioNanos
        val steadyProcess = processNanos - warmup.processNanos
        if (steadyAudio >= ModulatorCostPolicy.MIN_STEADY_AUDIO_NANOS && steadyProcess >= 0L) {
            return AdmissionLoadFigure(steadyProcess.toDouble() / steadyAudio.toDouble(), AdmissionLoadWindow.STEADY_EXCLUDING_WARMUP)
        }
    }
    return AdmissionLoadFigure(processNanos.toDouble() / producedAudioNanos.toDouble(), AdmissionLoadWindow.WHOLE_FILL)
}

/**
 * The record of one pre-admission witness for the diagnostics export: the [verdict]'s label, the fill's
 * timing, the load the verdict USED with its window ([preAdmissionLoadFigure]), and the whole fill's load
 * beside it. Pure; the dispatcher publishes exactly this.
 */
internal fun preAdmissionDiagnostics(
    verdict: ModulatorCostVerdict,
    fillElapsedNanos: Long,
    timedOut: Boolean,
    processNanos: Long,
    producedAudioNanos: Long,
    warmup: ModulatorWarmupBaseline?,
): ModulatorAdmissionDiagnostics {
    val figure = preAdmissionLoadFigure(processNanos, producedAudioNanos, warmup)
    return ModulatorAdmissionDiagnostics(
        verdict = verdict.label(),
        fillElapsedMs = if (fillElapsedNanos >= 0L) fillElapsedNanos / 1_000_000L else -1L,
        timedOut = timedOut,
        modulatorLoad = figure?.load,
        loadWindow = figure?.window?.label,
        wholeFillLoad = if (producedAudioNanos > 0L) processNanos.toDouble() / producedAudioNanos.toDouble() else null,
    )
}

/**
 * What the snapshot seat hands the watch for one observation: the identity of the reader the counters
 * belong to, the session clock the two gates read, the two transport counters the canary's witness reads,
 * and the reader's counters.
 */
internal data class ModulatorWatchInput(
    /** The reader the counters belong to; a different identity restarts the window (a fresh track). */
    val readerKey: Any,
    /** Monotonic wall clock of this observation. */
    val wallNanos: Long,
    /** Session-relative elapsed milliseconds (`PacingDiagnostics.elapsedMs`) - the gates' clock. */
    val elapsedMs: Long,
    /** Session-relative arrival of the first frame, or null before it (the startup gate). */
    val firstFrameArrivalMs: Long?,
    /** Cumulative `transport.seekSilenceFrames` (a null transport reads as 0). */
    val seekSilenceFrames: Long,
    /** Cumulative `transport.starvationSilenceFrames` (a null transport reads as 0). */
    val starvationSilenceFrames: Long,
    val processNanos: Long,
    val decoderNanos: Long,
    val decoderZeroReads: Long,
    val overloads: Long,
    /** Cumulative loop steps the unit's input clamp changed (`ModulatingDsdByteReader.Diagnostics.clips`). */
    val clips: Long,
    /** Cumulative non-finite input samples the unit replaced with zero (`Diagnostics.nonFinite`). */
    val nonFinite: Long,
)

/**
 * The session-cumulative totals of the three loop-event counters: every reader this session has had,
 * summed (the finished readers' last observed values plus the live reader's current ones). What the
 * diagnostics export prints; never reset by a track change.
 */
internal data class ModulatorLoopEventTotals(
    val overloads: Long = 0L,
    val clips: Long = 0L,
    val nonFinite: Long = 0L,
)

/**
 * What one observation told the watch: the level [verdict], whether it is a NEW non-healthy kind
 * ([edge]: the seat acts on edges so a persisting verdict does not re-fire every 100 ms), the
 * [overloadDelta] and [nonFiniteDelta] (events gained since that counter's last confession; 0 until that
 * counter's cooldown has elapsed - each is an "at least one since the last confession" signal, never a
 * rate), the [figures] of the window judged, whether a
 * startup or seek gate cleared the window ([gated]), and the session-cumulative [totals].
 */
internal data class ModulatorWatchObservation(
    val verdict: ModulatorCostVerdict,
    val edge: Boolean,
    val overloadDelta: Long,
    val figures: ModulatorWindowFigures,
    val gated: Boolean = false,
    val nonFiniteDelta: Long = 0L,
    val totals: ModulatorLoopEventTotals = ModulatorLoopEventTotals(),
)

/**
 * One loop-event counter's cursor, SESSION-cumulative. A reader's counters restart at zero with every
 * drain-swap (a fresh reader, a fresh unit), so the cursor keeps [finishedTotal]: the last value observed
 * from every reader that has gone. The cumulative count is `finishedTotal + the live reader's value`
 * ([track]). For a counter that is confessed ([due]), what is confessed is the cumulative count's gain
 * over [confessed]; a reader change therefore moves nothing already pending: events counted after the last
 * confession and still inside the cooldown when the track changes are confessed once the cooldown elapses,
 * not lost with the old reader. The cooldown clock is the cursor's own and survives a reader change as
 * well. The clip counter is only [track]ed: it is never confessed, and its cumulative [total] rides the diagnostics alone.
 */
private class ConfessionCursor {
    private var finishedTotal = 0L
    private var lastSeen = 0L
    private var confessed = 0L
    private var lastConfessionNanos: Long? = null

    /** The cumulative count as of the last [track] or [due] call. */
    var total = 0L
        private set

    /** The reader changed: its final observed value joins the finished total; the baseline stays. */
    fun readerChanged() {
        finishedTotal += lastSeen
        lastSeen = 0L
    }

    /** Observes the live reader's [value] and updates the cumulative [total]; confesses nothing. */
    fun track(value: Long) {
        lastSeen = value
        total = finishedTotal + value
    }

    /** Observes the live reader's [value]; returns the count to confess now (0 while cooling or when nothing gained). */
    fun due(value: Long, wallNanos: Long): Long {
        track(value)
        val gained = total - confessed
        val cooled = lastConfessionNanos?.let { wallNanos - it >= ModulatorCostPolicy.CONFESSION_COOLDOWN_NANOS } ?: true
        if (gained <= 0L || !cooled) return 0L
        confessed = total
        lastConfessionNanos = wallNanos
        return gained
    }
}

/**
 * The per-session window state behind the pure verdict (one per session, owned by the snapshot
 * collector). It is the only stateful piece: a time-bounded window, the identity of the reader the window
 * belongs to (a drain-swap installs a fresh reader whose counters restart, so a different identity CLEARS
 * the window - never cached across tracks), the canary's two gates, the silence-delta witness, and the
 * three loop-event cursors (two confess; the clip cursor only counts).
 *
 * The startup and seek gates CLEAR the window (a refill ramp is not evidence and must not leave samples
 * behind that could join a later window). The two transport counters are SESSION-scoped (a drain-swap
 * does not restart them), so they survive a reader change.
 *
 * LOOP-EVENT CONFESSIONS. Loop-stability resets and non-finite samples are each reported at most once per
 * [ModulatorCostPolicy.CONFESSION_COOLDOWN_NANOS], as the number gained since that counter's previous
 * confession; each event is independent of any starvation verdict. Clamped steps are COUNTED, never
 * confessed. The three cursors are session-cumulative
 * ([ConfessionCursor]): a reader change moves the window, never a cursor.
 */
internal class ModulatorCostWatch {
    private val window = ArrayDeque<ModulatorCostSample>()
    private var readerKey: Any? = null
    private var lastKind: Class<out ModulatorCostVerdict>? = null
    private val overloadCursor = ConfessionCursor()
    private val clipTally = ConfessionCursor()
    private val nonFiniteCursor = ConfessionCursor()

    // Session-scoped transport witnesses (deliberately not reset on a reader change).
    private var prevStarvationFrames = -1L
    private var prevSeekFrames = -1L
    private var lastSeekElapsedMs: Long? = null

    /** Feeds one snapshot and returns what it tells. */
    fun observe(input: ModulatorWatchInput): ModulatorWatchObservation {
        if (readerKey !== input.readerKey) {
            readerKey = input.readerKey
            window.clear()
            lastKind = null
            // The counters restart with the new reader; the confessed baseline and the cooldown do NOT.
            overloadCursor.readerChanged()
            clipTally.readerChanged()
            nonFiniteCursor.readerChanged()
        }

        // The canary's witness: the transport inserted silence since the previous sample.
        val starving = prevStarvationFrames >= 0L && input.starvationSilenceFrames > prevStarvationFrames
        prevStarvationFrames = input.starvationSilenceFrames
        // The canary's seek detection: a positive seek-silence delta restarts the seek window.
        val seekDelta = prevSeekFrames >= 0L && input.seekSilenceFrames > prevSeekFrames
        prevSeekFrames = input.seekSilenceFrames
        if (seekDelta) lastSeekElapsedMs = input.elapsedMs

        val firstFrame = input.firstFrameArrivalMs
        val gated = firstFrame == null ||
            input.elapsedMs - firstFrame < ModulatorCostPolicy.STARTUP_WINDOW_MS ||
            seekDelta ||
            lastSeekElapsedMs?.let { input.elapsedMs - it < ModulatorCostPolicy.SEEK_WINDOW_MS } == true

        val verdict: ModulatorCostVerdict
        val figures: ModulatorWindowFigures
        if (gated) {
            window.clear()
            verdict = ModulatorCostVerdict.Healthy
            figures = windowFigures(emptyList())
        } else {
            window.addLast(
                ModulatorCostSample(
                    wallNanos = input.wallNanos,
                    starving = starving,
                    processNanos = input.processNanos,
                    decoderNanos = input.decoderNanos,
                    decoderZeroReads = input.decoderZeroReads,
                    overloads = input.overloads,
                ),
            )
            while (window.first().wallNanos < input.wallNanos - ModulatorCostPolicy.WINDOW_NANOS) window.removeFirst()
            figures = windowFigures(window.toList())
            verdict = evaluateModulatorCost(figures)
        }
        val kind = verdict::class.java
        val edge = verdict !is ModulatorCostVerdict.Healthy && kind != lastKind
        lastKind = kind

        val overloadDelta = overloadCursor.due(input.overloads, input.wallNanos)
        clipTally.track(input.clips)
        val nonFiniteDelta = nonFiniteCursor.due(input.nonFinite, input.wallNanos)
        return ModulatorWatchObservation(
            verdict = verdict,
            edge = edge,
            overloadDelta = overloadDelta,
            figures = figures,
            gated = gated,
            nonFiniteDelta = nonFiniteDelta,
            totals = ModulatorLoopEventTotals(overloadCursor.total, clipTally.total, nonFiniteCursor.total),
        )
    }
}
