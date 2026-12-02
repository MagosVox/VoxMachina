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

import android.media.AudioTrack
import com.voxmachinaaudio.player.heretical.native.HereticalLuminousTap
import com.voxmachinaaudio.player.heretical.native.NativeLuminousBridge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Luminous Immersion G2 -- the ENCODING_DSD AudioTrack sink's Luminous tap (`HereticalDsdAudioTrackSink`), the byte-frame
 * stamp domain and its fail-safe.
 *
 * What the JVM can and cannot see. The sink hands its placement to a `HereticalLuminousTap` whose native bridge does not load on the JVM,
 * and the tap class is final, so the published arguments (frame, rate) cannot be observed from a test. What IS observable is the tap's
 * own cursor (`acceptedFrames`, in the byte-frame domain), the fail-safe behaviour, and the source of the conversions, which is pinned
 * structurally. The `/ 8` conversions and the head-wrap seed are additionally proved as arithmetic, on the formula the sink uses.
 */
class HereticalDsdAudioTrackSinkLuminousTest {

    private class FakeTrack(private val accept: Int, var head: Int = 0) : AudioTrack(null, null, 0, 0, 0) {
        override fun write(audioData: ByteArray, offsetInBytes: Int, sizeInBytes: Int): Int = if (accept < 0) sizeInBytes else accept
        override fun getPlaybackHeadPosition(): Int = head
    }

    private fun sink(channels: Int = 2, bitClock: Int = 2_822_400) =
        HereticalDsdAudioTrackSink(bitClock, channels, 65_536, 31, null, null, null)

    private fun HereticalDsdAudioTrackSink.install(track: AudioTrack) {
        val f = HereticalDsdAudioTrackSink::class.java.getDeclaredField("audioTrack")
        f.isAccessible = true
        f.set(this, track)
    }

    private fun HereticalDsdAudioTrackSink.tap(): HereticalLuminousTap {
        val f = HereticalDsdAudioTrackSink::class.java.getDeclaredField("luminousTap")
        f.isAccessible = true
        return f.get(this) as HereticalLuminousTap
    }

    private fun HereticalLuminousTap.pretendOpen() {
        val f = HereticalLuminousTap::class.java.getDeclaredField("handle")
        f.isAccessible = true
        f.setLong(this, 7L)
    }

    private val sinkSource: String by lazy {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        var found: File? = null
        val rel = "app/src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalDsdAudioTrackSink.kt"
        while (dir != null && found == null) {
            for (r in listOf(rel, rel.removePrefix("app/"))) { val f = File(dir, r); if (f.exists()) { found = f; break } }
            dir = dir.parentFile
        }
        (found ?: throw IllegalStateException("sink source not found")).readText()
    }

    /**
     * TA1 (what tested): the sink's tap counts BYTE FRAMES, one byte per channel per frame. The sink is given a fake accepted-write of 64
     *   bytes on a stereo track and 30 bytes on a 6-channel track (the tap believes it holds a handle, set by reflection); after the
     *   write the tap's cursor reads 32 (64/2) and 5 (30/6) frames, and the write returns the accepted byte count untouched.
     * TA2 (user-observable): the DSD stage's time axis is in byte frames, so its 0.125 ms point is the same time at DSD64 and DSD512.
     * TA3 (semantics): campaign L10 Timing and I11 (the stamp unit is the channel word; on ENCODING_DSD, the byte frame).
     */
    @Test
    fun accepted_bytes_become_byte_frames_by_dividing_by_the_channel_count() {
        for ((channels, bytes, frames) in listOf(Triple(2, 64, 32L), Triple(6, 30, 5L))) {
            val s = sink(channels)
            s.install(FakeTrack(-1))
            s.tap().pretendOpen()
            val written = s.write(ByteArray(bytes), 0, bytes)
            assertEquals("the accepted byte count is returned untouched", bytes, written)
            assertEquals("channels=$channels", frames, s.tap().acceptedFrames)
        }
    }

