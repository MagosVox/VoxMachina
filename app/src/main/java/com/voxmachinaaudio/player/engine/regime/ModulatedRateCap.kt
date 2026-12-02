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

import android.util.Log
import com.voxmachinaaudio.player.audio.UsbIsoMath
import com.voxmachinaaudio.player.audio.dsd.DsdCapabilityScanner
import com.voxmachinaaudio.player.audio.dsd.DsdModulatorBridge
import com.voxmachinaaudio.player.audio.dsd.DsdModulatorSupport
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.engine.EngineError
import com.voxmachinaaudio.player.engine.ErrorCode

/** The wire is stereo always (the classifier's wire channel count): mono is fanned out and 3.0 / 5.1 downmixed before the unit. */
internal const val MODULATED_WIRE_CHANNELS = 2

/**
 * The DAC leg of the creed's admissibility: why [target] cannot be
 * carried on this DAC regardless of the source, or null when it can. Only a witnessed native
 * alternate at the target rate can carry the creed
 * ([TrackRejectionReason.MODULATED_DSD_NO_NATIVE_ALT]), and only one whose endpoint can carry the widest
 * stereo packet the target needs ([UsbIsoMath.packetGeometryFits], the admission filter's Stage 6): an
 * alternate that cannot is not an alternate for this rate. A rate credited ONLY through alternates whose rate
 * list the Engine itself substituted because its clock-range query failed
 * ([DsdCapabilityScanner.DacDsdProfile.fallbackCreditedNativeRates]) is refused the same way: the creed
 * offers a rate the DAC ADVERTISED, never one the Engine guessed (the sacred three still read the guessed rate,
 * unchanged). The alternate it checks is the creed's own lookup
 * ([DsdCapabilityScanner.DacDsdProfile.creedNativeProfile]: the advertised alternate when one exists), never the
 * sacred three's first-alternate map. Source-less on purpose: the dropdown lists
 * rates before any track is known, and [modulatedRateRefusal] calls THIS, so the picker and the
 * classifier cannot disagree about what the DAC can take.
 */
internal fun modulatedRateDacRefusal(
    dac: DsdCapabilityScanner.DacDsdProfile?,
    target: DsdRate,
): TrackRejectionReason? {
    val profile = dac
        ?.takeIf { target in it.nativeDsdRates && target !in it.fallbackCreditedNativeRates }
        ?.creedNativeProfile(target)
    val carries = profile != null && UsbIsoMath.packetGeometryFits(
        profile,
        DsdCapabilityScanner.packedRateHz(target, profile.subslotSize),
        MODULATED_WIRE_CHANNELS,
    )
    return if (carries) null else TrackRejectionReason.MODULATED_DSD_NO_NATIVE_ALT
}

/**
 * True when the creed is refused on this DAC ONLY because its rates were never read: the DAC carries native DSD at one or more of the modulator's targets
 * ([DsdModulatorSupport.TARGET_RATES]), EVERY such rate is credited only through alternates whose rate list the
 * Engine substituted because the clock-range query failed
 * ([DsdCapabilityScanner.DacDsdProfile.fallbackCreditedNativeRates]), and so the admissible set
 * ([modulatedDacAdmissibleRates]) is empty for that one cause and no other. A DAC that advertises no native DSD, or
 * only a container the Engine cannot send, or only rates above the modulator's targets, is NOT this case: it is
 * truly incapable, and its refusal keeps its own name. Defined once, here beside [modulatedRateDacRefusal]; the
 * policy predicate ([com.voxmachinaaudio.player.engine.fidelityPolicyRefusalFor]) is the one reader that types
 * it, and every surface (the picker, the witness trigger, the refusal copy) follows the type.
 */
internal fun modulatedCreedRefusedOnlyForUnreadRates(dac: DsdCapabilityScanner.DacDsdProfile?): Boolean {
    if (dac == null || modulatedDacAdmissibleRates(dac).isNotEmpty()) return false
    val offered = DsdModulatorSupport.TARGET_RATES.filter { it in dac.nativeDsdRates }
    return offered.isNotEmpty() && offered.all { it in dac.fallbackCreditedNativeRates }
}

/**
 * The modulator targets this DAC can take natively, lowest first: [DsdModulatorSupport.TARGET_RATES]
 * through [modulatedRateDacRefusal]. The dropdown lists exactly these (what the DAC cannot
 * take is HIDDEN, never greyed) and the derivation's DAC leg walks exactly these.
 */
