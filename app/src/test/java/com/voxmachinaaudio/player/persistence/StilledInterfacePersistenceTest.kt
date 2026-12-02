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

package com.voxmachinaaudio.player.persistence

import com.voxmachinaaudio.player.audio.NativeUsbByteSink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Stilled Interface — Gate 1 persistence + propagation contract tests.
 *
 * Mirrors [ReplayGainPersistenceTest] discipline: the DataStore itself is Android-bound,
 * so this file exercises the same deserialization/coercion logic against the documented
 * defaults and ranges, plus the property-set propagation path from session ctor field
 * to [NativeUsbByteSink] property.
 *
 * The retry BEHAVIOUR is not tested here: it is owned by the native host gtest
 * (test/set_interface_retry_tests.cpp, over set_interface_retry.h) and by SecondAskingTest /
 * PacedStreamingSessionSecondAskingTest (Rite of the Second Asking). An earlier JVM mirror of the
 * old EPROTO/EINTR-only loop was removed because it certified behaviour that rite reversed (F1).
 */
class StilledInterfacePersistenceTest {

    // Mirrors the DataStore coerceIn/default expressions in PlaybackStateStore.

    private fun deserializeDelay(stored: Int?): Int =
        stored ?: PlaybackStateStore.DEFAULT_POST_SET_INTERFACE_DELAY_MS

    private fun deserializeRetry(stored: Int?): Int =
        stored ?: PlaybackStateStore.DEFAULT_SET_INTERFACE_RETRY_COUNT

    private fun deserializeForceReset(stored: Boolean?): Boolean =
        stored ?: PlaybackStateStore.DEFAULT_FORCE_IFACE_RESET

    private fun coerceDelay(value: Int): Int = value.coerceIn(0, 500)
    private fun coerceRetry(value: Int): Int = value.coerceIn(1, 5)

    // ---- Defaults ----

    /**
     * TA1 (what tested): `PlaybackStateStore.DEFAULT_POST_SET_INTERFACE_DELAY_MS`
     *   equals 150, and the unset-key deserialisation expression resolves to
     *   that constant.
     *
     * TA2 (user-observable): A listener who never touches Interface Stilling
     *   gets a 150ms dwell after the conduit opens; reverted to 100ms, the
     *   ddHiFi TC44Grip plays native DSD and DSD Modulated in silence (measured
     *   2026-10-26: silent at exactly 100ms, plays at 50ms and at 150ms or more).
     *
     * TA3 (semantics): Preserves the Rite of the Measured Idle Coda G2 ruling
     *   (`memory/completed/campaign_rite_of_the_measured_idle_coda.md` §8, the
     *   Regent's global default of 150ms); the constant is the single source of
     *   truth (INV-4, read-when-unset keeps stored overrides alive).
     */
    @Test
    fun `default postSetInterfaceDelayMs is 150ms`() {
        assertEquals(150, PlaybackStateStore.DEFAULT_POST_SET_INTERFACE_DELAY_MS)
        assertEquals(PlaybackStateStore.DEFAULT_POST_SET_INTERFACE_DELAY_MS, deserializeDelay(null))
    }

    /**
     * TA1 (what tested): `PacedStreamingSession.resolvePostSetInterfaceDelayMs`, the one
     *   resolution a session hands its native open and `SessionFactory` stamps into
     *   `TransportConfig.postSetInterfaceDelayMs`, returns the override when one is set
     *   (200, and 0, which is a lawful override and not "unset"), and the
     *   `DEFAULT_POST_SET_INTERFACE_DELAY_MS` (150) when the override is null.
     *
     * TA2 (user-observable): The dwell the DAC open waits after SET_INTERFACE, and the dwell
     *   the diagnostics export names for that session, are the listener's Interface Stilling
     *   value when they moved the slider (including 0 ms) and 150ms when they never did; a
     *   resolver that treated 0 as unset would silently give a listener who chose no dwell
     *   the default dwell instead.
     *
     * TA3 (semantics): Preserves the Rite of the Measured Idle Coda G2 per-session dwell
     *   (`memory/completed/campaign_rite_of_the_measured_idle_coda.md` §8): one resolution,
     *   read-when-unset keeps the stored override alive (INV-4); `diag.Dev1` (the exported
     *   dwell traces to the value used).
     */
    @Test
    fun `session dwell resolver returns the override when set and the default when null`() {
        assertEquals(
            PlaybackStateStore.DEFAULT_POST_SET_INTERFACE_DELAY_MS,
            com.voxmachinaaudio.player.engine.session.PacedStreamingSession.resolvePostSetInterfaceDelayMs(null),
        )
        assertEquals(200, com.voxmachinaaudio.player.engine.session.PacedStreamingSession.resolvePostSetInterfaceDelayMs(200))
        assertEquals(0, com.voxmachinaaudio.player.engine.session.PacedStreamingSession.resolvePostSetInterfaceDelayMs(0))
    }