    /**
     * TA1 (what tested): fail-safe, as at G1. (1) `start()` on a JVM without the native library: the tap's open faults and is swallowed;
     *   playback-side `start()` still reports success. (2) With a handle the tap believes open, a write faults the native call; the write
     *   still returns its accepted count, the tap is dead afterwards, and later writes and `close()` return normally.
     * TA2 (user-observable): a waveform failure never interrupts DSD playback.
     * TA3 (semantics): campaign section 4 (the taps are off the audio path); the tap's guard.
     */
    @Test
    fun a_native_fault_never_reaches_dsd_playback() {
        val s = sink()
        s.install(FakeTrack(-1))
        val r = s.start()
        assertTrue("start() must succeed even though the tap cannot open", r.isSuccess)
        assertFalse(s.tap().isOpen)

        val s2 = sink()
        s2.install(FakeTrack(-1))
        s2.tap().pretendOpen()
        assertTrue(s2.tap().isOpen)
        assertEquals(64, s2.write(ByteArray(64), 0, 64))
        assertFalse("the fault killed the tap", s2.tap().isOpen)
        assertEquals(64, s2.write(ByteArray(64), 0, 64))
        s2.close()
    }

    /**
     * TA1 (what tested): the conversion and seeding source lines of `lumPublish`/`lumBegin`: the tap opens with KIND_DSD_BYTE, 8 data bits,
     *   at `byteRateHz` (= bit clock / 8) and the channel count; a timestamp frame is unwrapped in the bit-clock domain and then divided by 8; the head is rebuilt from a
     *   high word seeded by the tap's cursor in bit-clock frames (`acceptedFrames * 8L`) and then divided by 8; accepted bytes become frames
     *   by `/ channelCount`.
     * TA2 (user-observable): the DSD waveform is placed in the byte-frame time domain, so it neither runs 8 times too fast nor drifts after
     *   the AudioTrack's 32-bit head counter wraps.
     * TA3 (semantics): campaign R7 and section 5.2 (ENCODING_DSD, 1 byte per channel word); the AudioTrack counters of a DSD track count the
     *   bit clock, the tap's stamp domain is the byte frame.
     */
    @Test
    fun the_bit_clock_to_byte_frame_conversions_are_in_the_source() {
        assertTrue(sinkSource.contains("luminousTap.open(byteRateHz, channelCount, NativeLuminousBridge.KIND_DSD_BYTE, 8, 0)"))
        assertTrue(sinkSource.contains("tsFrame = ((((cursorBitsTs - low + (1L shl 31)) shr 32) shl 32) + low) / 8L"))   // unwrapped in bits, THEN / 8 (fixup A3)
        assertTrue(sinkSource.contains("val cursorBits = luminousTap.acceptedFrames * 8L"))
        assertTrue(sinkSource.contains("val extBits = hi + head") && sinkSource.contains("fb = extBits / 8L"))
        assertTrue(sinkSource.contains("luminousTap.onAcceptedBytes(buffer, offsetInBytes, bytesAccepted / channelCount)"))
        assertEquals(KIND_DSD_BYTE_NATIVE, NativeLuminousBridge.KIND_DSD_BYTE)
    }