internal fun modulatedDacAdmissibleRates(dac: DsdCapabilityScanner.DacDsdProfile?): List<DsdRate> =
    DsdModulatorSupport.TARGET_RATES
        .filter { modulatedRateDacRefusal(dac, it) == null }
        .sortedBy { it.bitRateHz }

/**
 * The ONE admissibility predicate of the creed's PCM arm: why
 * [target] cannot carry a [sourceRateHz] source on this DAC, or null when it can. Read by the classifier
 * ([RegimeClassifier]'s modulated arm), by [nextLowerModulatedRate] and by [effectiveModulatedRate]
 * (whose DAC leg, [modulatedDacAdmissibleRates], [nextLowerModulatedRate] reads too), so no reader
 * re-spells the rule and no two readers can disagree.
 *
 * In the classifier's order (the order decides which reason a doubly-wrong triple reports): the DAC
 * first ([modulatedRateDacRefusal], source-less) - then the unit, read through the pure-Kotlin
 * mirror [DsdModulatorSupport] of the native `Supports()`: a source rate outside the two
 * families ([TrackRejectionReason.MODULATED_DSD_SOURCE_RATE_FAMILY]), a target below the minimum oversampling
 * ratio ([TrackRejectionReason.MODULATED_DSD_OVERSAMPLING_FLOOR]), anything else
 * ([TrackRejectionReason.MODULATED_DSD_UNDELIVERABLE]). Channels are the wire's
 * ([MODULATED_WIRE_CHANNELS]); the source's own channel conformance is the classifier's, upstream.
 */
internal fun modulatedRateRefusal(
    dac: DsdCapabilityScanner.DacDsdProfile?,
    sourceRateHz: Int,
    target: DsdRate,
): TrackRejectionReason? {
    modulatedRateDacRefusal(dac, target)?.let { return it }
    return when (DsdModulatorSupport.supports(sourceRateHz, target, MODULATED_WIRE_CHANNELS)) {
        DsdModulatorBridge.Status.OK -> null
        DsdModulatorBridge.Status.UNSUPPORTED_SOURCE_RATE -> TrackRejectionReason.MODULATED_DSD_SOURCE_RATE_FAMILY
        DsdModulatorBridge.Status.OSR_BELOW_MINIMUM -> TrackRejectionReason.MODULATED_DSD_OVERSAMPLING_FLOOR
        DsdModulatorBridge.Status.UNSUPPORTED_CHANNEL_COUNT,
        DsdModulatorBridge.Status.UNSUPPORTED_TARGET_RATE,
        DsdModulatorBridge.Status.INTERNAL_FAILURE -> TrackRejectionReason.MODULATED_DSD_UNDELIVERABLE
    }
}

/**
 * The stored rate as THIS DAC can take it (the DAC leg of the derivation): a stored rate the
 * DAC carries is itself; a stored rate it does not carry resolves DOWN to the highest DAC-admissible
 * modulator target below it (clamp-UP never - a derivation over nothing is not an upgrade of a
 * listener's value); an UNSET store (null) resolves to the DAC's LOWEST admissible target. Null when no
 * rate qualifies: no witnessed native alternate at all, or the DAC's floor lies above the stored rate.
 * Stored is never rewritten; this is derived and confessed ([modulatedRateConfession]).
 */
internal fun storedRateOnDac(
    stored: DsdRate?,
    dac: DsdCapabilityScanner.DacDsdProfile?,
): DsdRate? {
    val onDac = modulatedDacAdmissibleRates(dac)
    if (stored == null) return onDac.firstOrNull()
    return onDac.lastOrNull { it.bitRateHz <= stored.bitRateHz }
}

