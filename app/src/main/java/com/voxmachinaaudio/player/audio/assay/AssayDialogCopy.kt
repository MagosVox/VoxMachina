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

package com.voxmachinaaudio.player.audio.assay

/**
 * The Assay's ~15 authored (i) dialogs.
 *
 * **This is the honesty surface (PI5).** The row shows measured character
 * only ([AssayRowFormat]); this file is the ONLY place a declared value,
 * a "padded"/upsampling reading, or any provenance-adjacent interpretation
 * may appear — and even here, every hedge is paired with a genuine-master
 * counterexample. No dialog may render a verdict.
 *
 * **PI2 — grep-clean.** No string constant below may contain "fake",
 * "genuine" (except where unavoidable as a plain adverb naming the honest
 * counterexample — "a genuine band-limited master" — never as a verdict
 * about *this* file), "lossy", or "transcode".
 *
 * **PI3 — declared value lives here, not on the row.** [AssayDialogCopy]
 * functions below take primitive/measured values only (no [AssayResult],
 * no [com.voxmachinaaudio.player.data.Song]) — the caller (the
 * Compose layer) is responsible for reaching back to `Song`/`SourceMetadata`
 * separately when a declared value belongs in a dialog body, and passing it
 * in explicitly. This file never receives the whole result or song type, so
 * there is no ambient declared-fidelity field to leak.
 *
 * Register: **Codex Machina** — the Codex speaker's own voice, not the
 * Pipeline Card's. Assured, declarative, measured cadence; the Engine acts
 * and confesses in the third person ("The Engine refuses," never "you").
 * Short sentences carrying weight, rhythms of contrast and consequence,
 * vocabulary of measurement and confession deployed precisely. No hedging
 * softeners, no parenthetical glosses, no second-person warmth, no
 * reassurance-register asides. The prose must not read as magazine-explainer
 * ("textbook-teacher, not the tone of the Engine"), even when the em-dash cadence
 * and the hedge doctrine are met. Non-accusatory throughout; every hedge pairs
 * with a genuine-master counterexample. The file and the listener are never
 * the suspect — the measurement names what is present, not how it arrived.
 */
internal object AssayDialogCopy {


    /**
     * Effective bit depth — explains strict-vs-noise-floor, hedges the
     * padding-or-quiet-master possibility, and layers on declared-value
     * context when available.
     *
 * The padding/quiet-master hedge is UNCONDITIONAL whenever
 * `strictBits > floorBits`; it does not depend on [declaredBits] being
 * non-null. The sole call site passes `declaredBits = null` (declared-context
 * enrichment is not wired), so a hedge inside the `declaredBits != null`
 * branch would be dead code — a quiet, genuine 24-bit master would read
 * "16-bit effective" with zero hedge, the exact accusation-shaped failure
 * the hedge exists to prevent. The declared-value sentence is an ADDITIONAL
 * clause layered onto the unconditional hedge, not its sole carrier.
     */
    fun effectiveBitDepth(strictBits: Int?, floorBits: Int?, declaredBits: Int?): String {
        val strictLine = if (strictBits != null) {
            "The highest bit this track ever commanded was bit $strictBits."
        } else {
            "The highest bit this track commanded could not be measured."
        }
        val floorLine = if (floorBits != null) {
            "Beneath the noise floor, $floorBits bits carry signal rather than dither or silence — the figure the row reports."
        } else {
            "The noise floor beneath this track could not be measured."
        }
        val hasGap = strictBits != null && floorBits != null && strictBits > floorBits
        val hedgeLine = if (hasGap) {
            " Two readings fit the gap between them: bits padded on without carrying resolution, or a quiet, restrained master that never reaches every bit its format holds room for. The measurement alone cannot separate the two."
        } else {
            ""
        }
        val declaredLine = if (declaredBits != null && hasGap) {
            " The file declares itself as $declaredBits-bit, for the record."
        } else if (declaredBits != null && floorBits != null && declaredBits <= floorBits) {
            " The declared $declaredBits-bit depth and the measured floor agree."
        } else {
            ""
        }
        return "$strictLine $floorLine$hedgeLine$declaredLine"
    }

    /** Effective bandwidth — states the dBFS floor, hedges upsampling as a
     *  possibility, pairs with the band-limited-master counterexample. Notes
     *  the floor is not yet field-validated (EI6 open item). */
    fun effectiveBandwidth(edgeHz: Double?, floorDbfs: Double?): String {
        val floor = floorDbfs?.let { "%.0f".format(it) } ?: "-130"
        val edgeDescription = if (edgeHz != null) {
            "Measurable content extends to ${formatKhzForCopy(edgeHz)}. Above it, nothing reaches $floor dBFS."
        } else {
            "This track's upper edge could not be measured."
        }
        return "$edgeDescription A sharp cutoff there can mean the file was upsampled from a narrower-band source. But genuine masters are band-limited too — analog tape, older recordings, acoustic instruments that never produced energy that high. The measurement names what is present, not how it arrived. The $floor dBFS floor itself is not yet field-validated against real hi-res masters — an early instrument of the Engine, not a settled standard."
    }

