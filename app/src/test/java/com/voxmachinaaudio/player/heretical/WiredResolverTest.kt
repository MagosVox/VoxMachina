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

import android.media.AudioDeviceInfo
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.heretical.route.HereticalRouteSelection
import com.voxmachinaaudio.player.heretical.session.HereticalSessionFactory
import com.voxmachinaaudio.player.heretical.session.SinkDecision
import com.voxmachinaaudio.player.heretical.session.SinkSelector
import com.voxmachinaaudio.player.heretical.session.SourceFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G2 close-criteria tests — Wired Petition.
 *
 * Robolectric (SDK 34) is used because [AudioDeviceInfo] type constants are defined in the
 * Android SDK; Robolectric stubs them at their real integer values. No native JNI is loaded.
 *
 * ## Test inventory
 *
 * ### Resolver unit tests ([HereticalSessionFactory.pickWiredDeviceType])
 *
 * W1. [resolverFindsHeadphones] — TYPE_WIRED_HEADPHONES (4) in type list → returns 4 (id > 0 class).
 * W2. [resolverFindsHeadset_whenHeadphonesAbsent] — Only TYPE_WIRED_HEADSET (3) → returns 3.
 * W3. [resolverReturnsNull_whenAbsent] — No wired type → null (→ honest abort upstream).
 * W4. [resolverPartitionGuard_usbHeadsetIgnored] — TYPE_USB_HEADSET (22) only → null.
 * W5. [resolverPreferenceOrder_headphonesOverHeadset] — Both present → headphones (4) wins.
 *
 * ### Discrete producer/consumer alignment
 *
 * W6. [deviceIdFromRoute_matchesTriggerEagerProbesWiredSentinel] — Sentinel const values are
 *     self-consistent: WIRED_DEVICE_TYPE_SENTINEL = TYPE_WIRED_HEADPHONES (4), and
 *     WIRED_DEVICE_ID_SENTINEL is negative (never a real AudioDeviceInfo.id). Probe machinery
 *     has been excised; this test now verifies the sentinel constant contracts directly.
 *
 * ### SinkSelector wired-route arms
 *
 * W7. [wiredRoute_penitent_producesTryAAudio] — WiredHeadset + PENITENT → TryAAudio (always;
 *     witness at play, not augury at the picker).
 * W8. [wiredRoute_heretical_producesUseAudioTrack] — WiredHeadset + HERETICAL → UseAudioTrack.
 * W9. [wiredRoute_penitent_alwaysTryAAudio] — wired route always → TryAAudio regardless of any
 *     prior snapshot; the live open is authoritative (§III.D). Former bothUnavailable veto retired.
 * W10. [wiredRoute_sentinels_areDistinctFromSpeaker] — WIRED_DEVICE_TYPE_SENTINEL (4) and
 *      WIRED_DEVICE_ID_SENTINEL (< 0) are distinct from speaker's type=2 / id=0.
 *
 * ### Mid-stream unplug lifecycle
 *
 * W11. [midUnplug_reconnectWorkerConstants_withinMandatedBounds] — Existing reconnect constants
 *      bound the worst-case abort for a wired-unplug event; documents why no new native code
 *      is required.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WiredResolverTest {

    // ── Shared test state ─────────────────────────────────────────────────────────────────

    private val wiredRoute = HereticalRouteSelection.WiredHeadset
    private val i16Source  = SourceFormat(sampleRateHz = 48_000, bitDepth = 16, isFloat = false)

    // ── pickWiredDeviceType — pure JVM resolver seam ─────────────────────────────────────────

    /**
     * W1: TYPE_WIRED_HEADPHONES (4) in type list → returns 4.
     *
     * Exercises [HereticalSessionFactory.pickWiredDeviceType] — the pure JVM seam that
     * [resolveWiredHeadset] delegates its type-selection logic to.
     */
    @Test
    fun resolverFindsHeadphones() {
        val types = listOf(
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,  // 2
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES, // 4
        )
        val result = pickWiredDeviceType(types)

        assertNotNull("TYPE_WIRED_HEADPHONES (4) must be found when present in device-type list", result)
        assertEquals(
            "pickWiredDeviceType must return TYPE_WIRED_HEADPHONES when present",
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            result,
        )
    }

    /**
     * W2: Only TYPE_WIRED_HEADSET (3) in list → returns 3 (fallback path).
     */
    @Test
    fun resolverFindsHeadset_whenHeadphonesAbsent() {
        val types = listOf(
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, // 2
            AudioDeviceInfo.TYPE_WIRED_HEADSET,   // 3
        )
        val result = pickWiredDeviceType(types)

        assertNotNull("TYPE_WIRED_HEADSET (3) must be found when headphones are absent", result)
        assertEquals(
            "pickWiredDeviceType must return TYPE_WIRED_HEADSET when headphones absent",
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            result,
        )
    }

    /**
     * W3: No wired device type in list → null (caller sees no device → honest abort).
     */
    @Test
    fun resolverReturnsNull_whenAbsent() {
        val types = listOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) // 2 only

        val result = pickWiredDeviceType(types)

        assertNull(
            "pickWiredDeviceType must return null when no wired type is present — " +
                "createForPenitent then sees deviceId<=0 and performs honest ABORT to AudioTrack",
            result,
        )
    }

    /**
     * W4: PARTITION INVARIANT — TYPE_USB_HEADSET (22) only in list → null.
     *
     * USB-C dongle DACs enumerate as TYPE_USB_HEADSET. They belong on the USB-shared road.
     * pickWiredDeviceType must NOT select them.
     */
    @Test
    fun resolverPartitionGuard_usbHeadsetIgnored() {
        val types = listOf(AudioDeviceInfo.TYPE_USB_HEADSET) // 22

        val result = pickWiredDeviceType(types)

        assertNull(
            "PARTITION INVARIANT: TYPE_USB_HEADSET (22) must NOT be resolved by the wired picker — " +
                "USB-C dongle DACs belong on the USB-shared road, not the analog wired road",
            result,
        )
    }

    /**
     * W5: Preference order — TYPE_WIRED_HEADPHONES (4) wins when both wired types are present.
     *
     * The resolver prefers headphones (pure playback, no mic) over headset.
     * This is independent of list order: the type-preference must hold regardless.
     */
    @Test
    fun resolverPreferenceOrder_headphonesOverHeadset() {
        // Headset appears first in both orderings — headphones must still win via type preference.
        val typesHeadsetFirst = listOf(
            AudioDeviceInfo.TYPE_WIRED_HEADSET,   // 3 — listed first
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES, // 4
        )
        val typesHeadphonesFirst = listOf(
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES, // 4 — listed first
            AudioDeviceInfo.TYPE_WIRED_HEADSET,    // 3
        )

        val resultA = pickWiredDeviceType(typesHeadsetFirst)
        val resultB = pickWiredDeviceType(typesHeadphonesFirst)

        assertEquals(
            "TYPE_WIRED_HEADPHONES must win over TYPE_WIRED_HEADSET in ordering A (headset-first list)",
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            resultA,
        )
        assertEquals(
            "TYPE_WIRED_HEADPHONES must win over TYPE_WIRED_HEADSET in ordering B (headphones-first list)",
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            resultB,
        )
    }

    // ── Discrete producer/consumer alignment ──────────────────────────────────────────────────

    /**
     * W6: SinkSelector wired sentinel constants are self-consistent.
     *
     * G2 close criterion — "discrete producer↔consumer assertion":
     *   [SinkSelector.WIRED_DEVICE_TYPE_SENTINEL] must equal AudioDeviceInfo.TYPE_WIRED_HEADPHONES = 4
     *   (both physical wired types, 3 and 4, are normalized to this canonical type value).
     *   [SinkSelector.WIRED_DEVICE_ID_SENTINEL] must be negative (never a real AudioDeviceInfo.id,
     *   which is always > 0) and distinct from the speaker sentinel (0) and ineligibility markers.
     *
     * The probe machinery that consumed these sentinels has been excised; the constants remain
     * as the canonical wired-route identity anchor used by SinkSelector.decide() and any future
     * wired-route logic.
     */
    @Test
    fun deviceIdFromRoute_matchesTriggerEagerProbesWiredSentinel() {
        // WIRED_DEVICE_TYPE_SENTINEL must equal TYPE_WIRED_HEADPHONES = 4.
        // Both physical wired types (TYPE_WIRED_HEADSET=3 and TYPE_WIRED_HEADPHONES=4) normalize
        // to this value as the canonical wired sentinel device type.
        assertEquals(
            "WIRED_DEVICE_TYPE_SENTINEL must equal AudioDeviceInfo.TYPE_WIRED_HEADPHONES (4) — " +
                "the canonical wired-route device type sentinel",
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            SinkSelector.WIRED_DEVICE_TYPE_SENTINEL,
        )

        // WIRED_DEVICE_ID_SENTINEL must be negative — never a real AudioDeviceInfo.id (always > 0).
        assertTrue(
            "WIRED_DEVICE_ID_SENTINEL must be negative (never a real device id). " +
                "Got: ${SinkSelector.WIRED_DEVICE_ID_SENTINEL}",
            SinkSelector.WIRED_DEVICE_ID_SENTINEL < 0,
        )

        // Must be distinct from the speaker sentinel (0) and ineligibility markers (-1, -2).
        assertTrue(
            "WIRED_DEVICE_ID_SENTINEL must be distinct from speaker sentinel (0), -1, and -2. " +
                "Got: ${SinkSelector.WIRED_DEVICE_ID_SENTINEL}",
            SinkSelector.WIRED_DEVICE_ID_SENTINEL != 0 &&
                SinkSelector.WIRED_DEVICE_ID_SENTINEL != -1 &&
                SinkSelector.WIRED_DEVICE_ID_SENTINEL != -2,
        )
    }

    // ── SinkSelector wired-route decisions ────────────────────────────────────────────────────

    /**
     * W7: WiredHeadset + PENITENT → TryAAudio.
     *
     * WiredHeadset is eligible for EXCLUSIVE. Probe machinery has been excised; SinkSelector
     * must always route wired PENITENT to TryAAudio (witness at play, not augury at the picker).
     */
    @Test
    fun wiredRoute_penitent_producesTryAAudio() {
        val decision = SinkSelector.decide(
            policy    = FidelityPolicy.PENITENT,
            route     = wiredRoute,
            format    = i16Source,
            dspActive = false,
        )
        assertTrue(
            "WiredHeadset + PENITENT must produce TryAAudio — " +
                "wired IS eligible for EXCLUSIVE; the live open is authoritative (§III.D)",
            decision is SinkDecision.TryAAudio,
        )
    }

    /**
     * W8: WiredHeadset + HERETICAL → UseAudioTrack.
     *
     * HERETICAL always uses AudioTrack regardless of route — the wired arm is no exception.
     * Verifies the HERETICAL short-circuit fires before any wired-specific logic.
     */
    @Test
    fun wiredRoute_heretical_producesUseAudioTrack() {
        val decision = SinkSelector.decide(
            policy    = FidelityPolicy.HERETICAL,
            route     = wiredRoute,
            format    = i16Source,
            dspActive = false,
        )
        assertTrue(
            "WiredHeadset + HERETICAL must produce UseAudioTrack (HERETICAL never petitions AAudio)",
            decision is SinkDecision.UseAudioTrack,
        )
    }

    /**
     * W9: WiredHeadset + PENITENT → TryAAudio always (probe-less path).
     *
     * The former bothUnavailable → UseAudioTrack veto (EXCLUSIVE_UNSUPPORTED) is retired.
     * The pre-play probe that could produce that veto has been excised; the live open is
     * authoritative (§III.D). Wired route always petitions AAudio regardless of any prior state.
     *
     * Verifies that no residual probe-snapshot path can suppress the wired TryAAudio.
     */
    @Test
    fun wiredRoute_penitent_alwaysTryAAudio() {
        // Float source (DSP off) — wired must petition AAudio regardless.
        val floatSource = SourceFormat(sampleRateHz = 96_000, bitDepth = 32, isFloat = true)
        val decisionFloat = SinkSelector.decide(
            policy    = FidelityPolicy.PENITENT,
            route     = wiredRoute,
            format    = floatSource,
            dspActive = false,
        )
        assertTrue(
            "WiredHeadset + PENITENT (float source, DSP off) must always produce TryAAudio — " +
                "former bothUnavailable veto retired; live open is authoritative (§III.D)",
            decisionFloat is SinkDecision.TryAAudio,
        )

        // i16 source (DSP off) — same guarantee.
        val decisionI16 = SinkSelector.decide(
            policy    = FidelityPolicy.PENITENT,
            route     = wiredRoute,
            format    = i16Source,
            dspActive = false,
        )
        assertTrue(
            "WiredHeadset + PENITENT (i16 source, DSP off) must always produce TryAAudio — " +
                "live open is authoritative (§III.D)",
            decisionI16 is SinkDecision.TryAAudio,
        )
    }

    /**
     * W10: WIRED_DEVICE_TYPE_SENTINEL and WIRED_DEVICE_ID_SENTINEL are distinct from the
     *      speaker's canonical values (type=2, id=0).
     *
     * Verifies the two routes have independent sentinel identities. The probe machinery that
     * used these sentinels as cache keys has been excised; the constants remain as the canonical
     * wired-route identity anchor and must not collide with speaker's identity.
     */
    @Test
    fun wiredRoute_sentinels_areDistinctFromSpeaker() {
        val speakerType = AudioDeviceInfo.TYPE_BUILTIN_SPEAKER // 2
        val speakerId   = 0

        // Wired type sentinel must differ from speaker type.
        assertTrue(
            "WIRED_DEVICE_TYPE_SENTINEL (${SinkSelector.WIRED_DEVICE_TYPE_SENTINEL}) must differ " +
                "from AudioDeviceInfo.TYPE_BUILTIN_SPEAKER ($speakerType) — " +
                "wired and speaker are distinct physical outputs with independent sentinel identities",
            SinkSelector.WIRED_DEVICE_TYPE_SENTINEL != speakerType,
        )

        // Wired id sentinel must differ from speaker id (0).
        assertTrue(
            "WIRED_DEVICE_ID_SENTINEL (${SinkSelector.WIRED_DEVICE_ID_SENTINEL}) must differ " +
                "from speaker id ($speakerId) — wired and speaker use independent sentinel ids",
            SinkSelector.WIRED_DEVICE_ID_SENTINEL != speakerId,
        )

        // Belt-and-suspenders: wired type must equal TYPE_WIRED_HEADPHONES (4), not speaker (2).
        assertEquals(
            "WIRED_DEVICE_TYPE_SENTINEL must be AudioDeviceInfo.TYPE_WIRED_HEADPHONES (4), not speaker (2)",
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            SinkSelector.WIRED_DEVICE_TYPE_SENTINEL,
        )
    }

    // ── Mid-stream unplug lifecycle ───────────────────────────────────────────────────────────

    /**
     * W11: Mid-stream EXCLUSIVE unplug aborts cleanly within MAX_ATTEMPTS × BACKOFF_MS.
     *
     * ## Finding (G2 item 6 — existing machinery handles it; no new native code needed)
     *
     * When the wired device is physically unplugged mid-stream on an EXCLUSIVE AAudio session:
     *
     * 1. The native error callback fires (AAUDIO_ERROR_DISCONNECTED).
     * 2. Subsequent [HereticalAAudioSink.writeFloat]/[writeBytes] calls return ordinal 2
     *    ([WriteResult.Reconnecting]).
     * 3. The pacing loop calls [signalReconnectOnce()] → sets reconnecting=true → sends on
     *    [reconnectSignal] channel.
     * 4. [HereticalReconnectWorker.runReconnect] is invoked. WiredHeadset is NOT BT/UsbShared
     *    → it enters the EXCLUSIVE retry loop.
     * 5. [open()] fails on all [MAX_ATTEMPTS] retries (device gone) → [PenitentDenied] emitted.
     * 6. The queue coordinator sees session completion and stops / advances to next track.
     *
     * Worst-case abort time: MAX_ATTEMPTS × BACKOFF_MS = 3 × 100 ms = 300 ms.
     * No wired-specific native changes are required — this is the existing Gate-6/Gate-8 contract.
     *
     * ## JVM-testable invariants
     *
     * - Reconnect constants are within the mandated bounds (also tested in PenitentGate4PathTest).
     * - WiredHeadset is NOT BT/UsbShared → enters the retry loop (not the short-circuit branch).
     */
    @Test
    fun midUnplug_reconnectWorkerConstants_withinMandatedBounds() {
        // Reconnect constants govern worst-case abort time for all EXCLUSIVE routes, including wired.
        assertEquals(
            "HereticalReconnectWorker.MAX_ATTEMPTS must be 3 (§III.F — worst-case abort ≤ 300 ms for wired unplug)",
            3,
            com.voxmachinaaudio.player.heretical.session.HereticalReconnectWorker.MAX_ATTEMPTS,
        )
        assertEquals(
            "HereticalReconnectWorker.BACKOFF_MS must be 100 ms (§III.F — wired-unplug abort ≤ 300 ms)",
            100L,
            com.voxmachinaaudio.player.heretical.session.HereticalReconnectWorker.BACKOFF_MS,
        )

        // WiredHeadset must NOT match the BT/UsbShared short-circuit in runReconnect.
        // If it did, it would skip the retry loop and abort immediately — missing the
        // 3-attempt retry window that could succeed if the device briefly disconnected.
        val route: HereticalRouteSelection = HereticalRouteSelection.WiredHeadset
        assertTrue(
            "WiredHeadset must NOT be Bt (that would bypass the EXCLUSIVE retry loop in runReconnect)",
            route !is HereticalRouteSelection.Bt,
        )
        assertTrue(
            "WiredHeadset must NOT be UsbShared (that would bypass the EXCLUSIVE retry loop in runReconnect)",
            route !is HereticalRouteSelection.UsbShared,
        )
        // Therefore: WiredHeadset enters the retry loop → up to MAX_ATTEMPTS×BACKOFF_MS → PenitentDenied.
        // The pacing-thread native path (WriteResult.Reconnecting → signalReconnectOnce) is
        // native-boundary; full verification is an instrumented-test carry per Gate-5 SOP.
    }

    // ── Pure helper — calls HereticalSessionFactory companion directly ─────────────────────

    /**
     * Invoke [HereticalSessionFactory.pickWiredDeviceType] directly via the companion object —
     * no factory instance required (avoids Android context / [BtRouteRepository] dependencies).
     *
     * Now single-sourced: the companion holds the authoritative implementation; this helper is a
     * one-liner forwarding call (G2 Fix 2 — no re-implementation left in the test).
     */
    private fun pickWiredDeviceType(types: List<Int>): Int? =
        HereticalSessionFactory.pickWiredDeviceType(types)
}
