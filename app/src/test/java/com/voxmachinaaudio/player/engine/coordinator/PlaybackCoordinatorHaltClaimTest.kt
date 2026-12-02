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

package com.voxmachinaaudio.player.engine.coordinator

import com.voxmachinaaudio.player.engine.EngineError
import com.voxmachinaaudio.player.engine.ErrorCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure Kotlin tests for [PlaybackCoordinator]'s halt-claim supersede-clear
 * mechanism (Rite of the Tallied Voice, Gate G2 — "The Falsified Voice",
 * re-aimed at rite-close per Regent ruling R6-B).
 *
 * Exercises the [EngineError.isHaltClaim] stamping predicate inside
 * `humanizeRawError` and [PlaybackCoordinator.clearErrorsMatching] as consumed
 * by the REAL FSM events that use it — [CoordinatorEvent.DeviceAttached] and
 * the scan-success arm of [CoordinatorEvent.ScanCompleted] — mirroring
 * [PlaybackCoordinatorFoldTest]'s construction pattern (no mocking framework,
 * no Android dependency).
 *
 * **R6-B history:** G2 originally wired a `PlaybackDelivering` coordinator
 * event (genuine audio delivery) to fire the clear. Scrutator rite-close
 * proved that mechanism structurally inert — `DeviceAttached`'s own bulk
 * `clearErrors()` always ran first on replug and wiped halt-claims before any
 * session could exist to fire the event — and additionally exposed that the
 * bulk clear itself violated the Regent's persistence doctrine (wiping skip
 * evidence and historical reports on every replug). R6-B re-aimed the
 * machinery onto `DeviceAttached`/scan-success directly, selectively, and
 * excised the inert event. The Scrutator's lesson carried forward here: test
 * the mechanism IN its FSM sequence, not via a bypass call.
 */
class PlaybackCoordinatorHaltClaimTest {

    // ---- Helpers ----

    private fun newCoordinator(onErrorsChanged: () -> Unit = {}) = PlaybackCoordinator(onErrorsChanged)

    private fun fakeProfile() = com.voxmachinaaudio.player.audio.DescriptorProfile(
        interfaceNumber = 1,
        alternateSetting = 1,
        endpointAddress = 0x01,
        feedbackEndpointAddress = 0x81,
        feedbackMaxPacketSize = 4,
        syncType = com.voxmachinaaudio.player.audio.SyncType.ASYNCHRONOUS,
        channelCount = 2,
        subslotSize = 3,
        bitResolution = 24,
        maxPacketSize = 294,
        sampleRates = setOf(48000),
    )

    private fun fakeSpec() = com.voxmachinaaudio.player.audio.StreamSpec(
        sampleRateHz = 48000,
        channelCount = 2,
        subslotSize = 3,
        bitResolution = 24,
        payloadFormat = com.voxmachinaaudio.player.audio.PayloadFormat.S24_3LE,
        endpointAddress = 0x01,
        feedbackEndpointAddress = 0x81,
        feedbackMaxPacketSize = 4,
        syncType = com.voxmachinaaudio.player.audio.SyncType.ASYNCHRONOUS,
        maxPacketSize = 294,
    )

    // ==== Stamping predicate — halt-imperative family (unchanged from G2) ====

    @Test
    fun `halt-imperative raw stamps isHaltClaim true with E01`() {
        val c = newCoordinator()
        c.addError("Playback halted — connect a DAC to resume.")
        val error = c.snapshot().errors.first()
        assertTrue("halt-imperative message must stamp isHaltClaim=true", error.isHaltClaim)
        assertEquals(ErrorCode.DAC_DISCONNECTED, error.code)
    }

    @Test
    fun `alternate halt-imperative raw form also stamps isHaltClaim true with E01`() {
        val c = newCoordinator()
        c.addError("Playback halted — DAC disconnected.")
        val error = c.snapshot().errors.first()
        assertTrue(error.isHaltClaim)
        assertEquals(ErrorCode.DAC_DISCONNECTED, error.code)
    }

    @Test
    fun `third halt-imperative raw form also stamps isHaltClaim true with E01`() {
        val c = newCoordinator()
        c.addError("Playback halted — DAC connection lost.")
        val error = c.snapshot().errors.first()
        assertTrue(error.isHaltClaim)
        assertEquals(ErrorCode.DAC_DISCONNECTED, error.code)
    }