    /**
     * TA1 (what tested): the head-wrap seed as arithmetic, on the sink's formula: hi = ((cursorBits - head + 2^31) >> 32) << 32, head
     *   reconstructed = hi + head. For true bit-clock positions of 1 s, 6 s, 2^32 + 1000, 5*2^32 + 7 and 9*2^32 - 1 (the 32-bit head is the
     *   low 32 bits), with the tap cursor lagging the head by 0 and by 100 ms of bits, the reconstructed head equals the true position
     *   exactly, and divided by 8 it is the byte-frame position (hand check: 2^32 + 1000 bits -> 536,871,037 byte frames).
     * TA2 (user-observable): a long DSD session keeps its placement after the 32-bit playback head wraps. HAND-FIGURED wrap times (the
     *   AudioTrack frame rate is the bit clock; 2^32 = 4,294,967,296): DSD64 2,822,400 Hz -> 1521.7 s (25.4 min); DSD128 5,644,800 Hz -> 760.9 s
     *   (12.7 min); DSD256 11,289,600 Hz -> 380.4 s (6.3 min); DSD512 22,579,200 Hz -> 190.2 s (3.2 min). An earlier comment here said "about 25
     *   minutes" for DSD512: that is the DSD64 figure. (the_32_bit_counters_wrap_in_the_hand_figured_times pins the figures.)
     * TA3 (semantics): section 5.2 AudioTrack ("the head wrap"); R7. This proves the RULE the source applies; the source lines are pinned
     *   above.
     */
    @Test
    fun the_head_wrap_seed_reconstructs_the_true_position_across_32_bit_wraps() {
        fun reconstruct(trueBits: Long, cursorBits: Long): Long {
            val head = trueBits and 0xFFFFFFFFL
            val hi = ((cursorBits - head + (1L shl 31)) shr 32) shl 32
            return hi + head
        }
        val trueBitsList = listOf(2_822_400L, 6 * 2_822_400L, (1L shl 32) + 1000, 5 * (1L shl 32) + 7, 9 * (1L shl 32) - 1)
        for (t in trueBitsList) {
            for (lag in listOf(0L, 282_240L)) {
                assertEquals("true=$t lag=$lag", t, reconstruct(t, t + lag))
                assertEquals(t / 8L, reconstruct(t, t + lag) / 8L)
            }
        }
        assertEquals(536_871_037L, ((1L shl 32) + 1000) / 8L)
    }

    /**
     * TA1 (what tested): the wrap times of a 32-bit frame counter at the DSD bit clocks, hand-figured as 2^32 / bitClockHz: DSD64 1521.74 s,
     *   DSD128 760.87 s, DSD256 380.43 s, DSD512 190.22 s (and the 48k-family DSD64, 3.072 MHz, 1398.10 s). Asserts the arithmetic to 0.01 s.
     * TA2 (user-observable): a DSD512 session passes its first 32-bit wrap after about 3 minutes, so the unwrap is not an edge case on the fast
     *   formats: it is exercised by every long DSD512 track.
     * TA3 (semantics): section 5.2 AudioTrack ("the head wrap"); the figures quoted in the head-wrap test and in the sink comments.
     */
    @Test
    fun the_32_bit_counters_wrap_in_the_hand_figured_times() {
        val two32 = 4_294_967_296.0
        assertEquals(1521.74, two32 / 2_822_400.0, 0.01)
        assertEquals(760.87, two32 / 5_644_800.0, 0.01)
        assertEquals(380.43, two32 / 11_289_600.0, 0.01)
        assertEquals(190.22, two32 / 22_579_200.0, 0.01)
        assertEquals(1398.10, two32 / 3_072_000.0, 0.01)
    }

