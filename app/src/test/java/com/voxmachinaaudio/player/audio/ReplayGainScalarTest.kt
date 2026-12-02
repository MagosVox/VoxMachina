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

package com.voxmachinaaudio.player.audio

import com.voxmachinaaudio.player.audio.diagnostics.ReplayGainTags
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Rite of Calibrated Measure — Gate 2 scalar tests.
 *
 * Exercises [ReplayGainScalar.compute] in isolation — pure function, no engine or
 * DataStore dependencies. All eleven cases mandated by the Gate 2 campaign doc.
 */
class ReplayGainScalarTest {

    // ---- Helper constants ----

    private val trackOnlyTags = ReplayGainTags(
        trackGainDb = -2.0f,
        albumGainDb = null,
        trackPeakLinear = 0.95f,
        albumPeakLinear = null,
    )

    private val fullAlbumTags = ReplayGainTags(
        trackGainDb = -2.0f,
        albumGainDb = -4.0f,
        trackPeakLinear = 0.95f,
        albumPeakLinear = 0.90f,
    )

    // ---- Case 1 — enabled=false → 1.0f ----

    @Test
    fun `enabled false returns unity`() {
        val result = ReplayGainScalar.compute(
            enabled = false,
            mode = ReplayGainMode.TRACK,
            tags = trackOnlyTags,
            isOpus = false,
        )
        assertEquals("RG disabled must return 1.0f", 1.0f, result, 0.0001f)
    }

    // ---- Case 2 — isOpus=true → 1.0f (mode ignored) ----

    @Test
    fun `opus source returns unity regardless of mode`() {
        for (mode in ReplayGainMode.entries) {
            val result = ReplayGainScalar.compute(
                enabled = true,
                mode = mode,
                tags = trackOnlyTags,
                isOpus = true,
            )
            assertEquals("Opus must return 1.0f (mode=$mode)", 1.0f, result, 0.0001f)
        }
    }

    // ---- Case 3 — null tags → 1.0f ----

    @Test
    fun `null tags returns unity`() {
        val result = ReplayGainScalar.compute(
            enabled = true,
            mode = ReplayGainMode.TRACK,
            tags = null,
            isOpus = false,
        )
        assertEquals("Null tags must return 1.0f", 1.0f, result, 0.0001f)
    }

    // ---- Case 4 — TRACK mode selects trackGainDb ----

    @Test
    fun `track mode selects trackGainDb`() {
        // trackGainDb = -2.0f → adjustedDb = -7.0f → 10^(-7/20) ≈ 0.4467f
        val result = ReplayGainScalar.compute(
            enabled = true,
            mode = ReplayGainMode.TRACK,
            tags = fullAlbumTags,    // albumGainDb = -4.0f should be ignored
            isOpus = false,
        )
        val expected = Math.pow(10.0, (-2.0f + ReplayGainScalar.CLASSIC_RG_TO_R128_OFFSET_DB) / 20.0).toFloat()
        assertEquals("TRACK mode must use trackGainDb", expected, result, 0.0001f)
    }

    // ---- Case 5 — ALBUM mode selects albumGainDb ----

    @Test
    fun `album mode selects albumGainDb`() {
        // albumGainDb = -4.0f → adjustedDb = -9.0f → 10^(-9/20) ≈ 0.3548f
        val result = ReplayGainScalar.compute(
            enabled = true,
            mode = ReplayGainMode.ALBUM,
            tags = fullAlbumTags,
            isOpus = false,
        )
        val expected = Math.pow(10.0, (-4.0f + ReplayGainScalar.CLASSIC_RG_TO_R128_OFFSET_DB) / 20.0).toFloat()
        assertEquals("ALBUM mode must use albumGainDb", expected, result, 0.0001f)
    }

    // ---- Case 6 — -5 dB offset applied (0.0 dB classic → -5.0 dB adjusted) ----

    @Test
    fun `classic RG zero dB is adjusted by -5 dB offset`() {
        // 0.0 dB classic RG → adjustedDb = -5.0 dB → 10^(-5/20) = 0.5623f
        val tags = ReplayGainTags(trackGainDb = 0.0f, albumGainDb = null, trackPeakLinear = null, albumPeakLinear = null)
        val result = ReplayGainScalar.compute(
            enabled = true,
            mode = ReplayGainMode.TRACK,
            tags = tags,
            isOpus = false,
        )
        val expected = Math.pow(10.0, -5.0 / 20.0).toFloat()  // ≈ 0.5623f
        assertEquals("0 dB classic RG must produce 0.5623 linear after -5 dB offset", expected, result, 0.0001f)
    }

    // ---- Case 7 — missing gain tag (no trackGainDb) → 1.0f ----

