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

package com.voxmachinaaudio.player.spike

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Sacred Imprint Gate 0 — FFT Real correctness spike.
 *
 * Runs the five-experiment correctness harness in spikes/fft_real_spike.cpp
 * on the actual target device (arm64-v8a, whatever DAC the Regent has
 * attached). Logs the full report to logcat under TAG "FftRealSpike" — one
 * line per Log.i call so it is not truncated by the logcat buffer.
 *
 * How to run from the command line:
 *     ./gradlew :app:connectedDebugAndroidTest --tests "*.FftRealSpikeTest"
 *
 * How to run from Android Studio:
 *     Green-arrow on the runAllExperiments test method.
 *
 * How to capture results:
 *     adb logcat -s FftRealSpike:I
 *
 * The test passes if the JNI call returns without crashing. The Regent reads
 * the logcat output to determine the go/no-go signal for Sacred Imprint
 * Gate 1. A "GO" line at the end of the report means all five experiments
 * passed within their documented tolerances.
 */
@RunWith(AndroidJUnit4::class)
class FftRealSpikeTest {

    @Test
    fun runAllExperiments() {
        val report = FftRealBridge.runAllExperiments()

        // Emit one line per Log.i call — logcat truncates long single-line
        // messages, so we split to keep the full report visible.
        report.lines().forEach { line ->
            Log.i(TAG, line)
        }

        // Do not assertThat() on the report content: the human-readable
        // PASS/FAIL markers are the authoritative record, and this test is
        // a diagnostic harness, not a pass-fail gate for CI. If the JNI call
        // crashed, JUnit will fail the test automatically. Otherwise the
        // Regent reviews logcat.
    }

    companion object {
        private const val TAG = "FftRealSpike"
    }
}