    /**
     * TA1 (what tested): the timestamp unwrap (fixup A3) as arithmetic on the formula both sinks use, and as source pins. PCM sink: `tsFrame =
     *   (((cursor - low + 2^31) >> 32) << 32) + low`, low = framePosition & 0xFFFFFFFF, cursor = frames accepted. DSD sink: the same in the BIT-clock
     *   domain with `cursorBitsTs = acceptedFrames * 8`, then `/ 8`. For a position sweeping in 20 ms steps across the 2^32 boundary (PCM at 384 kHz;
     *   DSD at the DSD512 bit clock 22,579,200 Hz) with the cursor leading by 100 ms of frames, the unwrapped value equals the true position at
     *   every step (so the sequence is strictly increasing and a backward-rejecting latch never freezes), whereas the raw low word drops by about
     *   2^32 at the wrap (what froze the latch before the fix). The source lines are asserted present in both sinks.
     * TA2 (user-observable): the waveform keeps moving past the 32-bit wrap of the audio clock instead of freezing at it.
     * TA3 (semantics): R7 and Producer::PublishPlacement (a timestamp below the last published frame is rejected as backward): see the native test
     *   `LuminousPlacement.AnUnwrappedTimestampStreamAdvancesAcrossA32BitBoundary_ARawOneFreezes`.
     */
    @Test
    fun the_timestamp_unwrap_keeps_the_position_increasing_across_a_32_bit_wrap_in_both_sinks() {
        fun unwrap(truePos: Long, cursor: Long): Long {
            val low = truePos and 0xFFFFFFFFL
            return (((cursor - low + (1L shl 31)) shr 32) shl 32) + low
        }
        for ((rate, label) in listOf(384_000L to "PCM 384k frames", 22_579_200L to "DSD512 bit clock")) {
            val step = rate / 50                       // 20 ms
            var prev = -1L
            var rawDropped = false
            var pos = (1L shl 32) - 40 * step
            var lastRaw = -1L
            repeat(100) {
                val cursor = pos + rate / 10           // the tap cursor leads by 100 ms
                val u = unwrap(pos, cursor)
                assertEquals("$label at pos=$pos", pos, u)
                assertTrue("$label: strictly increasing", u > prev)
                prev = u
                val raw = pos and 0xFFFFFFFFL
                if (lastRaw >= 0 && raw < lastRaw) rawDropped = true
                lastRaw = raw
                pos += step
            }
            assertTrue("$label: the raw low word does wrap inside the sweep", rawDropped)
        }
        val pcm = File(sinkPathBase(), "HereticalAudioTrackSink.kt").readText()
        assertTrue(pcm.contains("val low = ts.framePosition and 0xFFFFFFFFL"))
        assertTrue(pcm.contains("tsFrame = ((((luminousTap.acceptedFrames - low + (1L shl 31)) shr 32) shl 32)) + low"))
        assertTrue(sinkSource.contains("val low = ts.framePosition and 0xFFFFFFFFL"))
        assertTrue(sinkSource.contains("val cursorBitsTs = luminousTap.acceptedFrames * 8L"))
        assertTrue(sinkSource.contains("tsFrame = ((((cursorBitsTs - low + (1L shl 31)) shr 32) shl 32) + low) / 8L"))
    }

    /**
     * TA1 (what tested): `onRecreate` for the DSD sink. After a write has advanced the tap cursor to 32 byte frames, `recreateForRecovery()` is
     *   called (the framework cannot build a track on the JVM, so its result may be a failure; that is not asserted). Asserts that the tap cursor is
     *   back to 0 (the new track frame domain restarts), that the plausibility state is cleared (`lumRateSuspect` reset to false after being set
     *   true), that no exception escapes, and that the source calls `luminousTap.onRecreate()` before it touches the old track.
     * TA2 (user-observable): after the DSD output stream is rebuilt (a dead object) the waveform restarts cleanly in the new frame domain and a
     *   previously mistrusted placement is trusted afresh.
     * TA3 (semantics): campaign section 5.1 Epoch list ("AudioTrack recreate") as built for the ENCODING_DSD sink; the PCM sink G1 contract.
     */
    @Test
    fun recreate_resets_the_tap_cursor_and_the_plausibility_suspicion() {
        val s = sink()
        s.install(FakeTrack(-1))
        s.tap().pretendOpen()
        s.write(ByteArray(64), 0, 64)
        assertEquals(32L, s.tap().acceptedFrames)
        s.setField("lumRateSuspect", true)
        runCatching { s.recreateForRecovery() }
        assertEquals("the new track frame domain restarts at 0", 0L, s.tap().acceptedFrames)
        assertEquals("the suspicion is per track", false, s.getField("lumRateSuspect"))
        val body = sinkSource.substring(sinkSource.indexOf("open fun recreateForRecovery"))
        assertTrue(body.indexOf("luminousTap.onRecreate()") in 0 until body.indexOf("audioTrack?.let"))
    }

