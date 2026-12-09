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

package com.voxmachinaaudio.player.audio

import com.voxmachinaaudio.player.audio.diagnostics.EngineDiagnosticsPublisher
import com.voxmachinaaudio.player.audio.dither.DitherMode
import com.voxmachinaaudio.player.audio.dither.FixedDitherSource
import com.voxmachinaaudio.player.audio.diagnostics.IntegrityLedger
import com.voxmachinaaudio.player.audio.source.BufferedPcmFloatSource
import com.voxmachinaaudio.player.audio.source.PcmFloatBuffer
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.common.SessionClipCounts
import com.voxmachinaaudio.player.common.SessionClipLedger
import com.voxmachinaaudio.player.engine.session.AssembleResult
import com.voxmachinaaudio.player.engine.session.FloatPayloadAssembler
import com.voxmachinaaudio.player.heretical.dither.HereticalDitherMode
import com.voxmachinaaudio.player.heretical.session.HereticalPcmPacker
import com.voxmachinaaudio.player.heretical.session.HereticalPcmSource
import com.voxmachinaaudio.player.heretical.session.OutputEncoding
import com.voxmachinaaudio.player.heretical.session.bytesPerFrame
import com.voxmachinaaudio.player.heretical.session.HereticalPcmSpec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Even Interval G2, G-CLIP (I13a), the Kotlin half: every clip site counts BY VALUE with a constructed over,
 * the per-session carrier sums per site, a nonzero count moves no fidelity field, and the count never changes an output byte.
 *
 * Declared count semantics (SessionClipLedger KDoc, one definition): a sample is counted when the clamp's out-of-range arm was
 * taken for it, taken at the clamp's own comparison, after gain, after any dither that precedes the clamp, and after the
 * rounding the site itself performs. The edges tested below are the declared ones: 1.0f exactly is NOT a clamp (it rounds to the
 * rail), 1.0f plus a dither that carries it past the rail IS a clamp, a value that rounds to exactly the rail is not.
 */
class GClipCountTest {

    private fun spec(subslot: Int, bits: Int, format: PayloadFormat) = StreamSpec(
        sampleRateHz = 48000, channelCount = 2, subslotSize = subslot, bitResolution = bits, payloadFormat = format,
        endpointAddress = 1, feedbackEndpointAddress = 0, syncType = SyncType.ASYNCHRONOUS, maxPacketSize = 776,
    )
    private val s16 = spec(2, 16, PayloadFormat.S16_LE)
    private val s24 = spec(3, 24, PayloadFormat.S24_3LE)

    // ---- HeadroomApplier ----

    // TA1: four samples through the steady -2 dB attenuation (x0.7943282): 1.5 and -1.5 attenuate to +/-1.19 (out of range: counted), 1.0 and 0.5 to 0.794 / 0.397 (in range:
    //   not counted); the return is exactly 2, the clamped values are exactly +/-1.0, the in-range values are the attenuated products. The edge: 1.26f * 0.7943282f = 1.00083 is
    //   counted, 1.25f * 0.7943282f = 0.99291 is not (the declared "about +/-1.259f" threshold from both sides). The control (all in range) returns 0.
    // TA2: a listener whose peaks the float stage clamped is told the true number; a clean play is never accused.
    // TA3: G-CLIP I13a; HeadroomApplier.applyInPlace; SessionClipLedger count definition.
    @Test
    fun `HeadroomApplier returns the exact count of samples its clamp took, both signs, and the threshold edges`() {
        val s = floatArrayOf(1.5f, -1.5f, 1.0f, 0.5f)
        val n = HeadroomApplier.applyInPlace(s, s.size)
        assertEquals(2, n)
        assertEquals(1.0f, s[0], 0f); assertEquals(-1.0f, s[1], 0f)
        assertEquals(1.0f * HeadroomApplier.STABLE_HEADROOM_LINEAR, s[2], 0f)
        assertEquals(0.5f * HeadroomApplier.STABLE_HEADROOM_LINEAR, s[3], 0f)

        assertEquals("1.26 attenuates to 1.00083: counted", 1, HeadroomApplier.applyInPlace(floatArrayOf(1.26f), 1))
        assertEquals("1.25 attenuates to 0.99291: not counted", 0, HeadroomApplier.applyInPlace(floatArrayOf(1.25f), 1))
        assertEquals("control: all in range", 0, HeadroomApplier.applyInPlace(floatArrayOf(0.9f, -0.9f, 0f, 1.0f), 4))
        assertEquals("sampleCount bounds the scan: the third sample is outside the call", 1, HeadroomApplier.applyInPlace(floatArrayOf(2f, 0f, 2f), 2))
    }

