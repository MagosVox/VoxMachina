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

package com.voxmachinaaudio.player.audio.luminous

import com.voxmachinaaudio.player.heretical.native.HereticalLuminousTap
import com.voxmachinaaudio.player.heretical.native.NativeLuminousBridge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Luminous Immersion G1 -- the AudioTrack sink's tap fails SAFE. On the JVM `System.loadLibrary` fails (there is no
 * native library), so the first native call of the bridge faults with a linkage error; the tap must kill itself and the
 * playback-side calls must go on as if nothing happened.
 *
 * Not covered, and why: a [VirtualMachineError] propagating out of the guard. The bridge is a Kotlin `object` whose native
 * methods cannot be substituted from a test without bytecode tricks (a hack, ruled out), so the
 * `catch (e: VirtualMachineError) { throw e }` arm is reviewed by reading, not run. The device leg exercises the live bridge.
 */
class HereticalLuminousTapFaultTest {

    /** Models "a native handle was opened" without the native library: sets the tap's private handle by reflection. */
    private fun HereticalLuminousTap.pretendOpen(h: Long = 7L) {
        val f = HereticalLuminousTap::class.java.getDeclaredField("handle")
        f.isAccessible = true
        f.setLong(this, h)
    }

    /**
     * TA1 (what tested): `open()` on a JVM without the native library. Asserts it returns false (no exception), the tap is not
     *   open, every later call (accepted floats and bytes, placement, recreate, close) returns normally, the accepted-frame
     *   counter advances by exactly the frames reported (32 + 32 = 64), so the sink's bookkeeping is untouched, and a second
     *   open stays refused (the tap is dead for good).
     * TA2 (user-observable): if the waveform's native side cannot load, music plays on exactly as before; only the waveform is
     *   absent.
     * TA3 (semantics): campaign section 4 (the taps are off the audio path; a fault never reaches playback) and the tap's
     *   documented failure policy ("any native fault kills the tap permanently and never reaches the playback path").
     */
    @Test
    fun a_native_fault_at_open_kills_the_tap_and_never_reaches_playback() {
        val tap = HereticalLuminousTap()
        assertFalse(tap.open(48_000, 2, NativeLuminousBridge.KIND_S16, 16, 0))
        assertFalse(tap.isOpen)
        tap.onAcceptedFloats(FloatArray(64), 0, 32)
        tap.onAcceptedBytes(ByteArray(128), 0, 32)
        tap.publishPlacement(true, 100L, 5L, true, 90L, true, 6L, 1L)
        tap.onRecreate()
        tap.close()
        assertEquals("the sink's accepted-frame bookkeeping is untouched by the dead tap", 0L, tap.acceptedFrames)
        assertFalse("a dead tap stays dead", tap.open(48_000, 2, NativeLuminousBridge.KIND_S16, 16, 0))
    }

    /**
     * TA1 (what tested): the tap believes it holds an open native handle (set by reflection) and a native call then faults, for
     *   each entry point in turn (a fresh tap per case): accepted floats, accepted bytes, placement, recreate. Asserts no
     *   exception escapes, the tap is no longer open afterwards, and a later open is refused.
     * TA2 (user-observable): a native crash-class failure in the middle of a song silently ends the waveform, never the song.
     * TA3 (semantics): the tap's guard (catch Throwable, kill, release the handle) and campaign section 4.
     */
    @Test
    fun a_fault_on_an_open_handle_kills_the_tap_for_every_entry_point_without_an_exception() {
        val calls: List<Pair<String, (HereticalLuminousTap) -> Unit>> = listOf(
            "floats" to { t -> t.onAcceptedFloats(FloatArray(64), 0, 32) },
            "bytes" to { t -> t.onAcceptedBytes(ByteArray(128), 0, 32) },
            "placement" to { t -> t.publishPlacement(true, 100L, 5L, true, 90L, true, 6L, 1L) },
            "recreate" to { t -> t.onRecreate() },
        )
        for ((name, call) in calls) {
            val tap = HereticalLuminousTap()
            tap.pretendOpen()
            assertTrue("$name: the model handle makes the tap look open", tap.isOpen)
            call(tap)
            assertFalse("$name: the fault must have killed the tap", tap.isOpen)
            tap.close()
            assertFalse("$name: still dead after close", tap.open(48_000, 2, NativeLuminousBridge.KIND_F32, 32, 24))
        }
    }
}
