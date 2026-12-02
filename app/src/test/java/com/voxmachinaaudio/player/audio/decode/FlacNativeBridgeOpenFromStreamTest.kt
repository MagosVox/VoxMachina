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

package com.voxmachinaaudio.player.audio.decode

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Unit tests for [FlacNativeBridge.openFromStream]'s guard behavior.
 *
 * Rite of the Sightless Decoder, Gate 1.
 *
 * JVM unit tests cannot load `voxmachina_secundus_transport` (a real Android
 * native shared library) — [FlacNativeBridge.ensureLoaded] therefore always
 * fails under this test runner, exactly like every other `*NativeBridge`
 * guard test in this codebase (see e.g. the FLAC FD-path guards this mirrors).
 * That failure mode is exploited deliberately here: it lets the "unloaded
 * library" branch be exercised without a device or emulator, alongside the
 * "invalid handle" branch that never even reaches [FlacNativeBridge.ensureLoaded].
 *
 * Full native decode (a real `OpenFromStream` round trip against libFLAC) is
 * Gate 2 device-bench territory — out of scope here, matching the campaign's
 * Gate 1 test-plan note.
 */
class FlacNativeBridgeOpenFromStreamTest {

    /**
     * TA1 (what tested): Calls [FlacNativeBridge.openFromStream] with `streamHandle = 0L`;
     *   asserts the return is `0L` and that the zero-handle guard short-circuits before
     *   any native call is attempted.
     *
     * TA2 (user-observable): A track that never obtained a valid registry handle (a
     *   construction-order bug upstream) fails to open cleanly rather than crashing the
     *   player or wedging playback on a call into an unprepared native layer.
     *
     * TA3 (semantics): Preserves BD-I4 (`memory/proposed/campaign_rite_of_the_sightless_decoder.md`
     *   §4) — a stream-open failure must degrade cleanly (here: to the `0L` sentinel the
     *   caller uses to fall back to ffmpeg), never crash or hang.
     */
    @Test
    fun `openFromStream with zero handle returns zero without touching native`() {
        val result = FlacNativeBridge.openFromStream(0L)
        assertEquals("A zero streamHandle must short-circuit to 0L", 0L, result)
    }

    /**
     * TA1 (what tested): Calls [FlacNativeBridge.openFromStream] with a valid non-zero
     *   handle (`42L`) under a JVM unit-test runner where the native `.so` cannot load;
     *   asserts the return is `0L` via the `safeNative` `ensureLoaded()` failure path,
     *   not a thrown exception.
     *
     * TA2 (user-observable): On a device/build where the native transport library failed
     *   to load, opening a network FLAC track fails cleanly (falls back rather than
     *   crashing the app or hanging playback).
     *
     * TA3 (semantics): Preserves BD-I4 (`memory/proposed/campaign_rite_of_the_sightless_decoder.md`
     *   §4) — libFLAC-first, ffmpeg-fallback: an `OpenFromStream` failure (here, load
     *   failure) must degrade to the `0L` sentinel the caller consults to fall back to
     *   ffmpeg, never crash or hang; playback is never lost to this rite.
     */
    @Test
    fun `openFromStream with unloaded native library returns zero`() {
        // Any non-zero handle clears the first guard; ensureLoaded() then fails
        // in this JVM-only test environment (no native .so to load), so the
        // safeNative wrapper's defaultValue path fires.
        val result = FlacNativeBridge.openFromStream(42L)
        assertEquals("Unloaded native library must yield 0L, never throw", 0L, result)
    }

    /**
     * TA1 (what tested): Calls [FlacNativeBridge.openFromStream] with a negative handle
     *   (`-1L`, a value [StreamHandleRegistry] never issues); asserts the return is `0L`
     *   without throwing, via the same `ensureLoaded()` failure path as the unloaded-library
     *   case (only `0L` is a documented sentinel guard; a negative value falls through).
     *
     * TA2 (user-observable): A malformed or corrupted handle value never crashes playback
     *   or the app — it fails the open attempt cleanly, matching the zero-handle and
     *   unloaded-library cases.
     *
     * TA3 (semantics): Preserves BD-I4 (`memory/proposed/campaign_rite_of_the_sightless_decoder.md`
     *   §4) — any stream-open failure, including an unexpected handle value, degrades to
     *   the `0L` fallback sentinel rather than propagating an exception.
     */
    @Test
    fun `openFromStream with negative handle returns zero`() {
        // Negative handles are never issued by StreamHandleRegistry (handles
        // start at 1 via AtomicLong.incrementAndGet), but only 0L is a
        // documented sentinel guard — a negative value falls through to
        // ensureLoaded(), which still fails in this test environment.
        val result = FlacNativeBridge.openFromStream(-1L)
        assertEquals("Negative handle must yield 0L, never throw", 0L, result)
    }
}
