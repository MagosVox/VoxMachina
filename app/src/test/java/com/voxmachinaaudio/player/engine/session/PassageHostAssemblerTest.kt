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

package com.voxmachinaaudio.player.engine.session

import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.PackedAudioBuffer
import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.audio.PcmPacker
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.TransportDiagnostics
import com.voxmachinaaudio.player.audio.UsbByteSink
import com.voxmachinaaudio.player.audio.diagnostics.IntegrityLedger
import com.voxmachinaaudio.player.common.PassageState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Rite of the Woven Passage, G1b-i: [FloatPayloadAssembler] with and without a [PassageHost]. Pure JVM:
 * a scripted [PcmFloatSource] feeds the REAL assembler and the REAL packer; the sink is a recording fake of
 * the existing [UsbByteSink] interface (the session tests' idiom). Declared limit: the loop that drains the
 * assembler into the sink is a hand-mirror of `PacedStreamingSession`'s Produced / Held / Exhausted arms
 * (`NativeUsbByteSink` is JNI, so a RESERVOIR session cannot run on the JVM); the session arms themselves
 * are pinned in the wiring-pin test. Gate invariants discharged: G1b-1 (off Wide the bytes are today's),
 * G1b-3 and G1b-4 (the assembled stream), the assembler half of G1b-5. Attestation standard:
 * `Doctrine/test_attestation_charter.md`.
 */
class PassageHostAssemblerTest {

    private val spec = StreamSpec(
        sampleRateHz = 48_000, channelCount = 2, subslotSize = 3, bitResolution = 24,
        payloadFormat = PayloadFormat.S24_3LE, endpointAddress = 1, feedbackEndpointAddress = 0,
        syncType = SyncType.ASYNCHRONOUS, maxPacketSize = 576,
    )
    private val bpf = 6
    private val chunk = 256

    /** A scripted source: [segments] are served in order; [beforeSegment] fires as a segment's first read begins (the HWSS commit analogue). */
    private class Scripted(
        private val segments: List<FloatArray>,
        private val beforeSegment: (Int) -> Unit = {},
    ) : PcmFloatSource {
        override val sampleRateHz = 48_000
        override val channelCount = 2
        override val sourceBitDepth = 24
        var framesRead = 0
        private var seg = 0
        private var pos = 0
        private var announced = -1
        override val isExhausted: Boolean get() = seg >= segments.size
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            if (seg >= segments.size) return 0
            if (announced != seg) { announced = seg; beforeSegment(seg) }
            val s = segments[seg]
            val n = minOf(requestedFrames, s.size / 2 - pos)
            System.arraycopy(s, pos * 2, target, 0, n * 2)
            pos += n
            framesRead += n
            if (pos * 2 >= s.size) { seg++; pos = 0 }
            return n
        }
        override fun close() {}
    }

    private class RecordingSink : UsbByteSink {
        val writes = mutableListOf<PackedAudioBuffer>()
        override fun open(deviceFd: Int, endpointProfile: DescriptorProfile, streamSpec: StreamSpec) {}
        override fun notifySetCurResult(succeeded: Boolean) {}
        override fun write(buffer: PackedAudioBuffer) { writes.add(buffer) }
        override fun close() {}
        override fun diagnostics(): TransportDiagnostics = TransportDiagnostics()
        fun frames() = writes.sumOf { it.frameCount }
    }

    private fun aSample(k: Int) = ((k % 1000) + 1) / 2000f
    private fun bSample(j: Int) = -(((j % 1000) + 1) / 2000f)
    private fun stereo(n: Int, f: (Int) -> Float) = FloatArray(n * 2) { f(it / 2) }

    private fun newAssembler(source: PcmFloatSource) = FloatPayloadAssembler(
        source = source, spec = spec, framesPerChunk = chunk, bitPerfect = true,
        eqProcessorProvider = { null }, ledger = IntegrityLedger(16),
    )

    /** S24_3LE channel-0 sample of frame [k] as a signed int. */
    private fun decode(bytes: ByteArray, k: Int): Int {
        val o = k * bpf
        return (bytes[o].toInt() and 0xFF) or ((bytes[o + 1].toInt() and 0xFF) shl 8) or (bytes[o + 2].toInt() shl 16)
    }

    /** What the packer makes of one channel-0 value (the same packer, so the comparison is quantization-exact). */
    private fun packed(v: Float): Int = decode(PcmPacker.pack(stereo(1) { v }, spec).bytes, 0)

    private class Drained(val bytes: ByteArray, val frames: Int, val held: Int)

    /** The drain loop: the session's Produced / Held / Exhausted arms. [afterEach] runs after every result. */
    private fun drain(asm: FloatPayloadAssembler, sink: RecordingSink, afterEach: () -> Unit = {}): Drained {
        val buf = ByteArray(chunk * bpf)
        var held = 0
        var guard = 0
        loop@ while (guard++ < 10_000) {
            when (val r = asm.assembleChunk(chunk, buf)) {
                is AssembleResult.Produced -> {
                    assertEquals("charter A4: bytes = frames x bpf", r.framesProduced * bpf, r.packed.bytes.size)
                    assertEquals(r.framesProduced, r.packed.frameCount)
                    sink.write(PackedAudioBuffer(r.packed.bytes.copyOf(), r.packed.frameCount, r.packed.clippedSamples))
                }
                AssembleResult.Held -> held++
                AssembleResult.Exhausted -> break@loop
                AssembleResult.Starved -> throw AssertionError("a scripted source never starves")
            }
            afterEach()
        }
        val all = java.io.ByteArrayOutputStream()
        sink.writes.forEach { all.write(it.bytes, 0, it.frameCount * bpf) }
        return Drained(all.toByteArray(), sink.frames(), held)
    }

    /**
     * TA1 (what tested): Streams 1000 frames (three full chunks and a short tail) of a scripted source
     *   through a FloatPayloadAssembler built exactly as today (no host attached) and through one with a
     *   never-engaged host attached; asserts every result is Produced (Held never occurs), that bytes.size =
     *   frames x bpf on each, and that the concatenated bytes equal PcmPacker.pack of the same floats byte
     *   for byte, for both assemblers.
     *
     * TA2 (user-observable): On Source Matching, Bit Perfect, DSD, and Wide with the crossfade at zero (the
     *   default), the bytes that reach the DAC are exactly the bytes they were before this feature: nothing
     *   is delayed, held back, mixed or altered.
     *
     * TA3 (semantics): Preserves the Regent's invariant "all other fidelity policies, especially SM, BP,
     *   and DSD, must remain unaltered with zero regressions" and charter.A4 (bytes = frames x bpf) on
     *   Produced. Discharges G1b-1.
     */
    @Test
    fun `with no host, or an idle host, the packed bytes are exactly today's and Held is never produced`() {
        val a = stereo(1000) { aSample(it) }
        val expected = PcmPacker.pack(a, spec).bytes
        for (withIdleHost in listOf(false, true)) {
            val asm = newAssembler(Scripted(listOf(a)))
            if (withIdleHost) PassageSeam.attach(asm, PassageSeam.newHost(2, 48_000))
            val d = drain(asm, RecordingSink())
            assertEquals("idleHost=$withIdleHost: no Held", 0, d.held)
            assertEquals("idleHost=$withIdleHost: frames", 1000, d.frames)
            assertTrue("idleHost=$withIdleHost: bytes identical to the packer's", expected.contentEquals(d.bytes))
        }
    }

    /**
     * TA1 (what tested): With a host engaged at Lf = 1000 over A (3000 frames) and a source that, as its
     *   second segment's first read begins, arms the host with cA = 1 (the HWSS commit analogue of
     *   placeBoundary) before serving B (2000 frames), drains the real assembler into a recording sink with
     *   the session's Produced / Held / Exhausted arms; asserts: exactly 3 Held results (768 <= 1000 < 1024);
     *   every Produced is A4-clean; after every result frames written = frames read - held (hand-figured; once armed the mix is 1:1, so read - h);
     *   at the arm the frames already written number exactly 2000 = 3000 - 1000 (the cut); frames 0..1999
     *   are A exactly; frames 2000..2999 equal the oracle mix of A's last 1000 and B's first 1000 within one
     *   24-bit step; frames 3000..3999 are B 1000..1999 exactly; 4000 frames written in all (the two tracks overlap by the 1000-frame span).
     *
     * TA2 (user-observable): A Wide listener with a crossfade hears the outgoing track play unchanged up to
     *   its last fraction, a smooth blend over exactly the fade length, then the next track unchanged, with
     *   the combined length preserved: no sample dropped, repeated or doubled, and no pop at either edge of
     *   the blend; the next track's marker lands at the first sample of the blend.
     *
     * TA3 (semantics): Preserves charter.C1(a) (the mix at the packer's input), G1b-3 (B's entry lands at
     *   the frame after A's last packed frame: the write cursor at the arm is the cut) and G1b-4 (written =
     *   input - held; no frame lost or duplicated). This is the fake-sink JVM leg for an assembled Wide
     *   publish (carried obligation).
     */
    @Test
    fun `an assembled Wide passage writes A, the mixed span, then B with no frame lost or duplicated`() {
        val a = stereo(3000) { aSample(it) }
        val b = stereo(2000) { bSample(it) }
        val rig = PassageSeam.newHost(2, 48_000)
        val sink = RecordingSink()
        var writtenAtArm = -1
        var heldAtArm = -1
        val src = Scripted(listOf(a, b)) { seg -> if (seg == 1) { writtenAtArm = sink.frames(); heldAtArm = rig.held; rig.arm(1f) } }
        val asm = newAssembler(src)
        PassageSeam.attach(asm, rig)
        assertTrue(rig.engage(1000))
        val d = drain(asm, sink) {
            // HOLD: written = read - held. After the arm the mix is 1:1 (each B frame absorbs one held A frame), so written = read - h.
            val owed = if (heldAtArm >= 0) heldAtArm else rig.held
            assertEquals("written = read - held (h once armed)", src.framesRead - owed, sink.frames())
        }
        assertEquals("three whole fill chunks held", 3, d.held)
        assertEquals("the cursor at the arm is the cut", 2000, writtenAtArm)
        assertEquals("A and B overlap by exactly the held span: 3000 + 2000 - 1000", 4000, d.frames)
        for (i in 0 until 2000) assertEquals("A frame $i", packed(aSample(i)), decode(d.bytes, i))
        for (i in 2000 until 3000) {
            val j = i - 2000
            val want = packed(PassageSeam.oracle(aSample(i), bSample(j), j, 1000, 1f).toFloat())
            assertTrue("mixed frame $i: want $want got ${decode(d.bytes, i)}", abs(want - decode(d.bytes, i)) <= 1)
        }
        for (i in 3000 until 4000) assertEquals("B frame ${i - 2000}", packed(bSample(i - 2000)), decode(d.bytes, i))
    }

    /** A source that serves [frames] frames and then starves for good: reads return 0 and it is never exhausted. */
    private class StarvesAfter(private val frames: Int, private val sample: (Int) -> Float) : PcmFloatSource {
        override val sampleRateHz = 48_000
        override val channelCount = 2
        override val sourceBitDepth = 24
        private var pos = 0
        var reads = 0
        override val isExhausted: Boolean get() = false
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            reads++
            val n = requestedFrames.coerceAtMost(frames - pos).coerceAtLeast(0)
            for (i in 0 until n) { val v = sample(pos + i); target[2 * i] = v; target[2 * i + 1] = v }
            pos += n
            return n
        }
        override fun close() = Unit
    }

    /**
     * TA1 (what tested): A host engaged at Lf = 1000 over a source that serves A (3000 frames) and then starves
     *   (reads 0, never exhausted). The drain loop mirrors the session's Starved arm: while the host is holding it
     *   reads the ring depth (a counter) and, at or below G (500 ms), calls `release(null)` and continues; the depth
     *   starts G + 2 chunks above and loses a chunk per starved wait. Asserts exactly 2 waits, then the release at
     *   depth == G; 2000 frames were written before the starve; after the release the next assembleChunk calls
     *   serve all 1000 held frames WITHOUT a source read; all 3000 frames written once, in order, each equal to
     *   the packer's value for A's frame (unmixed); the host is IDLE; three depth reads in all (none once the host
     *   no longer holds, on a further starved result).
     *
     * TA2 (user-observable): If the outgoing track's data stops arriving in the last second of a crossfade
     *   engagement, the held last fraction of the track is still played out whole, once, untouched, before the
     *   stall can drain the buffer: the listener loses no part of the end of the song.
     *
     * TA3 (semantics): Preserves G1b2-6 (a starved A in HOLD releases at G; every held frame written once, unmixed,
     *   nothing lost) and G1b-4 (no frame lost or duplicated). DECLARED fake: the Starved-arm mirror (the real arm
     *   reads a JNI sink and is pinned in PassageWiringPinTest); the assembler, packer and host are real.
     */
    @Test
    fun `a starved A in HOLD releases at G and every held frame is written once, unmixed`() {
        val rig = PassageSeam.newHost(2, 48_000)
        val src = StarvesAfter(3000, ::aSample)
        val asm = newAssembler(src)
        PassageSeam.attach(asm, rig)
        assertTrue(rig.engage(1000))
        val sink = RecordingSink()
        val buf = ByteArray(chunk * bpf)
        val guardBytes = (PassageHost.RELEASE_GUARD_MS * 48_000L / 1000L * bpf).toInt()
        var depthBytes = guardBytes + 2 * chunk * bpf
        var depthReads = 0
        var waits = 0
        var releasedAtDepth = -1
        var writtenAtRelease = -1
        var readsAtRelease = -1
        var extraStarved = 0
        var readsAtFirstIdleStarved = -1
        var guard = 0
        loop@ while (guard++ < 200) {
            when (val r = asm.assembleChunk(chunk, buf)) {
                is AssembleResult.Produced -> sink.write(PackedAudioBuffer(r.packed.bytes.copyOf(), r.packed.frameCount, r.packed.clippedSamples))
                AssembleResult.Held -> Unit
                AssembleResult.Exhausted -> throw AssertionError("never exhausted")
                AssembleResult.Starved -> {
                    if (rig.host.holding) {
                        depthReads++
                        if (rig.host.releaseDue(depthBytes, bpf)) {
                            releasedAtDepth = depthBytes
                            writtenAtRelease = sink.frames()
                            readsAtRelease = src.reads
                            rig.host.release(null)
                            continue@loop
                        }
                        waits++
                        depthBytes -= chunk * bpf
                    } else {
                        if (++extraStarved == 1) readsAtFirstIdleStarved = src.reads
                        if (extraStarved >= 2) break@loop
                    }
                }
            }
        }
        assertEquals("two starved waits before G", 2, waits)
        assertEquals("released exactly at G", guardBytes, releasedAtDepth)
        assertEquals("the cut before the starve: 3000 read less 1000 held", 2000, writtenAtRelease)
        assertEquals("three depth reads, none after the host stopped holding", 3, depthReads)
        assertEquals(PassageState.IDLE, rig.host.state)
        assertEquals("every A frame written exactly once", 3000, sink.frames())
        val all = java.io.ByteArrayOutputStream()
        sink.writes.forEach { all.write(it.bytes, 0, it.frameCount * bpf) }
        val bytes = all.toByteArray()
        for (i in 0 until 3000) assertEquals("A frame $i, unmixed and in order", packed(aSample(i)), decode(bytes, i))
        assertEquals("the lead was served without reading the source: only the next starved read follows", readsAtRelease + 1, readsAtFirstIdleStarved)
    }
}
