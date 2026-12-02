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

import com.voxmachinaaudio.player.heretical.diagnostics.HereticalPosture
import com.voxmachinaaudio.player.heretical.diagnostics.Transformation
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Rite of the Native Petition — Gate C: [PenitentGrantState.fromPosture] for the SHARED-native tier.
 *
 * TA1 (what tested): calls the REAL internal [PenitentGrantState.fromPosture] with the new
 *   [HereticalPosture.PenitentNative] variant. Asserts:
 *     - PenitentNative(null) → [PenitentGrantState.NATIVE] (never DENIED).
 *     - PenitentNative(DspProcessing / Resample / Repack) → the precedence-ordered transformation
 *       state (DSP / RESAMPLE / REPACK) — the SHARED-native tier shares the modifier table with the
 *       EXCLUSIVE tier; only the no-transform state differs (NATIVE vs STRICT).
 *     - The [PenitentGrantState.NATIVE.telemetryValue] string is exactly "native".
 *   Robolectric is used because `fromPosture` touches [android.util.Log] on its defensive arms; the
 *   PenitentNative arms under test do not log, but the class loads `Log` at companion init.
 *
 * TA2 (user-observable behavior protected): a session that PLAYED natively on a SHARED stream must
 *   record a truthful telemetry row — "native", not "denied". Recording DENIED for a session that
 *   played natively would be a false history (the listener heard native-rate audio; the analytics
 *   would claim the petition failed). The badge the listener saw and the row written must agree.
 *
 * TA3 (semantics preserved): Native Petition campaign §III Gate B [P1] (telemetry tier — a
 *   PenitentNative outcome must not fall through to DENIED) and the §II-B.2 precedence rule
 *   (DSP > RESAMPLE > REPACK) applied identically to both granted tiers.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34]) // Robolectric 4.13 caps at SDK 34; the app targets 36. Pin to the supported max.
class PenitentGrantStateNativeTest {

    @Test
    fun penitentNative_noTransform_mapsToNative_notDenied() {
        val state = PenitentGrantState.fromPosture(HereticalPosture.PenitentNative(transformation = null))
        assertEquals(
            "PenitentNative(null) must classify as NATIVE — the SHARED-native session PLAYED natively; " +
                "DENIED would be a false telemetry record",
            PenitentGrantState.NATIVE,
            state,
        )
    }

    @Test
    fun penitentNative_neverMapsToDenied_acrossTransforms() {
        // None of the PenitentNative arms may collapse to DENIED — the session played.
        val transforms: List<Transformation?> = listOf(
            null,
            Transformation.DspProcessing,
            Transformation.Resample(sourceRate = 96_000, targetRate = 48_000),
            Transformation.Repack.NarrowAtSink(sourceBits = 32, targetBits = 16),
        )
        for (t in transforms) {
            val state = PenitentGrantState.fromPosture(HereticalPosture.PenitentNative(transformation = t))
            assertEquals(
                "PenitentNative(transformation=$t) must NEVER classify as DENIED (the session played natively)",
                false,
                state == PenitentGrantState.DENIED,
            )
        }
    }

    @Test
    fun penitentNative_dspTransform_mapsToDsp() {
        val state = PenitentGrantState.fromPosture(
            HereticalPosture.PenitentNative(transformation = Transformation.DspProcessing)
        )
        assertEquals(
            "PenitentNative(DspProcessing) must classify as DSP (precedence DSP > RESAMPLE > REPACK)",
            PenitentGrantState.DSP,
            state,
        )
    }

    @Test
    fun penitentNative_resampleTransform_mapsToResample() {
        val state = PenitentGrantState.fromPosture(
            HereticalPosture.PenitentNative(
                transformation = Transformation.Resample(sourceRate = 96_000, targetRate = 48_000)
            )
        )
        assertEquals(
            "PenitentNative(Resample) must classify as RESAMPLE",
            PenitentGrantState.RESAMPLE,
            state,
        )
    }

    @Test
    fun penitentNative_repackTransform_mapsToRepack() {
        val state = PenitentGrantState.fromPosture(
            HereticalPosture.PenitentNative(
                transformation = Transformation.Repack.NarrowAtSink(sourceBits = 32, targetBits = 16)
            )
        )
        assertEquals(
            "PenitentNative(Repack) must classify as REPACK",
            PenitentGrantState.REPACK,
            state,
        )
    }

    @Test
    fun nativeTelemetryToken_isExactlyNative() {
        assertEquals(
            "The NATIVE grant-state telemetry token must be exactly \"native\" (the value written to the " +
                "penitent_listening / penitent_completion rows)",
            "native",
            PenitentGrantState.NATIVE.telemetryValue,
        )
    }

    @Test
    fun penitentGranted_noTransform_remainsStrict_notNative() {
        // Guard the tier distinction: the EXCLUSIVE-granted no-transform state stays STRICT — only the
        // SHARED-native tier's no-transform state is NATIVE. A regression collapsing the two would
        // mislabel an exclusive bit-exact session as merely "native".
        val state = PenitentGrantState.fromPosture(HereticalPosture.PenitentGranted(transformation = null))
        assertEquals(
            "PenitentGranted(null) must remain STRICT (EXCLUSIVE tier), distinct from NATIVE",
            PenitentGrantState.STRICT,
            state,
        )
    }
}
