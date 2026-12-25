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
import com.voxmachinaaudio.player.audio.source.HotSwappableResamplerSource
import com.voxmachinaaudio.player.audio.source.SwappablePcmSource
import com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.common.PassageSourceKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Rite of the Woven Passage, G1b-i (gate audit T1; Scrutator P1-1, Logis P1-2): the assembled seam. A REAL
 * [HotSwappableResamplerSource] over A then B (a same-rate drain-swap through a real [SwappablePcmSource], the
 * bypass mode, so no native kernel is loaded) feeds a REAL [FloatPayloadAssembler] with an attached REAL
 * [PassageHost]; the bridge's commit hook `atOutgoingEnd` runs a production-shaped arm (the real
 * [PassageHost.armValid], then `armMix` on a pass, or `release { record cursor }` on a failure); the assembler
 * drains into a recording [UsbByteSink], crediting a `framesEmitted` per Produced as the session does.
 *
 * DECLARED fakes (TA3): the recording sink (the existing [UsbByteSink] interface; `NativeUsbByteSink` is JNI);
 * the drain loop is a mirror of the session's Produced / Held / Exhausted arms; the arm closure mirrors
 * `placeBoundary`'s validate-then-arm shape (the real wrapper is a lambda inside the bridge and is pinned
 * structurally in [PassageWiringPinTest]). Not faked: the HWSS boundary index and truncation, the swap commit,
 * the assembler, the packer and the host. Gate invariants discharged: G1b-3, G1b-4. Attestation standard:
 * `Doctrine/test_attestation_charter.md`.
 */
class PassageHwssSeamTest {

    private val out = 48_000
    private val chunk = 256
    private val lf = 1_000
    private val nA = 3_000
    private val nB = 2_000

    private val spec = StreamSpec(
        sampleRateHz = out, channelCount = 2, subslotSize = 3, bitResolution = 24,
        payloadFormat = PayloadFormat.S24_3LE, endpointAddress = 1, feedbackEndpointAddress = 0,
        syncType = SyncType.ASYNCHRONOUS, maxPacketSize = 576,
    )
    private val bpf = 6

    private fun aSample(k: Int) = ((k % 1000) + 1) / 2000f
    private fun bSample(j: Int) = -(((j % 1000) + 1) / 2000f)