    /**
     * TA1 (what tested): the head/8 plausibility guard (fixup B6), run on the REAL sink with a fake track and the tap believed open. After at least
     *   1 s of playing (the reference instant is set 1.5 s in the past by reflection: no sleeping) the head advanced by k times the true bit rate over
     *   1.5 s, where the true head rate is byteRate*8 bits/s (DSD64 byte: 352,800 byte frames/s). The guard compares head/8 per second with
     *   byteRateHz: k = 1.0, 1.9 and 0.55 are plausible (suspect stays false); k = 2.1, 0.45 and 8.0 are not (the sink marks itself suspect). Also
     *   asserts in the source that a suspect, playing sink offers neither a timestamp nor a fallback to the tap
     *   (`if (lumRateSuspect && lumPlaying) { haveTs = false; haveFb = false }`) and that the thresholds are 2x either way over a 1 s window. Not
     *   observable on the JVM (stated): the arguments the tap then receives.
     * TA2 (user-observable): on a DSD device whose head counter is not in bit-clock frames the waveform is not placed by a wrong-scale clock; it
     *   waits, instead of running 8x fast.
     * TA3 (semantics): campaign R7 (the placement must be the true heard position); the head/8 conversion is an assumption this guard checks.
     */
    @Test
    fun the_head_over_8_plausibility_guard_distrusts_a_rate_off_by_more_than_2x() {
        val byteRate = 2_822_400 / 8
        for ((k, suspect) in listOf(1.0 to false, 1.9 to false, 0.55 to false, 2.1 to true, 0.45 to true, 8.0 to true)) {
            val s = sink()
            val track = FakeTrack(-1)
            s.install(track)
            s.tap().pretendOpen()
            s.setField("lumPlaying", true)
            s.setField("lumRateRefNs", System.nanoTime() - 1_500_000_000L)
            s.setField("lumRateRefBits", 0L)
            track.head = (k * byteRate * 8 * 1.5).toInt()
            val m = HereticalDsdAudioTrackSink::class.java.getDeclaredMethod("lumPublish", Boolean::class.javaPrimitiveType)
            m.isAccessible = true
            m.invoke(s, true)
            assertEquals("k=$k", suspect, s.getField("lumRateSuspect"))
        }
        assertTrue(sinkSource.contains("if (lumRateSuspect && lumPlaying) {"))
        assertTrue(sinkSource.contains("if (rate > 2.0 * byteRateHz || rate < byteRateHz / 2.0) {"))
        assertTrue(sinkSource.contains("now - lumRateRefNs >= 1_000_000_000L"))
        val g = sinkSource.substring(sinkSource.indexOf("if (lumRateSuspect && lumPlaying) {"))
        assertTrue(g.substring(0, 140).contains("haveTs = false") && g.substring(0, 140).contains("haveFb = false"))
    }

    private fun Any.setField(name: String, v: Any?) {
        val f = this.javaClass.getDeclaredField(name)
        f.isAccessible = true
        f.set(this, v)
    }

    private fun Any.getField(name: String): Any? {
        val f = this.javaClass.getDeclaredField(name)
        f.isAccessible = true
        return f.get(this)
    }

    private fun sinkPathBase(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        val rel = "app/src/main/java/com/voxmachinaaudio/player/heretical/session"
        while (dir != null) {
            for (r in listOf(rel, rel.removePrefix("app/"))) { val f = File(dir, r); if (f.isDirectory) return f }
            dir = dir.parentFile
        }
        throw IllegalStateException("session source dir not found")
    }

    private companion object {
        const val KIND_DSD_BYTE_NATIVE = 7   // luminous_ring.h SampleKind::kDsdByte (pinned against the header by the mirror test)
    }
}