    // ---- PcmPacker ----

    private fun pack(input: FloatArray, sp: StreamSpec, dither: Float? = null): PackedAudioBuffer =
        if (dither == null) PcmPacker.pack(input, sp)
        else PcmPacker.pack(input, sp, DitherMode.TPDF, FixedDitherSource(dither))

    // TA1: S16 and S24 with a constructed over (+1.5, -1.5, 0.5, 1.0): exactly 2 counted (1.0f rounds to the rail exactly: the declared edge, NOT a clamp), the rail bytes written,
    //   the in-range sample's bytes unchanged. The near-unity DITHER case: a sample of exactly 1.0f with a +0.9 LSB dither lands at 32767.9 -> 32768 > 32767: the clamp arm is taken and
    //   it IS counted (the former pre-dither basis, abs(sample) > 1.0f, counted 0 here); the same dither on 0.999f stays inside (32734.2): not counted; and a -1.0f with -0.9 LSB dither
    //   (-32766.9 - 0.9 = -32767.9 -> -32768: the min rail, in range) is NOT counted, so the asymmetric two's-complement edge is right.
    // TA2: loud masters at near-unity gain clip by a dither LSB; the confession counts what the clamp actually did, and no more.
    // TA3: G-CLIP I13a; PcmPacker FORCER/DETECTOR; the retired C2 pre-dither basis.
    @Test
    fun `PcmPacker counts by value the clamp arms taken, dither included, and the rail edges`() {
        for (sp in listOf(s16, s24)) {
            val r = pack(floatArrayOf(1.5f, -1.5f, 0.5f, 1.0f), sp)
            assertEquals("${sp.payloadFormat}: +1.5 and -1.5 counted; 1.0f is exactly the rail", 2L, r.clippedSamples)
        }
        val control = pack(floatArrayOf(0.25f, -0.25f, 0.5f, 1.0f), s16)
        assertEquals(0L, control.clippedSamples)

        assertEquals("1.0f + 0.9 LSB dither crosses the rail: a clamp, counted", 2L, pack(floatArrayOf(1.0f, 1.0f), s16, dither = 0.9f).clippedSamples)
        assertEquals("0.999f + 0.9 LSB dither stays inside", 0L, pack(floatArrayOf(0.999f, -0.999f), s16, dither = 0.9f).clippedSamples)
        assertEquals("-1.0f - 0.9 LSB rounds onto the min rail (-32768), which is in range", 0L, pack(floatArrayOf(-1.0f, -1.0f), s16, dither = -0.9f).clippedSamples)
    }