    @Test
    fun `missing track gain tag returns unity`() {
        val tags = ReplayGainTags(trackGainDb = null, albumGainDb = null, trackPeakLinear = null, albumPeakLinear = null)
        val result = ReplayGainScalar.compute(
            enabled = true,
            mode = ReplayGainMode.TRACK,
            tags = tags,
            isOpus = false,
        )
        assertEquals("Missing trackGainDb must return 1.0f", 1.0f, result, 0.0001f)
    }

    // ---- Case 8 — peak ceiling clamp (boost capped to 1/peak) ----

    @Test
    fun `peak ceiling clamp limits boost to 1 over peak`() {
        // trackGainDb = +12.0f, peak = 0.5f:
        //   adjustedDb = 12 − 5 = +7.0f → linear = 10^(7/20) ≈ 2.2387
        //   peak ceiling: minOf(2.2387, 1/0.5 = 2.0) = 2.0
        //   Full Measure: no attenuation clamp; scalar delivered at 2.0f.
        // Clip safety is guaranteed by the ceiling: any sample at the declared peak
        // (|s| ≤ 0.5 * full_scale) multiplied by 2.0 lands at exactly full_scale — no overshoot.
        val tags = ReplayGainTags(
            trackGainDb = 12.0f,
            albumGainDb = null,
            trackPeakLinear = 0.5f,
            albumPeakLinear = null,
        )
        val result = ReplayGainScalar.compute(enabled = true, mode = ReplayGainMode.TRACK, tags = tags, isOpus = false)
        assertEquals("Peak ceiling must cap boost at 1/peak (= 2.0f here)", 2.0f, result, 0.0001f)
    }

    // ---- Case 9 — peak = 0 guard (no clamp, no crash) ----

    @Test
    fun `peak zero does not clamp and does not crash`() {
        // trackGainDb = 0.0f → adjustedDb = -5.0f → linear ≈ 0.562f (sub-unity, no ceiling fires)
        val tags = ReplayGainTags(
            trackGainDb = 0.0f,
            albumGainDb = null,
            trackPeakLinear = 0.0f,  // zero peak — must not trigger 1/peak (division by zero)
            albumPeakLinear = null,
        )
        val result = ReplayGainScalar.compute(enabled = true, mode = ReplayGainMode.TRACK, tags = tags, isOpus = false)
        val expected = Math.pow(10.0, -5.0 / 20.0).toFloat()
        assertEquals("Peak=0 must skip ceiling (no divide-by-zero) and return the raw linear value",
            expected, result, 0.0001f)
    }

    // ---- Non-finite peak is rejected by the ceiling guard (Rite of Full Measure) ----

    @Test
    fun `peak Infinity is treated as invalid peak and refuses boost`() {
        // Native parser rejects strtof Infinity results; Kotlin defence-in-depth still
        // treats +Infinity as an invalid peak under the peak-required doctrine. Effect:
        // the peak is not valid → boost refused → scalar clamped to 1.0f, same as peakless.
        // Fails safe: no 1.0f / +Infinity = 0.0f silencing bug.
        val tags = ReplayGainTags(
            trackGainDb = 12.0f,
            albumGainDb = null,
            trackPeakLinear = Float.POSITIVE_INFINITY,
            albumPeakLinear = null,
        )
        val result = ReplayGainScalar.compute(enabled = true, mode = ReplayGainMode.TRACK, tags = tags, isOpus = false)
        assertEquals("Non-finite peak is invalid — boost refused (clamp to 1.0f)",
            1.0f, result, 0.0001f)
    }

    @Test
    fun `non-finite gain falls back to unity via terminal sanity check`() {
        // Pathological input: trackGainDb = +Infinity (not reachable in production after
        // native parser fix, but the terminal sanity check in compute() guarantees a
        // finite scalar reaches GainController).
        val tags = ReplayGainTags(
            trackGainDb = Float.POSITIVE_INFINITY,
            albumGainDb = null,
            trackPeakLinear = null,
            albumPeakLinear = null,
        )
        val result = ReplayGainScalar.compute(enabled = true, mode = ReplayGainMode.TRACK, tags = tags, isOpus = false)
        assertEquals("Non-finite computed scalar must fall back to unity (terminal sanity)",
            1.0f, result, 0.0001f)
    }

    // ---- Case 10 — peak-required boost doctrine: boost refused without peak tag ----

    @Test
    fun `positive gain without peak tag has boost refused and clamps to unity`() {
        // trackGainDb = +10.0f → adjustedDb = +5.0f → raw linear ≈ 1.7783 (would boost).
        // Peak-required doctrine (Regent ruling 2026-04-17): without a valid peak tag to
        // bound the sample amplitude, the engine refuses to boost and clamps at 1.0f.
        // The track's downward normalisation still works for loud material; quiet material
        // with no peak tag simply does not get lifted.
        val tags = ReplayGainTags(
            trackGainDb = 10.0f,
            albumGainDb = null,
            trackPeakLinear = null,
            albumPeakLinear = null,
        )
        val result = ReplayGainScalar.compute(enabled = true, mode = ReplayGainMode.TRACK, tags = tags, isOpus = false)
        assertEquals("Boost without peak tag must be refused (clamp to 1.0f)", 1.0f, result, 0.0001f)
    }

