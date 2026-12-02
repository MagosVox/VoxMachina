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

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Production-lookup contract for [PayloadFormat.gainShiftBits].
 *
 * The instrumented [NativeGainPathTest] harness injects gainShiftBits as a test
 * parameter, bypassing the production Kotlin extension function. This test asserts
 * the production lookup returns the correct value for every PayloadFormat enum.
 *
 * A WL-FC*N* implementer who sets the wrong constant in NativeUsbByteSink.kt's
 * `when` would ship byte-corruption past all NativeGainPathTest fixtures; this
 * test is the regression guard for that defect class.
 */
class NativeUsbByteSinkTest {

    // Rite of the True Fathom: closed-state contract for the new depth getters.
    // Without opening (no JNI load), isOpen=false short-circuits both methods to 0.

    @Test
    fun sourceDepthBytes_returnsZeroWhenClosed() {
        val sink = NativeUsbByteSink()
        assertEquals(0, sink.sourceDepthBytes())
    }

    @Test
    fun inflightUrbCount_returnsZeroWhenClosed() {
        val sink = NativeUsbByteSink()
        assertEquals(0, sink.inflightUrbCount())
    }

    @Test
    fun pipelineDepthBytes_returnsZeroWhenClosed() {
        // Precedent posture preserved.
        val sink = NativeUsbByteSink()
        assertEquals(0, sink.pipelineDepthBytes())
    }

    // Rite of the True Reservoir: the sink's budget-derived properties default to the one cap and to no override.

    // TA1 (what tested): a fresh NativeUsbByteSink carries maxInflightMs = 100 (hand literal) and it equals
    //   TransportBudget.MAX_INFLIGHT_MS.
    // TA2 (user-observable): a sink never opened with a budget (and every sync type) sends at most 100 ms
    //   ahead; the synchronous 300 ms default is gone.
    // TA3: Rite of the True Reservoir D2/I4 (one in-flight cap, 100 ms).
    // Fails if: the property default returns to 300 or to a per-sync-type figure.
    @Test
    fun maxInflightMs_defaultsToTheOneHundredMsCap() {
        val sink = NativeUsbByteSink()
        assertEquals(100, sink.maxInflightMs)
        assertEquals(TransportBudget.MAX_INFLIGHT_MS, sink.maxInflightMs)
    }

    // TA1 (what tested): a fresh NativeUsbByteSink carries reservoirCapacityOverrideBytes = 0 (hand literal), native's
    //   sentinel for "no override, the default ring" (the factory maps a null session override to 0).
    // TA2 (user-observable): a listener who has not touched the Reservoir Depth slider gets the stream's
    //   default ring.
    // TA3: Rite of the True Reservoir I2/D3 (a null override is the default ring).
    // Fails if: the property defaults to a non-zero figure.
    @Test
    fun reservoirCapacityOverrideBytes_defaultsToNoOverride() {
        assertEquals(0, NativeUsbByteSink().reservoirCapacityOverrideBytes)
    }

    @Test
    fun gainShiftBits_returnsExpectedValueForEveryPayloadFormat() {
        assertEquals(0, PayloadFormat.S16_LE.gainShiftBits())
        assertEquals(0, PayloadFormat.S24_3LE.gainShiftBits())
        assertEquals(8, PayloadFormat.S24_IN_32.gainShiftBits())
        assertEquals(-24, PayloadFormat.S24_IN_32_LSB.gainShiftBits())   // LSB-justified, 24 effective bits: the negated count selects the native 24-bit rails (SetGainShiftEncoded)
        assertEquals(0, PayloadFormat.S32_LE.gainShiftBits())
        assertEquals(0, PayloadFormat.DSD_RAW.gainShiftBits())
        assertEquals(0, PayloadFormat.DOP_24.gainShiftBits())
        assertEquals(8, PayloadFormat.S16_IN_S24_3LE.gainShiftBits())
        assertEquals(16, PayloadFormat.S16_IN_4BYTE_SUBSLOT.gainShiftBits())
    }
}