/**
 * The ONE derivation of the creed's EFFECTIVE target DSD rate. The
 * Engine never LOWERS a persisted user value (the standing idiom is "stored intent never rewritten, the
 * effective value derived and confessed"): a step-down sets a cap that lives in memory (connection
 * scoped), the stored rate stays byte-identical, and the cap clears when the connection ends or the
 * listener selects (`PlaybackEngine.clearModulatedRateCap`). Compared by bit rate, never by enum order.
 *
 * Two legs, in order:
 *  1. The DAC leg ([storedRateOnDac]): the stored rate as the DAC can take it - clamped DOWN to the
 *     highest rate it carries, an unset store resolving to its lowest. Null (no rate) when the DAC
 *     cannot reach it; the classifier then refuses the track typed (E36 NO_NATIVE_ALT), never a clamp-up.
 *  2. The cap leg: `min(dacStored, cap)` - UNLESS that rate fails [modulatedRateRefusal] for THIS
 *     source while a higher rate no greater than the DAC-resolved stored rate passes: then the lowest
 *     admissible rate at or above the cap. A cap exists to relieve a stall; it must never turn a stall
 *     into a skip (a 384 kHz track under a DSD64 cap would be refused typed, E36, where DSD128 plays).
 *     It never rises above the DAC-resolved stored rate, and when no rate in `[cap, stored]` is
 *     admissible the answer stays `min(stored, cap)`. A cap the DAC cannot carry is ignored (a cap is
 *     placed from the DAC's own rates and cleared with the connection, so this is defensive only).
 *     [sourceRateHz] null (no source known yet, or a reader that has none) -> `min(stored, cap)`.
 *
 * Read by every classify call site that passes the creed's target rate (both lambdas), by the
 * structural-divergence clause (with the ACTIVE session's source rate), by the dispatcher's capture and
 * by the picker - they all receive THIS value, so they cannot disagree.
 */
internal fun effectiveModulatedRate(
    stored: DsdRate?,
    cap: DsdRate?,
    dac: DsdCapabilityScanner.DacDsdProfile?,
    sourceRateHz: Int?,
): DsdRate? {
    val ceiling = storedRateOnDac(stored, dac) ?: return null
    val base = cap?.takeIf { it.bitRateHz < ceiling.bitRateHz && modulatedRateDacRefusal(dac, it) == null } ?: ceiling
    if (base == ceiling || sourceRateHz == null) return base
    if (modulatedRateRefusal(dac, sourceRateHz, base) == null) return base
    return DsdModulatorSupport.TARGET_RATES
        .filter { it.bitRateHz > base.bitRateHz && it.bitRateHz <= ceiling.bitRateHz }
        .sortedBy { it.bitRateHz }
        .firstOrNull { modulatedRateRefusal(dac, sourceRateHz, it) == null }
        ?: base
}

/**
 * Why the rate in force differs from the listener's stored choice: the
 * single classification behind the picker's confession line, derived from the PUBLISHED stored rate and
 * cap and the DAC leg - never from a copy. Source-less (the picker has no track).
 */
internal sealed interface ModulatedRateConfession {
    /** Effective == stored, or no DAC rate to speak of: the line is absent. */
    data object None : ModulatedRateConfession

    /** The store is unset; [using] is this DAC's lowest rate. */
    data class Unset(val using: DsdRate) : ModulatedRateConfession

    /** The DAC carries nothing at [stored]; [using] is the highest it does carry below it. */
    data class ClampedToDac(val stored: DsdRate, val using: DsdRate) : ModulatedRateConfession

    /** The DAC's lowest rate [dacLowest] lies above [stored]: no rate applies and tracks are refused typed. */
    data class BelowDacFloor(val stored: DsdRate, val dacLowest: DsdRate) : ModulatedRateConfession

    /** The Engine holds the rate at [using] (a connection-scoped step-down cap); the stored rate is untouched. */
    data class HeldByEngine(val using: DsdRate) : ModulatedRateConfession
}

/** The rate the picker's dropdown shows and the confession names: the effective rate with no source known. */
internal fun modulatedPickerEffectiveRate(
    stored: DsdRate?,
    cap: DsdRate?,
    dac: DsdCapabilityScanner.DacDsdProfile?,
): DsdRate? = effectiveModulatedRate(stored, cap, dac, sourceRateHz = null)

/**
 * The ONE classification of the picker's confession (see [ModulatedRateConfession]). The Engine's hold
 * outranks the DAC clamp and the unset default when it binds (it is the lowest of the three and the one
 * that can change without the listener's act).
 */