    // TA1: the persisted-default constant DEFAULT_SET_INTERFACE_RETRY_COUNT is 5 and a never-stored value (null) deserializes to it.
    // TA2: a listener who never touched Communion Attempts gets five asks of a refusing DAC (Rite of the Second Asking), not the old three; a stored value is untouched (next test group).
    // TA3: Rite of the Second Asking section 2 "Communion Attempts" (default 3 -> 5; the slider's cap); Rite of the Stilled Interface persistence contract.
    @Test
    fun `default setInterfaceRetryCount is 5`() {
        assertEquals(5, PlaybackStateStore.DEFAULT_SET_INTERFACE_RETRY_COUNT)
        assertEquals(5, deserializeRetry(null))
        assertEquals("a stored value is kept, not replaced by the default", 3, deserializeRetry(3))
    }

    @Test
    fun `default forceIfaceReset is true`() {
        assertTrue(PlaybackStateStore.DEFAULT_FORCE_IFACE_RESET)
        assertTrue(deserializeForceReset(null))
    }

    // ---- Round-trip ----

    @Test
    fun `delay round-trips through DataStore deserialization`() {
        listOf(0, 50, 100, 250, 500).forEach { v ->
            assertEquals(v, deserializeDelay(coerceDelay(v)))
        }
    }

    @Test
    fun `retry round-trips through DataStore deserialization`() {
        (1..5).forEach { v ->
            assertEquals(v, deserializeRetry(coerceRetry(v)))
        }
    }

    @Test
    fun `forceIfaceReset round-trips true and false`() {
        assertTrue(deserializeForceReset(true))
        assertFalse(deserializeForceReset(false))
    }

    // ---- Bound enforcement ----

    @Test
    fun `delay clamps to 0 below range`() {
        assertEquals(0, coerceDelay(-1))
        assertEquals(0, coerceDelay(-9999))
    }

    @Test
    fun `delay clamps to 500 above range`() {
        assertEquals(500, coerceDelay(501))
        assertEquals(500, coerceDelay(99999))
    }

    @Test
    fun `retry clamps to 1 below range`() {
        assertEquals(1, coerceRetry(0))
        assertEquals(1, coerceRetry(-5))
    }

    @Test
    fun `retry clamps to 5 above range`() {
        assertEquals(5, coerceRetry(6))
        assertEquals(5, coerceRetry(100))
    }

    // ---- Propagation: NativeUsbByteSink property defaults match doctrine ----

    @Test
    fun `NativeUsbByteSink defaults match DataStore defaults`() {
        val sink = NativeUsbByteSink()
        assertEquals(PlaybackStateStore.DEFAULT_POST_SET_INTERFACE_DELAY_MS, sink.postSetInterfaceDelayMs)
        assertEquals(PlaybackStateStore.DEFAULT_SET_INTERFACE_RETRY_COUNT, sink.setInterfaceRetryCount)
        assertEquals(PlaybackStateStore.DEFAULT_FORCE_IFACE_RESET, sink.forceIfaceReset)
    }

    @Test
    fun `NativeUsbByteSink property setters survive write-then-read`() {
        val sink = NativeUsbByteSink()
        sink.postSetInterfaceDelayMs = 200
        sink.setInterfaceRetryCount = 4 // deliberately NOT the default (5), so a setter that ignores the write cannot pass
        sink.forceIfaceReset = false
        assertEquals(200, sink.postSetInterfaceDelayMs)
        assertEquals(4, sink.setInterfaceRetryCount)
        assertFalse(sink.forceIfaceReset)
    }
}
