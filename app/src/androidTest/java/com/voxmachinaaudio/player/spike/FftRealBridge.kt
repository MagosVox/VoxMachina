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

/**
 * JNI bridge to the Sacred Imprint Gate 0 FFT correctness harness.
 *
 * Loads the debug-only native library libfft_spike.so (gated on
 * CMAKE_BUILD_TYPE MATCHES Debug in CMakeLists.txt) and invokes the single
 * JNI entry point that runs all five correctness experiments and returns a
 * formatted multi-line report string.
 *
 * This bridge only exists in androidTest/, so it never ships in the main APK
 * regardless of build type.
 */
object FftRealBridge {
    init {
        System.loadLibrary("fft_spike")
    }

    /**
     * Run all five correctness experiments and return the full report.
     *
     * The JNI side owns the return string lifetime (standard JNI contract
     * for NewStringUTF). Runs synchronously on the calling thread — the
     * instrumented test calls this directly.
     */
    external fun runAllExperiments(): String
}