internal fun modulatedRateConfession(
    stored: DsdRate?,
    cap: DsdRate?,
    dac: DsdCapabilityScanner.DacDsdProfile?,
): ModulatedRateConfession {
    // No admissible rate at all: the creed's row is refused and greyed with its own reason
    // ([fidelityPolicyRefusalFor] keys on this same set), so there is nothing to confess here.
    val lowest = modulatedDacAdmissibleRates(dac).firstOrNull() ?: return ModulatedRateConfession.None
    // An unset store resolves to `lowest`, so a null here means a STORED rate below the DAC's floor.
    val dacResolved = storedRateOnDac(stored, dac)
        ?: return ModulatedRateConfession.BelowDacFloor(checkNotNull(stored), lowest)
    val effective = checkNotNull(modulatedPickerEffectiveRate(stored, cap, dac))
    return when {
        effective.bitRateHz < dacResolved.bitRateHz -> ModulatedRateConfession.HeldByEngine(effective)
        stored == null -> ModulatedRateConfession.Unset(dacResolved)
        dacResolved != stored -> ModulatedRateConfession.ClampedToDac(stored, dacResolved)
        else -> ModulatedRateConfession.None
    }
}

/**
 * The next rate BELOW [from] the Engine may step down to: the highest modulator target
 * ([DsdModulatorSupport.TARGET_RATES]) that is strictly lower than [from] by bit rate, is on the DAC's
 * admissible list ([modulatedDacAdmissibleRates]: a witnessed native alternate), and - when the playing source's rate ([sourceRateHz]) is known - passes
 * [modulatedRateRefusal] for it, so a step-down never lands on a rate the classifier would refuse for this
 * track and turn a stall into a skip. Null at the FLOOR: no lower eligible rate exists.
 *
 * Known gap: with [sourceRateHz] unknown only the DAC leg is applied, so the step
 * can land on a rate this source cannot reach; [effectiveModulatedRate] then lifts the effective rate to
 * the lowest admissible one at classify time, so the cost is one extra restart, never a skip.
 */
internal fun nextLowerModulatedRate(
    from: DsdRate,
    dac: DsdCapabilityScanner.DacDsdProfile?,
    sourceRateHz: Int?,
): DsdRate? {
    return modulatedDacAdmissibleRates(dac)
        .filter { it.bitRateHz < from.bitRateHz }
        .filter { sourceRateHz == null || modulatedRateRefusal(dac, sourceRateHz, it) == null }
        .maxByOrNull { it.bitRateHz }
}

/**
 * The typed error bubble for a step-down ([ErrorCode.MODULATOR_STEPPED_DOWN]): [from] is the rate the
 * STARVING SESSION was running (not the listener's stored or the current effective rate), [to] the rate
 * playback will RESUME at (the lowered cap, or, when the listener had already stored a rate at or below
 * the step, that stored rate: the confession never names a rate the restart will not use). A plain
 * sentence naming both rates; it blames neither the device nor the
 * phone, and it states that the rate the listener selected is KEPT (the cap is the Engine's, never a
 * rewrite of the stored value). The detail is stable for a given pair of rates, so a repeat folds by
 * count in the inbox instead of stacking.
 */
internal fun modulatorSteppedDownError(from: DsdRate, to: DsdRate, id: Long = System.nanoTime()): EngineError =
    EngineError(
        id = id,
        code = ErrorCode.MODULATOR_STEPPED_DOWN,
        summary = "Playback could not keep the transport fed at ${from.displayName}; the Engine has lowered " +
            "the DSD rate to ${to.displayName} and will resume there. The rate you selected is kept " +
            "[${ErrorCode.MODULATOR_STEPPED_DOWN}]",
        detail = "from ${from.displayName} to ${to.displayName}",
    )

/**
 * The typed confession of loop-stability resets ([ErrorCode.MODULATOR_OVERLOAD]): the modulator's loop
 * state left its stable range and was reset, an event independent of any starvation verdict. The text
 * carries no count, so repeats fold into one tallied entry.
 */
internal fun modulatorOverloadError(id: Long = System.nanoTime()): EngineError =
    EngineError(
        id = id,
        code = ErrorCode.MODULATOR_OVERLOAD,
        summary = "The DSD modulator exceeded its stable range and was reset " +
            "[${ErrorCode.MODULATOR_OVERLOAD}]",
        detail = "The modulator's state left its stable range and was reset.",
    )

/**
 * The typed confession of the NON-FINITE arm of [ErrorCode.MODULATOR_INPUT_ALTERED]: at least one sample
 * that was not a finite number reached the modulator and was replaced with zero since the last
 * confession. Constant text with no count, so repeats fold into one tallied entry. It is the only arm of
 * [ErrorCode.MODULATOR_INPUT_ALTERED] that reaches the listener: the clip count rides the diagnostics alone.
 */
