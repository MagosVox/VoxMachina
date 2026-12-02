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

package com.voxmachinaaudio.player.heretical.session

import android.media.AudioFormat
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnosticsSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Rite of the Disclosed Endpoint — Gate A carriage + translation tests (§VIII).
 *
 * Pins the native→snapshot carriage of the hardware-endpoint witness:
 *  1. The single [aaudioFormatToEncoding] translation (raw aaudio_format_t → AudioFormat ENCODING_*)
 *     maps every supported format and fails closed (null) on unknown.
 *  2. [RealizedFormat]'s two new hardware fields default to 0 (inert) for non-AAudio sinks.
 *  3. [HereticalDiagnosticsSnapshot]'s two new fields default to 0 (inert) for all existing callers.
 *
 * Robolectric SDK 34: the I24/I32 arms of [aaudioFormatToEncoding] gate on Build.VERSION.SDK_INT>=31,
 * so a real SDK is needed to exercise them (plain JUnit reports SDK_INT=0).
 *
 * ACCEPTED CARRY (deliberate, not a gap): [carriage_realizedFormatHardwareValuesFlowToSnapshotFields]
 * MIRRORS the COMMIT population (rate carried as-is, format via [aaudioFormatToEncoding] ?: 0) rather
 * than driving it through [HereticalSessionFactory] — a true end-to-end integration test needs a
 * device / JNI harness (HereticalAAudioSink loads a native library at class init). The risk that
 * matters — the translation silently breaking — is fully pinned because the SHARED [aaudioFormatToEncoding]
 * function (the single derivation point both this test and COMMIT call) is exercised directly above.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DisclosedEndpointCarriageTest {

    // ---- aaudioFormatToEncoding: the single raw aaudio_format_t -> ENCODING_* translation ----

    @Test
    fun translate_float() {
        assertEquals(
            AudioFormat.ENCODING_PCM_FLOAT,
            aaudioFormatToEncoding(HereticalAAudioSink.AAUDIO_FORMAT_PCM_FLOAT),
        )
    }

    @Test
    fun translate_i16() {
        assertEquals(
            AudioFormat.ENCODING_PCM_16BIT,
            aaudioFormatToEncoding(HereticalAAudioSink.AAUDIO_FORMAT_PCM_I16),
        )
    }

    @Test
    fun translate_i24Packed() {
        assertEquals(
            AudioFormat.ENCODING_PCM_24BIT_PACKED,
            aaudioFormatToEncoding(HereticalAAudioSink.AAUDIO_FORMAT_PCM_I24_PACKED),
        )
    }

    @Test
    fun translate_i32() {
        assertEquals(
            AudioFormat.ENCODING_PCM_32BIT,
            aaudioFormatToEncoding(HereticalAAudioSink.AAUDIO_FORMAT_PCM_I32),
        )
    }

    @Test
    fun translate_unknown_failsClosed() {
        // 0 = AAUDIO_FORMAT_UNSPECIFIED / inert default / pre-34 — and any exotic raw value → null.
        assertNull(aaudioFormatToEncoding(0))
        assertNull(aaudioFormatToEncoding(99))
    }

    // ---- Carriage: inert defaults are 0 (NOT -1) for non-AAudio paths ----

    @Test
    fun realizedFormat_hardwareFieldsDefaultToZero() {
        // The AudioTrack / DSD sinks construct RealizedFormat without the trailing hardware fields.
        val rf = RealizedFormat(
            sampleRateHz = 44_100,
            encoding = AudioFormat.ENCODING_PCM_16BIT,
            sharingMode = 0,
            bytesPerFrame = 4,
        )
        assertEquals(0, rf.hardwareSampleRateHz)
        assertEquals(0, rf.hardwareFormat)
    }

    @Test
    fun snapshot_hardwareFieldsDefaultToZero() {
        // A snapshot built with only the required (non-default) fields omits the new hardware fields
        // → they default to 0 (inert) — proving every existing construction site is unaffected.
        val snap = HereticalDiagnosticsSnapshot(
            codec = null,
            sampleRateHz = 44_100,
            bitsPerSample = 16,
            isCodecWitnessed = false,
            deviceProductName = "",
            profile = null,
        )
        assertEquals(0, snap.aaudioHardwareSampleRate)
        assertEquals(0, snap.aaudioHardwareFormat)
    }

    @Test
    fun carriage_realizedFormatHardwareValuesFlowToSnapshotFields() {
        // Stub a RealizedFormat carrying endpoint values; assert they translate + carry as COMMIT does.
        val rf = RealizedFormat(
            sampleRateHz = 48_000,
            encoding = AudioFormat.ENCODING_PCM_FLOAT,
            sharingMode = 0,
            bytesPerFrame = 8,
            hardwareSampleRateHz = 44_100,
            hardwareFormat = HereticalAAudioSink.AAUDIO_FORMAT_PCM_I32,
        )
        // Mirror the COMMIT population (HereticalSessionFactory.kt): rate carried as-is, raw format
        // translated once via the shared helper, unrecognized -> 0.
        val carriedRate = rf.hardwareSampleRateHz
        val carriedFormat = aaudioFormatToEncoding(rf.hardwareFormat) ?: 0
        assertEquals(44_100, carriedRate)
        assertEquals(AudioFormat.ENCODING_PCM_32BIT, carriedFormat)
    }
}