    /** Spectral edge — describes only the edge *frequency*, no distinct
     *  sharpness figure (none is computed), left-channel-only honesty. */
    fun spectralEdge(edgeHz: Double?): String {
        val edgeDescription = if (edgeHz != null) {
            "The measured edge — the highest frequency still carrying energy — sits at ${formatKhzForCopy(edgeHz)}."
        } else {
            "The spectral edge could not be measured for this track."
        }
        return "$edgeDescription A frequency, and nothing more. It says nothing of how steep or gradual the roll-off is, and no separate sharpness figure is computed. The reading is taken from the left channel only, not both channels in symmetry."
    }

    /** Noise floor — plain measurement explanation. */
    fun noiseFloor(): String =
        "The average level of this track's quietest spectrum — the hiss or dither beneath the music. Lower, more negative, means a quieter background. This measures the file's content. Not the DAC, and not the room it plays in."


    fun peak(): String =
        "The highest single-sample level anywhere in the track, in dBFS, where 0 dBFS marks full scale. A reading above 0 dBFS on a float decode names an inter-sample over: the reconstructed waveform briefly exceeds full scale though no individual sample does."

    fun rms(): String =
        "The average level across the whole track, in dBFS — root-mean-square. A loudness-adjacent figure, and a distinct one from the LUFS measurement below, which follows a standardized perceptual-loudness reckoning."

    fun crestFactor(): String =
        "Crest factor — peak measured against RMS, shown here as \"DR\" — is the shipped proxy for dynamic range. Higher means the peaks stand further above the average. Lower means the track holds closer to its own ceiling throughout. A per-track figure, and not the album-scoped DR14/TT-meter standard some mastering communities keep."

    fun integratedLoudness(): String =
        "Integrated loudness, reckoned to the EBU R128 / ITU-R BS.1770-4 standard — LUFS — the same measurement family streaming services and broadcasters use for loudness normalization. Computed standalone here. It commands no playback-level adjustment in the Engine."

    fun loudnessRange(): String =
        "Loudness range, per EBU Tech 3342, names how far the track's loudness moves across its duration. A wide range swings between quiet and loud passages. A narrow range holds steady throughout."

    fun truePeak(): String =
        "A companion figure to the peak level above — reconstructed, not merely sampled. True peak estimates the highest level the analog waveform reaches between samples, by 4x oversampling; it can exceed the plain sample peak. Above 0 dBTP, the file may clip on a real DAC's analog output stage though no digital sample sits at full scale."

    fun dcOffset(): String =
        "A non-zero average level in a channel's waveform — a constant bias riding beneath the music. Small offsets are common and ordinarily inaudible. Larger ones can reduce usable headroom, or, on some equipment, produce a faint thump at track transitions."


    fun monoInStereo(): String =
        "Every sample in the left channel matched the right, throughout the track — monaural content carried in a stereo container. A measurement of the source, not a verdict against it: older masters, spoken word, some singles are built this way by design."

    fun phase(): String =
        "Every sample in one channel stood the exact inverse of the other, throughout the track — left and right cancel when summed to mono. A defect measurement: out-of-phase stereo ordinarily marks a mastering or transfer error, not an intentional effect."

    fun correlation(): String =
        "Inter-channel correlation measures how alike the left and right channels are — from -1.0, fully inverted, through 0.0, unrelated or wide, to +1.0, identical or mono. Most stereo music sits well above 0. A stereo-width measurement, not a pass/fail figure."


    fun clipping(): String =
        "A clipped sample struck the format's full-scale ceiling — the true waveform demanded more room than the format allowed. A handful of clipped samples in a loud, heavily-limited master is common, and seldom audible; a large count, or long consecutive runs, are more likely to be heard as distortion. This count spans the whole track — the reading is final, with no unread remainder to raise it."

    fun silencePadding(): String =
        "Leading and trailing silence is digital silence — exact zero, or near enough — standing before the first sound and after the last. A brief stretch is ordinary. A long one may mark an encoding artifact, a ripping quirk, or a gap the mastering engineer set there by design."


    private fun formatKhzForCopy(hz: Double): String {
        val khz = hz / 1000.0
        return if (khz == khz.toLong().toDouble()) "${khz.toLong()} kHz" else "%.2f kHz".format(khz)
    }
}