internal fun modulatorNonFiniteError(id: Long = System.nanoTime()): EngineError =
    EngineError(
        id = id,
        code = ErrorCode.MODULATOR_INPUT_ALTERED,
        summary = "Some values reaching the DSD modulator were not finite numbers and were replaced with " +
            "zero [${ErrorCode.MODULATOR_INPUT_ALTERED}]",
        detail = "Samples that were not finite numbers were replaced with zero; each is counted in the " +
            "diagnostics export.",
    )

/**
 * The typed confession of a starvation whose cause could not be determined with certainty
 * ([ErrorCode.MODULATED_STARVATION], the "uncertain" arm): the rate is unchanged. It must NOT name the
 * modulator as the cause. The text and detail are constant, so every
 * uncertain starvation folds into one tallied entry; the cause class rides the log and the export.
 */
internal fun modulatorUncertainStarvationError(id: Long = System.nanoTime()): EngineError =
    EngineError(
        id = id,
        code = ErrorCode.MODULATED_STARVATION,
        summary = "Playback ran short of audio under the ${ErrorCode.MODULATED_POLICY_PHRASE}; the cause could " +
            "not be determined with certainty, so the rate is unchanged [${ErrorCode.MODULATED_STARVATION}]",
        detail = "Audio ran short; cause not determined; rate unchanged.",
    )

/**
 * The typed confession of a CERTAIN cost starvation at the FLOOR ([ErrorCode.MODULATED_STARVATION], the
 * "floor" arm): [rate] is the session's rate and no lower DSD rate is available, so the rate is
 * unchanged. The rate is in the text, so a different floor folds separately.
 */
internal fun modulatorStarvationAtFloorError(rate: DsdRate, id: Long = System.nanoTime()): EngineError =
    EngineError(
        id = id,
        code = ErrorCode.MODULATED_STARVATION,
        summary = "Playback ran short of audio at ${rate.displayName} and no lower DSD rate is available; " +
            "the rate is unchanged [${ErrorCode.MODULATED_STARVATION}]",
        detail = "Audio ran short at ${rate.displayName}; no lower DSD rate is available.",
    )

/**
 * The typed confession of a CERTAIN cost starvation on a modulated session whose creed has since been LEFT
 * ([ErrorCode.MODULATED_STARVATION], the "policy left" arm): the
 * cause IS known, so this must not say it is not (the "uncertain" arm), and a lower rate may well exist, so it must
 * not say there is none (the "floor" arm). It says what is true: the session is still running at [rate] under the
 * policy it was built for, the listener has since changed the policy, and the rate is unchanged for the rest of the
 * track (a policy change takes effect at the next track). The rate is in the text, so a different rate folds
 * separately. Blames neither the device nor the phone.
 */
internal fun modulatorStarvationPolicyLeftError(rate: DsdRate, id: Long = System.nanoTime()): EngineError =
    EngineError(
        id = id,
        code = ErrorCode.MODULATED_STARVATION,
        summary = "Playback ran short of audio at ${rate.displayName} under the ${ErrorCode.MODULATED_POLICY_PHRASE}; " +
            "the policy has since been changed, so the rate is unchanged for the rest of this track " +
            "[${ErrorCode.MODULATED_STARVATION}]",
        detail = "Audio ran short at ${rate.displayName}; the policy was changed; the rate is unchanged until the next track.",
    )

/**
 * The listener-facing summary of the ADMISSION FLOOR (the first fill of a modulated launch proved
 * [rateName] unsustainable and no lower DSD rate is available): shared by both humanizer tables, which
 * append the code. No telemetry, no device blame.
 */
internal fun modulatedAdmissionFloorSummary(rateName: String): String =
    "Playback could not start: $rateName cannot be sustained and no lower DSD rate is available."

/**
 * The rate named in an admission-floor raw text (`"<stall marker>: DSD256 <floor marker>"`), for the
 * coordinator's raw-text humanizer; a generic phrase when the text names none.
 */
internal fun admissionFloorRateNameIn(raw: String): String =
    Regex("""(DSD\d+) ${Regex.escape(ErrorCode.MODULATED_ADMISSION_FLOOR_MARKER)}""").find(raw)?.groupValues?.get(1)
        ?: "the DSD rate in use"