    @Test
    fun `historical DAC-lost raw stamps isHaltClaim false despite sharing E01`() {
        val c = newCoordinator()
        c.addError("IllegalStateException: Native transport write failed: submit_failed_errno=19")
        val error = c.snapshot().errors.first()
        assertEquals(ErrorCode.DAC_DISCONNECTED, error.code)
        assertFalse("historical report must never stamp isHaltClaim", error.isHaltClaim)
    }

    @Test
    fun `prefix-trap message routes to SKIP_ALL_EXHAUSTED and stamps isHaltClaim false`() {
        val c = newCoordinator()
        // Does NOT start with "Playback halted" (starts with "No compatible
        // tracks") — the exact prefix trap the dispatch brief called out.
        c.addError("No compatible tracks found. Playback halted.")
        val error = c.snapshot().errors.first()
        assertEquals(ErrorCode.SKIP_ALL_EXHAUSTED, error.code)
        assertFalse("skip-exhausted message must never stamp isHaltClaim", error.isHaltClaim)
    }

    // ==== clearErrorsMatching — direct unit coverage (mechanism, not FSM) ====

    @Test
    fun `clearErrorsMatching removes only matching entries, others survive`() {
        val c = newCoordinator()
        c.addError("Playback halted — connect a DAC to resume.") // isHaltClaim = true
        c.addError(EngineError(id = -1L, code = ErrorCode.SKIP_UNSUPPORTED, summary = "Track skipped — foo"))
        c.addError("IllegalStateException: Native transport write failed: submit_failed_errno=19") // historical E01, false

        c.clearErrorsMatching { it.isHaltClaim }

        val remaining = c.snapshot().errors
        assertEquals(2, remaining.size)
        assertTrue(remaining.none { it.isHaltClaim })
        assertTrue(remaining.any { it.code == ErrorCode.SKIP_UNSUPPORTED })
        assertTrue(remaining.any { it.code == ErrorCode.DAC_DISCONNECTED && !it.isHaltClaim })
    }

    @Test
    fun `clearErrorsMatching fires onErrorsChanged only when something removed`() {
        var callbackCount = 0
        val c = newCoordinator(onErrorsChanged = { callbackCount++ })
        c.addError("Track skipped — irrelevant [E23]")
        callbackCount = 0 // reset after the setup add's own fire

        // Nothing matches — must NOT fire.
        c.clearErrorsMatching { it.isHaltClaim }
        assertEquals("no removal must not fire onErrorsChanged", 0, callbackCount)

        c.addError("Playback halted — connect a DAC to resume.")
        callbackCount = 0

        // Matches — must fire exactly once.
        c.clearErrorsMatching { it.isHaltClaim }
        assertEquals("removal must fire onErrorsChanged exactly once", 1, callbackCount)
    }

    // ==== onEvent(DeviceAttached) — the REAL R6-B consumer ====

    @Test
    fun `DeviceAttached clears halt-claims only — skips, historical E01s, other codes survive`() {
        val c = newCoordinator()
        c.addError("Playback halted — connect a DAC to resume.") // isHaltClaim = true
        c.addError(EngineError(id = -1L, code = ErrorCode.SKIP_UNSUPPORTED, summary = "Track skipped — foo"))
        c.addError("IllegalStateException: Native transport write failed: submit_failed_errno=19") // historical E01
        c.addError(EngineError(id = -1L, code = ErrorCode.PLAYBACK_ERROR, summary = "Unrelated [E07]"))

        c.onEvent(CoordinatorEvent.DeviceAttached("dev1", "Test Device"))

        val remaining = c.snapshot().errors
        assertEquals(3, remaining.size)
        assertTrue("no halt-claim survives attach", remaining.none { it.isHaltClaim })
        assertTrue("skip evidence survives replug (Regent persistence doctrine)",
            remaining.any { it.code == ErrorCode.SKIP_UNSUPPORTED })
        assertTrue("historical DAC-lost report survives replug",
            remaining.any { it.code == ErrorCode.DAC_DISCONNECTED && !it.isHaltClaim })
        assertTrue("unrelated error survives replug",
            remaining.any { it.code == ErrorCode.PLAYBACK_ERROR })
    }