    @Test
    fun `negative gain without peak tag still attenuates normally`() {
        // Peak-required doctrine affects boost only. Attenuation must remain unaffected —
        // loud tracks still get normalised downward even when no peak tag is present.
        // trackGainDb = -6.0f → adjustedDb = -11.0f → linear ≈ 0.2818f (attenuation).
        val tags = ReplayGainTags(
            trackGainDb = -6.0f,
            albumGainDb = null,
            trackPeakLinear = null,
            albumPeakLinear = null,
        )
        val result = ReplayGainScalar.compute(enabled = true, mode = ReplayGainMode.TRACK, tags = tags, isOpus = false)
        val expected = Math.pow(10.0, -11.0 / 20.0).toFloat()
        assertEquals("Attenuation path is unaffected by peak-required boost doctrine",
            expected, result, 0.0001f)
    }

    // ---- Case 11 — negative gain (attenuation) passes through unmodified ----

    @Test
    fun `negative gain produces linear attenuation scalar`() {
        // trackGainDb = -6.0f → adjustedDb = -11.0f → 10^(-11/20) ≈ 0.2818f
        val tags = ReplayGainTags(
            trackGainDb = -6.0f,
            albumGainDb = null,
            trackPeakLinear = null,
            albumPeakLinear = null,
        )
        val result = ReplayGainScalar.compute(enabled = true, mode = ReplayGainMode.TRACK, tags = tags, isOpus = false)
        val expected = Math.pow(10.0, (-6.0f + ReplayGainScalar.CLASSIC_RG_TO_R128_OFFSET_DB) / 20.0).toFloat()
        assertEquals("Attenuation must pass through without ceiling or clamp interference", expected, result, 0.0001f)
    }

    // ---- Case 12 — album fallback: albumGainDb absent, falls back to trackGainDb + trackPeakLinear ----

    @Test
    fun `album mode falls back to track gain when album gain absent`() {
        val trackOnlyTagsWithPeak = ReplayGainTags(
            trackGainDb = -3.0f,
            albumGainDb = null,  // absent → full track fallback
            trackPeakLinear = 0.88f,
            albumPeakLinear = null,
        )
        val result = ReplayGainScalar.compute(
            enabled = true,
            mode = ReplayGainMode.ALBUM,
            tags = trackOnlyTagsWithPeak,
            isOpus = false,
        )
        // Should equal TRACK mode result with same tags (same gain + same peak)
        val expected = ReplayGainScalar.compute(
            enabled = true,
            mode = ReplayGainMode.TRACK,
            tags = trackOnlyTagsWithPeak,
            isOpus = false,
        )
        assertEquals("Album fallback to track gain must equal TRACK result", expected, result, 0.0001f)
    }

    // ---- Case 13 — album mode: albumGainDb present but albumPeakLinear absent → use trackPeakLinear ----

    @Test
    fun `album mode with album gain but no album peak falls back to track peak for ceiling`() {
        // albumGainDb = +12.0f, albumPeakLinear absent, trackPeakLinear = 0.6f
        // adjustedDb = 12 − 5 = +7.0f → linear = 10^(7/20) ≈ 2.239
        // ceiling: minOf(2.239, 1/0.6 ≈ 1.6667) = 1.6667
        // Full Measure: no attenuation clamp; scalar delivered at 1.6667f.
        val tags = ReplayGainTags(
            trackGainDb = -2.0f,
            albumGainDb = 12.0f,
            trackPeakLinear = 0.6f,
            albumPeakLinear = null,   // absent → fall back to trackPeakLinear for ceiling
        )
        val result = ReplayGainScalar.compute(enabled = true, mode = ReplayGainMode.ALBUM, tags = tags, isOpus = false)
        val expected = 1.0f / 0.6f  // ≈ 1.6667
        assertEquals(
            "Album gain with absent album peak must use track peak for ceiling (boost capped at 1/trackPeak)",
            expected, result, 0.0001f,
        )
    }

    // ---- Bonus — CLASSIC_RG_TO_R128_OFFSET_DB constant is -5.0f ----

    @Test
    fun `CLASSIC_RG_TO_R128_OFFSET_DB constant is minus 5`() {
        assertEquals(-5.0f, ReplayGainScalar.CLASSIC_RG_TO_R128_OFFSET_DB, 0.0001f)
    }
}