/**
 * What the Engine does with a modulator-cost verdict. The decisions live here so they are
 * unit-testable without an Engine; the Engine binds the lambdas to its own state.
 *
 *  - [ModulatorCostVerdict.CostStarvation] (CERTAIN), the creed live: step down from the starving SESSION's
 *    rate - set the cap to the next lower eligible rate (only when that rate is below the effective rate, or
 *    when no effective rate is known; otherwise the restart resumes at the effective rate and the cap is left
 *    as it is, see [ModulatorStepDown.step]), raise the error bubble, request the restart. At the FLOOR
 *    (no lower rate): ONE typed [ErrorCode.MODULATED_STARVATION] confession (the "floor" arm); the rate is
 *    unchanged and nothing restarts (the stall fuse still halts a total stall). With the creed LEFT (the live
 *    policy is another, the session is still the modulated one it was built as - a policy change takes
 *    effect at the next track): ONE typed [ErrorCode.MODULATED_STARVATION] confession (the "policy left" arm);
 *    no cap is set and nothing restarts, since a cap and a restart are meaningless to a policy that no longer
 *    holds the creed and the session ends at its boundary.
 *  - [ModulatorCostVerdict.UncertainStarvation]: ONE typed [ErrorCode.MODULATED_STARVATION] confession (the
 *    "uncertain" arm) that names no cause; the rate is untouched and nothing restarts. It confesses whatever
 *    the live policy is: it is keyed on the SESSION being the modulated one.
 *  - [ModulatorCostVerdict.Healthy]: nothing.
 *
 * What is confessed: SUSTAINED starvation on a MODULATED session - every non-healthy verdict that reaches this class
 * for a session that is the modulated family (see [sessionIsModulated]), under the creed or after it was left, and
 * (for the certain verdict) whose session rate is known, reaches the error bubble. Two paths confess NOTHING, by
 * construction: a verdict for a session that is not the modulated family ([Outcome.NOT_CREED]; the watch that
 * raises verdicts already requires the modulating reader, so this is a guard, not a gap), and a certain cost
 * starvation whose session rate is unknown ([Outcome.IGNORED] on `sessionRate() == null`: there is no rate to name or
 * to step down from). The verdicts are edge-triggered upstream (the watch), and a starvation is a verdict only when
 * every sample of the watch's window (at least 2.5 s) starves; a burst that never fills a window is a known limit. The startup and seek windows are gated there.
 */