    // TA1: the output bytes of a packed over are identical with the count in force and as authored from the arithmetic: +1.5 -> 0xFF 0x7F (S16 +rail), -1.5 -> 0x00 0x80 (S16 min rail);
    //   an S24 over -> FF FF 7F / 00 00 80. Count-only: the bytes are the rails whatever the count says.
    // TA2: the count must not move a bit that reaches the DAC.
    // TA3: G-CLIP I13a; ShapedBitPinsTest sibling (modulated path untouched).
    @Test
    fun `PcmPacker output bytes at the rails are unchanged by the counting`() {
        val r16 = pack(floatArrayOf(1.5f, -1.5f), s16)
        assertArrayEquals(byteArrayOf(0xFF.toByte(), 0x7F, 0x00, 0x80.toByte()), r16.bytes)
        val r24 = pack(floatArrayOf(1.5f, -1.5f), s24)
        assertArrayEquals(byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0x7F, 0x00, 0x00, 0x80.toByte()), r24.bytes)
    }

    // ---- HereticalPcmPacker ----

    private fun hereticalPack(input: FloatArray, spec: HereticalPcmSpec, ledger: SessionClipLedger?): Pair<Long, ByteArray> {
        val out = ByteArray(input.size / 2 * spec.bytesPerFrame())
        val p = HereticalPcmPacker.packInto(input, input.size, spec, out, HereticalDitherMode.NONE, null, ledger)
        return p.clippedSamples to out
    }

    // TA1: S16_LE, S24_3LE, S24In32 with +2.0 / -2.0 / 0.5 / 1.0: 2 clamps each, handed to the ledger as hereticalPackerClamps by value (the other sites stay 0), and the output bytes are
    //   identical with a ledger and without (null). S32_LE (float passthrough arm) reports what its own packer reports and the ledger receives that same figure.
    // TA2: the heretical lane applies no level and no headroom: its clamp is the only place a hot master is caught, and it must be counted.
    // TA3: G-CLIP I13a; HereticalPcmPacker.packInto(clipLedger); Segregation Rules 1-2 (the ledger is in common/).
    @Test
    fun `HereticalPcmPacker hands its clamp count to the ledger by value and the bytes do not depend on the ledger`() {
        val input = floatArrayOf(2.0f, -2.0f, 0.5f, 1.0f)
        for (sp in listOf(HereticalPcmSpec.S16_LE, HereticalPcmSpec.S24_3LE, HereticalPcmSpec.S24In32)) {
            val ledger = SessionClipLedger()
            val (n, withLedger) = hereticalPack(input, sp, ledger)
            val (n0, without) = hereticalPack(input, sp, null)
            assertEquals("$sp: two clamps", 2L, n)
            assertEquals(n0, n)
            assertArrayEquals("$sp: bytes identical with and without the ledger", without, withLedger)
            val snap = ledger.snapshot()
            assertEquals("$sp: carrier site", SessionClipCounts(hereticalPackerClamps = 2L), snap)
        }
        val l32 = SessionClipLedger()
        val (n32, _) = hereticalPack(input, HereticalPcmSpec.S32_LE, l32)
        assertEquals("S32_LE: the ledger receives exactly the packer's own figure", n32, l32.snapshot().hereticalPackerClamps)
        // the control
        val clean = SessionClipLedger()
        hereticalPack(floatArrayOf(0.1f, -0.1f), HereticalPcmSpec.S16_LE, clean)
        assertEquals(0L, clean.snapshot().total)
    }

    // ---- HereticalPcmSource ----

    private class FloatSrc(private val data: FloatArray) : com.voxmachinaaudio.player.heretical.source.PcmFloatSource {
        override val sampleRateHz = 48000
        override val channelCount = 2
        override val sourceBitDepth = 24
        private var pos = 0
        override val isExhausted: Boolean get() = pos >= data.size
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            val frames = minOf(requestedFrames, (data.size - pos) / 2)
            System.arraycopy(data, pos, target, 0, frames * 2)
            pos += frames * 2
            return frames
        }
        override fun close() {}
    }

    private fun readAll(enc: OutputEncoding, data: FloatArray, ledger: SessionClipLedger?): ByteArray {
        val src = HereticalPcmSource(FloatSrc(data), framesPerChunk = data.size / 2, outputEncoding = enc, clipLedger = ledger)
        val bps = if (enc == OutputEncoding.PCM_16BIT) 2 else 3
        val buf = ByteArray(data.size * bps)
        val n = src.read(buf, 0, buf.size)
        assertEquals(data.size * bps, n)
        return buf
    }

    // TA1: S24: +2.0, -2.0, 0.5, 0.25 (no dither on S24): exactly 2 reach hereticalSourceClamps, once per read, bytes the rails (FF FF 7F / 00 00 80), identical with a null ledger. The declared
    //   edge: 1.0f rounds to 8388607 exactly -> not a clamp; the next float above 1.0f (1.0000001f -> 8388607.8 -> 8388608) IS (a one-LSB window, no bit moved). S16 (random dither, so only
    //   far-over samples are constructed): +3.0 / -3.0 are over by far more than the 1 LSB dither -> 2 counted, and 0.0f samples (dither +/-1 LSB cannot reach the rail) 0.
    // TA2: a heretical listener sees the same truth as an engine one: the clamp is counted at the source when the source packs.
    // TA3: G-CLIP I13a; HereticalPcmSource(clipLedger).
    @Test
    fun `HereticalPcmSource counts S24 and S16 clamps by value once per read and writes the same bytes without a ledger`() {
        val s24 = OutputEncoding.PCM_24BIT
        val ledger = SessionClipLedger()
        val data = floatArrayOf(2.0f, -2.0f, 0.5f, 0.25f)
        val withL = readAll(s24, data, ledger)
        val withoutL = readAll(s24, data, null)
        assertArrayEquals(withoutL, withL)
        assertArrayEquals(byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0x7F), withL.copyOfRange(0, 3))
        assertArrayEquals(byteArrayOf(0x00, 0x00, 0x80.toByte()), withL.copyOfRange(3, 6))
        assertEquals(SessionClipCounts(hereticalSourceClamps = 2L), ledger.snapshot())

        val edge = SessionClipLedger()
        readAll(s24, floatArrayOf(1.0f, 1.0f), edge)
        assertEquals("1.0f is exactly the rail", 0L, edge.snapshot().hereticalSourceClamps)
        readAll(s24, floatArrayOf(Math.nextUp(1.0f), Math.nextUp(1.0f)), edge)
        assertEquals("the float above 1.0f rounds one LSB past the rail: the declared window", 2L, edge.snapshot().hereticalSourceClamps)

        val l16 = SessionClipLedger()
        readAll(OutputEncoding.PCM_16BIT, floatArrayOf(3.0f, -3.0f, 0.0f, 0.0f), l16)
        assertEquals(2L, l16.snapshot().hereticalSourceClamps)
    }

    // ---- The carrier ----

    // TA1: each add* lands in its own field and only there (a distinct prime per site); total is the sum of the five including dvcClamps passed to snapshot; zero and negative adds are ignored;
    //   a fresh ledger is the reset (all zero); two snapshots are independent values.
    // TA2: the one confession shows which stage clipped, so a listener can act on it.
    // TA3: G-CLIP I13a; SessionClipLedger / SessionClipCounts.
    @Test
    fun `the carrier sums per site, the total is the sum, and a fresh ledger is the reset`() {
        val l = SessionClipLedger()
        l.addHeadroom(2); l.addPacker(3); l.addHereticalPacker(5); l.addHereticalSource(7)
        l.addHeadroom(0); l.addPacker(-4)
        val s = l.snapshot(dvcClamps = 11)
        assertEquals(SessionClipCounts(dvcClamps = 11, headroomClamps = 2, packerClamps = 3, hereticalPackerClamps = 5, hereticalSourceClamps = 7), s)
        assertEquals(28L, s.total)
        assertEquals(0L, SessionClipLedger().snapshot().total)
        l.addPacker(1)
        assertEquals("an earlier snapshot is a value, not a view", 3L, s.packerClamps)
    }

    private fun assembler(bitPerfect: Boolean, value: Float, frames: Int): Pair<FloatPayloadAssembler, SessionClipLedger> {
        val buffer = PcmFloatBuffer(channelCount = 2, capacityFrames = frames + 64)
        val source = BufferedPcmFloatSource(SourceFormat(sampleRateHz = 48000, channelCount = 2, sourceBitDepth = 32), buffer)
        buffer.write(FloatArray(frames * 2) { value }, 0, frames)
        val ledger = SessionClipLedger()
        val a = FloatPayloadAssembler(
            source = source, spec = s24, framesPerChunk = 64, bitPerfect = bitPerfect, eqProcessorProvider = { null },
            ledger = IntegrityLedger(16), clipLedger = ledger,
        )
        return a to ledger
    }

    // TA1: through the real assembler, 10 frames of +1.5: on the headroom path (bitPerfect = false, no EQ) the -2 dB stage attenuates to 1.19 and clamps all 20 samples at the float clamp
    //   (headroomClamps 20) and the packer then sees exactly 1.0f (the rail, not a clamp: packerClamps 0); on the BIT_PERFECT path (no headroom) the packer's integer clamp takes them
    //   (packerClamps 20, headroomClamps 0). The same bytes (the rail) come out of both. total = 20 either way: the sites are attributed, not double counted.
    // TA2: a hot master is confessed once, at the stage that clamped it.
    // TA3: G-CLIP I13a; FloatPayloadAssembler wiring (addHeadroom / addPacker).
    @Test
    fun `the assembler attributes a hot master to the stage that clamped it, once`() {
        val (a1, l1) = assembler(bitPerfect = false, value = 1.5f, frames = 10)
        val out1 = ByteArray(64 * 2 * 3)
        assertTrue(a1.assembleChunk(64, out1) is AssembleResult.Produced)
        assertEquals(SessionClipCounts(headroomClamps = 20L), l1.snapshot())

        val (a2, l2) = assembler(bitPerfect = true, value = 1.5f, frames = 10)
        val out2 = ByteArray(64 * 2 * 3)
        assertTrue(a2.assembleChunk(64, out2) is AssembleResult.Produced)
        assertEquals(SessionClipCounts(packerClamps = 20L), l2.snapshot())
        assertArrayEquals("the rail bytes are the same either way", out1.copyOf(60), out2.copyOf(60))

        val (a3, l3) = assembler(bitPerfect = true, value = 0.5f, frames = 10)
        assertTrue(a3.assembleChunk(64, ByteArray(64 * 2 * 3)) is AssembleResult.Produced)
        assertEquals("control: a clean play carries no confession", 0L, l3.snapshot().total)
    }

    // ---- The publisher and the fidelity fields ----

    // TA1: attachClipLedger publishes the carrier at once (a fresh ledger: all zero); a periodic tier with transport.dvcClampCount = 9 folds dvcClamps = 9 together with the ledger's sites
    //   (total = ledger + 9); resetSession clears clipCounts to null (session-scoped); a re-attach of a FRESH ledger replaces the prior session's counts. The fidelity fields (render, source,
    //   transport minus the count, pacing) are untouched by any of it: PlaybackDiagnostics.copy(clipCounts = ...) round-trips the rest unchanged, and RenderFidelityComputer / RenderTruth do not
    //   mention the carrier (source pin) -- a nonzero count cannot move LOSSLESS_PROCESSING or diag.F2.
    // TA2: a clip confession is a confession, not a downgrade of the tier the listener was promised.
    // TA3: G-CLIP I13a; EngineDiagnosticsPublisher; sub-charter diag.U1 / diag.F2.
    @Test
    fun `the publisher folds the native count into the carrier per session and moves no fidelity field`() {
        val pub = EngineDiagnosticsPublisher()
        assertNull(pub.diagnostics.value.clipCounts)
        val before = pub.diagnostics.value

        val ledger = SessionClipLedger()
        pub.attachClipLedger(ledger)
        assertEquals(SessionClipCounts(), pub.diagnostics.value.clipCounts)

        ledger.addPacker(4); ledger.addHeadroom(1)
        pub.updatePeriodicTier(TransportDiagnostics(dvcClampCount = 9L), null)
        val c = pub.diagnostics.value.clipCounts!!
        assertEquals(SessionClipCounts(dvcClamps = 9, headroomClamps = 1, packerClamps = 4), c)
        assertEquals(14L, c.total)

        val d = pub.diagnostics.value
        assertEquals("no fidelity field moved", before.render, d.render)
        assertEquals(before.source, d.source)
        assertEquals(before.copy(transport = d.transport, pacing = d.pacing, clipCounts = d.clipCounts), d)

        pub.attachClipLedger(SessionClipLedger())
        assertEquals("a new session's ledger replaces the old counts", SessionClipCounts(dvcClamps = 9), pub.diagnostics.value.clipCounts)

        pub.resetSession()
        assertNull(pub.diagnostics.value.clipCounts)
    }

    // TA1: the fidelity computers never read the carrier: neither RenderFidelityComputer.kt nor RenderTruth.kt nor StageClassification.kt contains "clipCounts", "SessionClipLedger" or
    //   "dvcClamp" (the control: PlaybackDiagnostics.kt does, proving the grep reads the right tree).
    // TA2: see above. TA3: G-CLIP "a confession, not a tier"; diag.F2.
    @Test
    fun `the tier computers do not read the clip carrier`() {
        val root = listOf(File("app/src/main"), File("src/main")).first { it.isDirectory }
        fun src(rel: String) = File(root, "java/com/voxmachinaaudio/player/$rel").readText()
        val words = listOf("clipCounts", "SessionClipLedger", "dvcClamp")
        for (f in listOf("audio/diagnostics/RenderFidelityComputer.kt", "audio/diagnostics/RenderTruth.kt", "audio/diagnostics/StageClassification.kt")) {
            for (w in words) assertTrue("$f must not mention $w", !src(f).contains(w))
        }
        assertTrue(src("audio/diagnostics/PlaybackDiagnostics.kt").contains("clipCounts"))
    }

    // ---- The parse of index 36 and the array length ----

    // TA1: the Kotlin side reads the native index it should: DIAG_DVC_CLAMP_COUNT = 36 equals the native kDiagDvcClampCount = 36 (and sits right after the packet clamp at 35),
    //   DIAG_ARRAY_LENGTH = kDiagArrayLength = 38, NativeUsbByteSink fills TransportDiagnostics.dvcClampCount from that constant, and the native setter writes arr[kDiagDvcClampCount].
    //   (The JNI parse itself needs an open transport; the device smoke below the line is the integrity gtest and the fill site pinned here.)
    // TA2: a version skew in the diag array silently zeroes every counter after the skew.
    // TA3: G-CLIP; the two array-length pins (DiscernedCadence / StickyFollower) re-pinned 36 -> 37 -> 38.
    @Test
    fun `the diagnostics index 36 is declared in both tongues and read into dvcClampCount`() {
        val root = listOf(File("app/src/main"), File("src/main")).first { it.isDirectory }
        fun strip(t: String) = t.lineSequence().filterNot { it.trimStart().let { l -> l.startsWith("*") || l.startsWith("//") } }.joinToString("\n")
        val cpp = strip(File(root, "cpp/usb_iso_transport.cpp").readText())
        val bridge = strip(File(root, "java/com/voxmachinaaudio/player/audio/UsbIsoJniBridge.kt").readText())
        val sink = strip(File(root, "java/com/voxmachinaaudio/player/audio/NativeUsbByteSink.kt").readText())
        assertTrue(Regex("""kDiagPacketClampCount\s*=\s*35""").containsMatchIn(cpp))
        assertTrue(Regex("""kDiagDvcClampCount\s*=\s*36""").containsMatchIn(cpp))
        assertTrue(Regex("""kDiagArrayLength\s*=\s*38""").containsMatchIn(cpp))
        assertTrue(cpp.contains("arr[kDiagDvcClampCount]"))
        assertTrue(Regex("""DIAG_PACKET_CLAMP_COUNT\s*=\s*35""").containsMatchIn(bridge))
        assertTrue(Regex("""DIAG_DVC_CLAMP_COUNT\s*=\s*36""").containsMatchIn(bridge))
        assertTrue(Regex("""DIAG_ARRAY_LENGTH\s*=\s*38""").containsMatchIn(bridge))
        assertTrue(Regex("""dvcClampCount\s*=\s*get\(UsbIsoJniBridge\.DIAG_DVC_CLAMP_COUNT\)""").containsMatchIn(sink))
    }
}
