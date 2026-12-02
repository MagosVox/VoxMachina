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

package com.voxmachinaaudio.player.heretical

import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.heretical.route.HereticalRouteSelection
import com.voxmachinaaudio.player.heretical.session.SinkDecision
import com.voxmachinaaudio.player.heretical.session.SinkSelector
import com.voxmachinaaudio.player.heretical.session.SourceFormat
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * S1 empty-snapshot equivalence — gate-close blocking condition.
 *
 * Rite of the Silenced Augur §IX [P1·test-law]: prove that the probe-less [SinkSelector.decide]
 * returns [SinkDecision.TryAAudio] for speaker and wired routes across representative source
 * formats. This pins the invariant that excising the probe does not suppress the AAudio petition
 * for any eligible route.
 *
 * ## Background (§II S1 equivalence)
 *
 * Pre-excision, an empty probe snapshot (`emptyMap()`) was already the dominant production path
 * — it caused both `effectiveI16Supported` and `effectiveFloatSupported` to be false, which
 * caused `bothTimedOut=true`, which forced `TryAAudio` by §III.D (runtime open is authoritative).
 * The post-excision selector takes the same path unconditionally: eligible routes always attempt
 * `TryAAudio`.
 *
 * ## Test axes
 *
 * S1.1 Speaker + i16 source + DSP off → TryAAudio (integer passthrough-eligible path).
 * S1.2 Speaker + float source + DSP off → TryAAudio (float EXCLUSIVE request).
 * S1.3 Speaker + i16 source + DSP on → TryAAudio (DSP-compelled float pipeline).
 * S1.4 Wired + i16 source + DSP off → TryAAudio (equal billing with speaker).
 * S1.5 Wired + float source + DSP off → TryAAudio (float EXCLUSIVE on wired).
 *
 * Law XXV: no re-modelled predicate — tests call the real [SinkSelector.decide] directly.
 */
class SinkSelectorS1Test {

    private val i16Source48k   = SourceFormat(sampleRateHz = 48_000, bitDepth = 16, isFloat = false)
    private val floatSource48k = SourceFormat(sampleRateHz = 48_000, bitDepth = 0,  isFloat = true)
    private val speaker        = HereticalRouteSelection.BuiltInSpeaker
    private val wired          = HereticalRouteSelection.WiredHeadset

    /**
     * S1.1: Speaker + i16 source + DSP off → TryAAudio.
     *
     * Pre-probe-excision, an empty snapshot took this path (bothTimedOut → TryAAudio).
     * Post-excision, Case 1 (integer source, DSP off) always returns TryAAudio. Invariant pinned.
     */
    @Test
    fun speaker_i16Source_dspOff_producesTryAAudio() {
        val decision = SinkSelector.decide(
            policy    = FidelityPolicy.PENITENT,
            route     = speaker,
            format    = i16Source48k,
            dspActive = false,
        )
        assertTrue(
            "S1.1: Speaker + i16 source + DSP off must produce TryAAudio (probe-less, §III.D authoritative). " +
                "Empty-snapshot equivalence: pre-excision emptyMap() took the same path via bothTimedOut.",
            decision is SinkDecision.TryAAudio,
        )
    }

    /**
     * S1.2: Speaker + float source + DSP off → TryAAudio.
     *
     * Float source → Case 3 (float source, DSP off) → TryAAudio with float EXCLUSIVE request.
     */
    @Test
    fun speaker_floatSource_dspOff_producesTryAAudio() {
        val decision = SinkSelector.decide(
            policy    = FidelityPolicy.PENITENT,
            route     = speaker,
            format    = floatSource48k,
            dspActive = false,
        )
        assertTrue(
            "S1.2: Speaker + float source + DSP off must produce TryAAudio (probe-less, §III.D authoritative).",
            decision is SinkDecision.TryAAudio,
        )
    }

    /**
     * S1.3: Speaker + i16 source + DSP on → TryAAudio.
     *
     * DSP compels float domain → Case 2 (integer source, DSP on) → TryAAudio with float request.
     */
    @Test
    fun speaker_i16Source_dspOn_producesTryAAudio() {
        val decision = SinkSelector.decide(
            policy    = FidelityPolicy.PENITENT,
            route     = speaker,
            format    = i16Source48k,
            dspActive = true,
        )
        assertTrue(
            "S1.3: Speaker + i16 source + DSP on must produce TryAAudio (DSP-compelled float pipeline).",
            decision is SinkDecision.TryAAudio,
        )
    }

    /**
     * S1.4: Wired + i16 source + DSP off → TryAAudio.
     *
     * Wired route is eligible for EXCLUSIVE (§G1 Wired Petition). Probe-less path always → TryAAudio.
     * Pre-excision, the bothUnavailable veto was the only way to suppress TryAAudio on wired —
     * that veto is now structurally unreachable.
     */
    @Test
    fun wired_i16Source_dspOff_producesTryAAudio() {
        val decision = SinkSelector.decide(
            policy    = FidelityPolicy.PENITENT,
            route     = wired,
            format    = i16Source48k,
            dspActive = false,
        )
        assertTrue(
            "S1.4: Wired + i16 source + DSP off must produce TryAAudio (probe-less; bothUnavailable veto retired).",
            decision is SinkDecision.TryAAudio,
        )
    }

    /**
     * S1.5: Wired + float source + DSP off → TryAAudio.
     *
     * Confirms wired route returns TryAAudio for float sources as well — the probe had no wired
     * float-specific veto; this is a positive regression pin.
     */
    @Test
    fun wired_floatSource_dspOff_producesTryAAudio() {
        val decision = SinkSelector.decide(
            policy    = FidelityPolicy.PENITENT,
            route     = wired,
            format    = floatSource48k,
            dspActive = false,
        )
        assertTrue(
            "S1.5: Wired + float source + DSP off must produce TryAAudio (probe-less, §III.D authoritative).",
            decision is SinkDecision.TryAAudio,
        )
    }
}