    @Test
    fun `DeviceAttached clears a folded halt-claim (count greater than 1) as one entity`() {
        val c = newCoordinator()
        c.addError("Playback halted — connect a DAC to resume.")
        c.addError("Playback halted — connect a DAC to resume.")
        val folded = c.snapshot().errors.first()
        assertEquals(2, folded.count)

        c.onEvent(CoordinatorEvent.DeviceAttached("dev1", "Test Device"))

        assertTrue(c.snapshot().errors.none { it.isHaltClaim })
    }

    @Test
    fun `DeviceAttached with no halt-claims present fires no spurious onErrorsChanged`() {
        var callbackCount = 0
        val c = newCoordinator(onErrorsChanged = { callbackCount++ })
        c.addError(EngineError(id = -1L, code = ErrorCode.SKIP_UNSUPPORTED, summary = "Track skipped — foo"))
        callbackCount = 0 // reset after the setup add's own fire

        c.onEvent(CoordinatorEvent.DeviceAttached("dev1", "Test Device"))

        assertEquals(
            "no halt-claim to clear — attach's selective clear must stay silent",
            0,
            callbackCount,
        )
        assertTrue("the surviving skip entry must remain", c.snapshot().errors.isNotEmpty())
    }

    // ==== onEvent(ScanCompleted) success arm — the other R6-B consumer ====

    @Test
    fun `scan-success clears halt-claims plus NO_PROFILES and SCAN_FAILED — skips and history survive`() {
        val c = newCoordinator()
        c.onEvent(CoordinatorEvent.DeviceAttached("dev1", "Test Device"))
        c.onEvent(CoordinatorEvent.PermissionGranted)

        c.addError("Playback halted — connect a DAC to resume.") // isHaltClaim = true
        c.addError(EngineError(id = -1L, code = ErrorCode.NO_PROFILES, summary = "No compatible profile [${ErrorCode.NO_PROFILES}]"))
        c.addError(EngineError(id = -1L, code = ErrorCode.SCAN_FAILED, summary = "Device scan failed [${ErrorCode.SCAN_FAILED}]"))
        c.addError(EngineError(id = -1L, code = ErrorCode.SKIP_UNSUPPORTED, summary = "Track skipped — foo"))
        c.addError("IllegalStateException: Native transport write failed: submit_failed_errno=19") // historical E01

        // Scan succeeds (profiles + spec present) — the success arm fires.
        c.onEvent(CoordinatorEvent.ScanCompleted(listOf(fakeProfile()), fakeSpec()))

        val remaining = c.snapshot().errors
        assertEquals(2, remaining.size)
        assertTrue("halt-claim cleared on scan success", remaining.none { it.isHaltClaim })
        assertTrue("NO_PROFILES cleared on scan success", remaining.none { it.code == ErrorCode.NO_PROFILES })
        assertTrue("SCAN_FAILED cleared on scan success", remaining.none { it.code == ErrorCode.SCAN_FAILED })
        assertTrue("skip evidence survives scan success",
            remaining.any { it.code == ErrorCode.SKIP_UNSUPPORTED })
        assertTrue("historical DAC-lost report survives scan success",
            remaining.any { it.code == ErrorCode.DAC_DISCONNECTED && !it.isHaltClaim })
    }

    @Test
    fun `scan-success with nothing clearable fires no spurious onErrorsChanged`() {
        var callbackCount = 0
        val recordingCoordinator = newCoordinator(onErrorsChanged = { callbackCount++ })
        recordingCoordinator.onEvent(CoordinatorEvent.DeviceAttached("dev1", "Test Device"))
        recordingCoordinator.onEvent(CoordinatorEvent.PermissionGranted)
        recordingCoordinator.addError(EngineError(id = -1L, code = ErrorCode.SKIP_UNSUPPORTED, summary = "Track skipped — foo"))
        callbackCount = 0 // reset after setup

        recordingCoordinator.onEvent(CoordinatorEvent.ScanCompleted(listOf(fakeProfile()), fakeSpec()))

        assertEquals(
            "nothing clearable at scan success — must not fire a spurious onErrorsChanged",
            0,
            callbackCount,
        )
        assertTrue(recordingCoordinator.snapshot().errors.isNotEmpty())
    }
}