    /** A finite same-rate track whose frame k is [sample] (k) on both channels. */
    private class Track(private val frames: Int, private val sample: (Int) -> Float) : PcmFloatSource {
        override val sampleRateHz = 48_000
        override val channelCount = 2
        override val sourceBitDepth = 24
        private var pos = 0
        override val isExhausted: Boolean get() = pos >= frames
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            val n = requestedFrames.coerceAtMost(frames - pos).coerceAtLeast(0)
            for (i in 0 until n) { val v = sample(pos + i); target[2 * i] = v; target[2 * i + 1] = v }
            pos += n
            return n
        }
        override fun close() = Unit
    }

    /** The assembler's source: counts what the HWSS hands over (the assembler's input). */
    private class Counting(private val src: PcmFloatSource) : PcmFloatSource by src {
        var framesRead = 0
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int =
            src.readInterleaved(target, requestedFrames).also { framesRead += it }
    }

    private class RecordingSink : UsbByteSink {
        val writes = mutableListOf<PackedAudioBuffer>()
        override fun open(deviceFd: Int, endpointProfile: DescriptorProfile, streamSpec: StreamSpec) {}
        override fun notifySetCurResult(succeeded: Boolean) {}
        override fun write(buffer: PackedAudioBuffer) { writes.add(buffer) }
        override fun close() {}
        override fun diagnostics(): TransportDiagnostics = TransportDiagnostics()
    }

    private fun decode(bytes: ByteArray, k: Int): Int {
        val o = k * bpf
        return (bytes[o].toInt() and 0xFF) or ((bytes[o + 1].toInt() and 0xFF) shl 8) or (bytes[o + 2].toInt() shl 16)
    }

    private fun packed(v: Float): Int = decode(PcmPacker.pack(FloatArray(2) { v }, spec).bytes, 0)

    private class Outcome(
        val bytes: ByteArray, val frames: Int, val held: Int,
        val cursorAtAction: Long, val heldAtAction: Int, val armed: Boolean, val actions: Int,
    )

    /** Runs the whole assembled seam; [entryIdAtCommit] differs from the armed id (7) to make the validation fail. */
    private fun run(entryIdAtCommit: Long): Outcome {
        val rig = PassageSeam.newHost(2, out)
        check(rig.engage(lf)) { "engagement refused" }
        val sink = RecordingSink()
        var framesEmitted = 0L
        var cursor = -1L
        var heldAtAction = -1
        var armed = false
        var actions = 0

        val inner = SwappablePcmSource(Track(nA, ::aSample))
        val hws = HotSwappableResamplerSource(
            inner = inner, inputRateHz = out, outputRateHz = out, filterMode = ResamplerFilterMode.MATHEMATICAL,
            resamplerFactory = { _, _ -> throw AssertionError("a same-rate drain-swap must not build a kernel") },
            resamplerCeilingExceeded = { _, _, _, _ -> false },
        )
        // The production-shaped arm: validate (the real armValid over the live facts), then arm or defer.
        val arm: () -> Unit = {
            actions++
            heldAtAction = rig.held
            val valid = PassageHost.armValid(
                policyClassifiedUnder = FidelityPolicy.WIDE, floatPayloadDomain = true, reservoirTransportLive = true,
                outputRateHz = out, committedEntryId = entryIdAtCommit, armedNextEntryId = rig.host.armedNextEntryId,
                declaredFramesB = nB.toLong(), heldFrames = rig.held,
                sourceKindB = PassageSourceKind.PCM, sourceRateHzB = out,
            )
            if (valid) { cursor = framesEmitted; armed = true; rig.arm(1f) }
            else rig.release { cursor = framesEmitted }
        }
        inner.prepareSwap(Track(nB, ::bSample), nB.toLong(), 0L, { 0L }, {
            hws.reconfigure(out)
            hws.atOutgoingEnd(arm)
        })

        val counting = Counting(hws)
        val asm = FloatPayloadAssembler(
            source = counting, spec = spec, framesPerChunk = chunk, bitPerfect = true,
            eqProcessorProvider = { null }, ledger = IntegrityLedger(16),
        )
        PassageSeam.attach(asm, rig)

        val buf = ByteArray(chunk * bpf)
        var held = 0
        var guard = 0
        loop@ while (guard++ < 20_000) {
            when (val r = asm.assembleChunk(chunk, buf)) {
                is AssembleResult.Produced -> {
                    assertEquals("charter A4", r.framesProduced * bpf, r.packed.bytes.size)
                    sink.write(PackedAudioBuffer(r.packed.bytes.copyOf(), r.packed.frameCount, r.packed.clippedSamples))
                    framesEmitted += r.framesProduced
                }
                AssembleResult.Held -> held++
                AssembleResult.Exhausted -> break@loop
                AssembleResult.Starved -> Unit
            }
            // G1b-4 at every result: written = input - held (once armed, the mix is 1:1, so input - h).
            val owed = if (armed) heldAtAction else rig.held
            assertEquals("written = input - held at result $guard", counting.framesRead.toLong() - owed, framesEmitted)
        }
        assertTrue("the drain finished", guard < 20_000)
        val all = java.io.ByteArrayOutputStream()
        sink.writes.forEach { all.write(it.bytes, 0, it.frameCount * bpf) }
        return Outcome(all.toByteArray(), framesEmitted.toInt(), held, cursor, heldAtAction, armed, actions)
    }

    /**
     * TA1 (what tested): Real HWSS (same-rate drain-swap A 3000 frames to B 2000) into the real assembler with
     *   a host engaged at Lf = 1000; the HWSS boundary action runs the real `armValid` (pass), records the
     *   cursor (frames credited so far) and arms MIX. Asserts the action ran exactly once with 1000 frames
     *   held; the cursor is 2000 = A's last packed frame + 1 (the cut); written = input - held (h once armed)
     *   after every result; A is exact for frames 0..1999; frames 2000..2999 equal the oracle mix of A's
     *   held tail and B's first 1000 within one 24-bit step; frames 3000..3999 are B 1000..1999 exactly; 4000
     *   frames in all.
     *
     * TA2 (user-observable): On Wide with a crossfade, the outgoing track plays unchanged until a second
     *   before its end, then blends into the next track, which then plays on exactly as it is; the next
     *   track's title and gain change at the first sample of the blend, with no frame dropped or doubled.
     *
     * TA3 (semantics): Preserves charter.C1(a) and G1b-3 (the write cursor at the arm is the cut: B's entry
     *   and marker land at the frame after A's last packed frame) and G1b-4 (no frame lost or duplicated), across
     *   the real HWSS commit and boundary index. DECLARED fakes: the recording sink, the session-mirror
     *   drain loop, the validate-then-arm closure.
     */
    @Test
    fun `MIX path through the real HWSS - the cut is the frame after A's last packed frame`() {
        val o = run(entryIdAtCommit = 7L)
        assertEquals("the boundary action ran once", 1, o.actions)
        assertTrue("validation passed and MIX armed", o.armed)
        assertEquals("1000 frames held at the arm", lf, o.heldAtAction)
        assertEquals("the cursor at the arm is A's last packed frame + 1", (nA - lf).toLong(), o.cursorAtAction)
        assertEquals("three whole fill chunks held", 3, o.held)
        assertEquals("A and B overlap by the held span", nA + nB - lf, o.frames)
        for (i in 0 until nA - lf) assertEquals("A frame $i", packed(aSample(i)), decode(o.bytes, i))
        for (i in nA - lf until nA) {
            val j = i - (nA - lf)
            val want = packed(PassageSeam.oracle(aSample(i), bSample(j), j, lf, 1f).toFloat())
            assertTrue("mixed frame $i: want $want got ${decode(o.bytes, i)}", abs(want - decode(o.bytes, i)) <= 1)
        }
        for (i in nA until nA + nB - lf) assertEquals("B frame ${i - (nA - lf)}", packed(bSample(i - (nA - lf))), decode(o.bytes, i))
    }

    /**
     * TA1 (what tested): The same assembled seam with the validation failing (the queue entry id at the
     *   commit differs from the armed id); the boundary action defers a body through `host.release`. Asserts
     *   the action ran once with 1000 held; the deferred body ran exactly once and saw the cursor = 3000 (ALL
     *   of A written) with no B frame written before it; written = input - held after every result (the lead
     *   and any stashed B frames count as held); every A frame is written once, unmixed, in order, before B;
     *   B follows from its first frame, in order, unmixed; 5000 frames in all.
     *
     * TA2 (user-observable): When the next track fails its last-moment check, the outgoing track plays out
     *   whole and untouched, and the next begins at its true first sample, with its marker laid at exactly that
     *   frame: no skipped, repeated or half-faded audio.
     *
     * TA3 (semantics): Preserves the ruling "validate first, defer the placement" (the body runs at the top of
     *   the next read once the lead is served, with the cursor exact), G1b-3 on the RELEASE path (the cut is
     *   the frame after A's last packed frame: all of A) and G1b-4. DECLARED fakes as above.
     */
    @Test
    fun `failure path through the real HWSS - A is served whole, unmixed, before the deferred body and B`() {
        val o = run(entryIdAtCommit = 8L)
        assertEquals("the boundary action ran once", 1, o.actions)
        assertTrue("validation failed: MIX never armed", !o.armed)
        assertEquals("1000 frames held at the release", lf, o.heldAtAction)
        assertEquals("the deferred body saw the cursor at the end of ALL of A", nA.toLong(), o.cursorAtAction)
        assertEquals("A and B are both whole", nA + nB, o.frames)
        for (i in 0 until nA) assertEquals("A frame $i", packed(aSample(i)), decode(o.bytes, i))
        for (j in 0 until nB) assertEquals("B frame $j", packed(bSample(j)), decode(o.bytes, nA + j))
    }
}