internal class ModulatorStepDown(
    /**
     * True while the creed (MODULATED_DSD) is the LIVE policy: the step-down cap and its restart are meaningless
     * under any other, so they are keyed on this. The confessions are NOT: see [sessionIsModulated].
     */
    private val creedActive: () -> Boolean,
    /**
     * True while the SESSION being judged is the modulated DSD family (the running session's own pipeline domain,
     * `PacedStreamingSession.isModulatedDsd`, read through the Engine's active session): the fact the confessions
     * are keyed on. The live policy is the wrong key for a confession - it can be changed mid-track while the
     * session it left keeps starving, and a starvation must never be silent for that. The session's own domain is
     * the exact predicate (the watch that raises a verdict already requires the modulating reader, and the Engine's
     * handler is generation-guarded); the session-policy accessor falls back to the live policy in the windows
     * where no snapshot exists, and the captured session rate is non-null on a plain PCM session too.
     */
    private val sessionIsModulated: () -> Boolean,
    /** The rate of the SESSION being judged (the one that is starving) - the step's starting point; null = none. */
    private val sessionRate: () -> DsdRate?,
    /** The EFFECTIVE target rate now for a source of the given rate (the cap may only lower it); null = none. */
    private val effectiveRate: (sourceRateHz: Int?) -> DsdRate?,
    private val dacProfile: () -> DsdCapabilityScanner.DacDsdProfile?,
    /** The playing source's rate, or null when unknown. */
    private val sourceRateHz: () -> Int?,
    /** Sets the Engine-held cap (the stored rate is never touched). */
    private val applyCap: (DsdRate) -> Unit,
    /** Raises the error bubble through the coordinator inbox. */
    private val confess: (EngineError) -> Unit,
) {

    /**
     * What [onVerdict] did. [NOT_CREED]: the session judged is not the modulated family (the verdict cannot
     * apply to it); [CONFESSED_POLICY_LEFT]: a certain cost starvation on a modulated session whose creed was
     * left, confessed without a cap or a restart.
     */
    enum class Outcome { IGNORED, CONFESSED_UNCERTAIN, STEPPED_DOWN, CONFESSED_AT_FLOOR, CONFESSED_POLICY_LEFT, NOT_CREED }

    /** What one evaluation of a step-down from a rate found (see [step]). */
    sealed interface Step {
        /** Stepped down: [resumeAt] is the rate the restart will classify at (the cap, or the effective rate). */
        data class Lowered(val resumeAt: DsdRate) : Step

        /** The creed is live and no lower eligible rate exists: the caller owns the floor's voice. */
        data object AtFloor : Step

        /** The live policy is no longer the creed: nothing was changed or said, and it is NOT the floor. */
        data object CreedLeft : Step
    }

    /**
     * Steps down one eligible rate from [from] (the starving session's rate): the cap is set to the
     * next lower rate only when that rate is BELOW the current effective rate, or when no effective
     * rate is known (a cap never rises), and the bubble names [from] and the rate the restart will actually classify at: the new cap, or the
     * effective rate itself when the step is not below it (the listener already stored a lower rate), so
     * the confession never names a rate the restart will not use. Returns [Step.Lowered] with that resume rate,
     * or [Step.AtFloor] / [Step.CreedLeft] (and changes NOTHING, says nothing) - ONE evaluation, so the caller
     * can tell the two apart without a second read of the live policy: the floor's voice is the caller's, and a
     * creed that was left is not a floor (it must never be confessed as one).
     * [sourceRateHzOverride] names the source being launched when the playing source is not yet the
     * published one (the pre-admission step-down).
     */
    fun step(from: DsdRate, sourceRateHzOverride: Int? = null): Step {
        if (!creedActive()) return Step.CreedLeft
        val sourceHz = sourceRateHzOverride ?: sourceRateHz()
        val to = nextLowerModulatedRate(from, dacProfile(), sourceHz) ?: return Step.AtFloor
        val effective = effectiveRate(sourceHz)
        val resumeAt = if (effective == null || to.bitRateHz < effective.bitRateHz) {
            applyCap(to)
            to
        } else {
            effective
        }
        confess(modulatorSteppedDownError(from, resumeAt))
        Log.w(TAG, "Modulator cost starvation (certain): session ${from.displayName} -> ${resumeAt.displayName} (stored rate untouched)")
        return Step.Lowered(resumeAt)
    }

    /** [step] reduced to the resume rate: null at the floor or with the creed left (changes nothing, says nothing). */
    fun stepDown(from: DsdRate, sourceRateHzOverride: Int? = null): DsdRate? =
        (step(from, sourceRateHzOverride) as? Step.Lowered)?.resumeAt

    /** Acts on a mid-track verdict; [restart] is invoked (once) only after a successful step-down. */
    fun onVerdict(verdict: ModulatorCostVerdict, restart: (reason: String) -> Unit): Outcome = when (verdict) {
        ModulatorCostVerdict.Healthy -> Outcome.IGNORED
        is ModulatorCostVerdict.UncertainStarvation -> when {
            !sessionIsModulated() -> Outcome.NOT_CREED
            else -> {
                Log.w(TAG, "Modulator starvation, cause not certain (${verdict.cause}): confessed, rate untouched, no restart")
                confess(modulatorUncertainStarvationError())
                Outcome.CONFESSED_UNCERTAIN
            }
        }
        is ModulatorCostVerdict.CostStarvation -> when {
            !sessionIsModulated() -> Outcome.NOT_CREED
            else -> {
                val from = sessionRate() ?: return Outcome.IGNORED
                when (val step = step(from)) {
                    is Step.Lowered -> {
                        restart("Modulator step-down to ${step.resumeAt.displayName}")
                        Outcome.STEPPED_DOWN
                    }
                    Step.AtFloor -> {
                        Log.w(TAG, "Modulator cost starvation (certain) at the floor (${from.displayName}): confessed, rate untouched, no restart")
                        confess(modulatorStarvationAtFloorError(from))
                        Outcome.CONFESSED_AT_FLOOR
                    }
                    Step.CreedLeft -> {
                        Log.w(TAG, "Modulator cost starvation (certain) after the creed was left (${from.displayName}): confessed, no cap, no restart")
                        confess(modulatorStarvationPolicyLeftError(from))
                        Outcome.CONFESSED_POLICY_LEFT
                    }
                }
            }
        }
    }

    private companion object {
        const val TAG = "ModulatorStepDown"
    }
}
