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

import com.voxmachinaaudio.player.engine.tempered.StageStress
import com.voxmachinaaudio.player.engine.tempered.TemperedStageTestBase
import com.voxmachinaaudio.player.heretical.dsd.DsdRate
import com.voxmachinaaudio.player.heretical.dsp.HereticalTemperedResolution
import com.voxmachinaaudio.player.heretical.dsp.TemperedProcessor as HereticalStage
import com.voxmachinaaudio.player.heretical.source.PcmFloatSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import sun.misc.Unsafe

/**
 * Rite of the Basshead's Benediction G4, the Regent's ruling "Reset at requested frame" (2026-11-15): on every seek the heretical stage resets at the REQUESTED source frame
 * (the frame the seek asked for), `fromRest = (frame == 0)`; no landing is read, BassPrint never steps
 * aside on a seek, on any decoder (libFLAC, FFmpeg, MediaCodec alike).
 *
 * ## What is and is not reachable on the plain JVM
 * `HereticalSessionFactory.create` reaches a decoded first chunk only through `HereticalDecodeResolver.open` (native decoders / MediaCodec: no seam, as the sibling
 * `HereticalTemperedFactoryTest` records), so the decoders themselves cannot be driven. What IS driven: the factory's private `placeTemperedStage` (by reflection, on an
 * Unsafe-allocated instance: the method reads no state of the factory), the real chain builder, the real stage and the real `HereticalSeekMath`. What is PINNED to source
 * text, and marked so below: the two lines that hand the requested frame to the placement (PCM `seekRequestedFrame = srcSeek`, DSD `seekRequestedFrame = srcSeekDsd`) and the
 * Penitent deferred reset line. The no-step-aside-on-any-decoder claim is shown as UNREACHABLE: the placement takes no decoder or landing input, and the placement holds no step-aside at all, so no seek state can name one.
 *
 * This is NOT USB's live-seek rule: USB passes `fromRest = false` on a live seek because its stage persists across the seek. This lane builds a fresh stage per create, so frame 0 is a cold
 * start (`fromRest = true`) and frame N > 0 is a mid-track reset at N (`fromRest = false`).
 *
 * TA1: each test names its kind (behavioural or pin).
 * TA2: a listener who seeks with BassPrint on keeps BassPrint on, on every decoder, with the follower's phase aligned to the frame the seek asked for.
 * TA3: arch.DSP.1(d)(iii); the Regent's rulings 2026-11-15.
 */
class HereticalG4FinalShapeResetTest : TemperedStageTestBase() {

    // ------------------------------------------------------------------------------------------------------------------------------ fixtures

    private val factory: HereticalSessionFactory by lazy {
        val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").also { it.isAccessible = true }.get(null) as Unsafe
        unsafe.allocateInstance(HereticalSessionFactory::class.java) as HereticalSessionFactory
    }

    private class Placement(val build: HereticalTemperedBuild?, val level: HereticalTemperedLevel?)

    private val placeMethod by lazy {
        HereticalSessionFactory::class.java.getDeclaredMethod(
            "placeTemperedStage", HereticalTemperedSnapshot::class.java, Int::class.javaPrimitiveType!!,
            Long::class.javaPrimitiveType!!, Boolean::class.javaPrimitiveType!!,
        ).also { it.isAccessible = true }
    }

    private fun place(s: HereticalTemperedSnapshot?, rate: Int, requestedFrame: Long, defer: Boolean = false): Placement {
        val p = placeMethod.invoke(factory, s, rate, requestedFrame, defer)!!
        fun <T> field(n: String): T? { @Suppress("UNCHECKED_CAST") return p.javaClass.getDeclaredField(n).also { it.isAccessible = true }.get(p) as T? }
        return Placement(field("build"), field("level"))
    }

    private val measured = HereticalMeasuredLoudness(lufs = -20.0, truePeakDbtp = -6.0)

    private fun snapshotOfStress(x: FloatArray, fs: Int): HereticalTemperedSnapshot {
        val res = stressResolution(peaks(x, fs, 80.0), 2.0, 2.0, 80.0, fs)
        return HereticalTemperedSnapshot(
            tempered = true, measured = measured,
            resolveAt = {
                HereticalTemperedLevel(
                    HereticalTemperedResolution(res.shelfGain, res.headroomLinear, res.sigma, res.shapingGain, res.synthesisCornerHz, upperGain = res.upperGain),
                    creditDb = 3f, netLevelDb = -3.0, liftDb = res.liftDb, upperLiftDb = com.voxmachinaaudio.player.engine.tempered.temperedUpperLiftDb(res.upperGain),
                )
            },
        )
    }

    private class ArraySource(private val data: FloatArray, start: Int, override val sampleRateHz: Int, override val channelCount: Int = 2) : PcmFloatSource {
        private var at = start * channelCount
        override val sourceBitDepth: Int = 24
        override val isExhausted: Boolean get() = at >= data.size
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            val n = minOf(requestedFrames, (data.size - at) / channelCount)
            System.arraycopy(data, at, target, 0, n * channelCount)
            at += n * channelCount
            return n
        }
        override fun close() {}
    }

    private fun buildChain(build: HereticalTemperedBuild?, fs: Int, x: FloatArray, startFrame: Int) =
        HereticalDspChainBuilder.build(
            baseSource = ArraySource(x, startFrame, fs), sourceSampleRateHz = fs,
            getEqConfiguration = { null }, getConvolverConfiguration = { null }, getLoadedConvolverIr = { null },
            getCrossfeedConfiguration = { null }, getAuditoryCompConfiguration = { null }, temperedBuild = build,
        )

    private fun readAll(src: PcmFloatSource, frames: Int): FloatArray {
        val out = FloatArray(frames * src.channelCount)
        var at = 0
        val buf = FloatArray(1024 * src.channelCount)
        while (at < frames) {
            val n = src.readInterleaved(buf, minOf(1024, frames - at))
            if (n <= 0) break
            System.arraycopy(buf, 0, out, at * src.channelCount, n * src.channelCount)
            at += n
        }
        return out
    }

    private fun bitsEqual(a: FloatArray, b: FloatArray): Boolean {
        if (a.size != b.size) return false
        for (i in a.indices) if (a[i].toRawBits() != b[i].toRawBits()) return false
        return true
    }

    /** The stage alone, reset as given, over the track from [startFrame] to the end: the oracle every chain output is compared with. */
    private fun reference(level: HereticalTemperedLevel, fs: Int, x: FloatArray, startFrame: Int, fromRest: Boolean, trackFrame: Long): FloatArray {
        val ref = HereticalStage(2, fs).apply { reset(level.resolution, fromRest = fromRest, trackFrame = trackFrame) }
        val out = x.copyOfRange(startFrame * 2, x.size)
        ref.process(out, out.size / 2)
        return out
    }

    private fun source(rel: String): String {
        var dir: java.io.File? = java.io.File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (file in listOf(java.io.File(dir, "app/$rel"), java.io.File(dir, rel))) {
                if (file.exists()) {
                    return file.readText().replace("\r\n", "\n").lineSequence()
                        .filterNot { val s = it.trimStart(); s.startsWith("*") || s.startsWith("//") || s.startsWith("/*") }.joinToString("\n")
                }
            }
            dir = dir.parentFile
        }
        error("source not found: $rel")
    }

    private val factorySource get() = source("src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalSessionFactory.kt")

    // ------------------------------------------------------------------------------------------------------------------------------ item 2: PCM

    /**
     * TA1 (behavioural): the PCM arm. A heretical create with a seek to the requested frame N > 0 places the stage with `trackFrame = N`, `fromRest = false`: the stage the real chain builder
     *   then holds is ACTIVE after the seek and its output over the rest of the track is bit-identical to a reference stage reset at N, and differs from one reset a frame earlier
     *   (the follower's phase follows the reset frame). With no seek (N = 0) the placement is `fromRest = true` at frame 0, and the chain's output is bit-identical to a
     *   reference stage reset from rest. A seek whose requested frame is 0 is from rest too (`fromRest = (frame == 0)`).
     * TA2: the listener who seeks with BassPrint on hears the stage, phase-aligned to the frame he asked for.
     * TA3: the Regent's ruling "Reset at requested frame"; `placeTemperedStage`.
     */
    @Test
    fun `PCM - a seek resets the stage at the requested frame, no seek resets it from rest, and the stage is active either way`() {
        val fs = 48_000
        val x = stress(StageStress.KICKS, fs, 4.0, 80.0)
        val snap = snapshotOfStress(x, fs)

        for (n in longArrayOf(1L, 20_005L, 90_001L)) {
            val p = place(snap, fs, requestedFrame = n)
            val b = p.build!!
            assertFalse("N=$n: a seek above frame 0 is not from rest", b.fromRest)
            assertEquals("N=$n: the reset frame is the REQUESTED frame", n, b.trackFrame)
            assertFalse("N=$n: the reset is not deferred on the PCM arm", b.deferReset)
            assertNotNull(p.level)
            val chain = buildChain(b, fs, x, startFrame = n.toInt())
            assertTrue("N=$n: the stage is active after the seek", chain.third.temperedActive)
            assertFalse(chain.third.temperedBuildFailed)
            val got = readAll(chain.first, x.size / 2 - n.toInt())
            assertTrue("N=$n: bit-identical to a stage reset at N", bitsEqual(got, reference(p.level!!, fs, x, n.toInt(), fromRest = false, trackFrame = n)))
            // the negative control (the follower's phase follows the reset frame) holds at 20_005, the frame the sibling test proved it at; it is not asserted at every N (some neighbours share a decimation phase)
            if (n == 20_005L) assertFalse("N=$n: and not to one reset a frame earlier", bitsEqual(got, reference(p.level!!, fs, x, n.toInt(), fromRest = false, trackFrame = n - 1)))
        }

        val rest = place(snap, fs, requestedFrame = 0L)
        assertTrue("no seek: from rest", rest.build!!.fromRest)
        assertEquals(0L, rest.build!!.trackFrame)
        val restChain = buildChain(rest.build, fs, x, startFrame = 0)
        assertTrue(restChain.third.temperedActive)
        assertTrue("no seek: bit-identical to a stage reset from rest", bitsEqual(readAll(restChain.first, x.size / 2), reference(rest.level!!, fs, x, 0, fromRest = true, trackFrame = 0L)))

        val zero = place(snap, fs, requestedFrame = 0L)
        assertTrue("a seek whose requested frame is 0 is from rest (frame == 0)", zero.build!!.fromRest)
        assertEquals(0L, zero.build!!.trackFrame)
    }

    /**
     * TA1 (behavioural: the unreachable is shown unreachable): BassPrint never steps aside on a seek, on any decoder (libFLAC, FFmpeg, MediaCodec alike). The placement's parameter list is
     *   exactly (snapshot, source rate, requested frame, defer): no decoder, no landing, no reported position can reach it; the placement holds a build and a level and nothing else (no step-aside exists);
     *   no seek state can name a stand-aside; and across a table of requested frames (0, 1, mid, the largest Long) and source rates (44.1k to 705.6k)
     *   the placement carries a build, a level and no step-aside, the stage active in the real chain.
     * TA2: a MediaCodec-decoded track seeks like a FLAC one: BassPrint stays on.
     * TA3: the Regent's ruling "no landing is read; BassPrint never steps aside on a seek, on any decoder (MediaCodec included)"; standing rule: edge cases are made unreachable.
     */
    @Test
    fun `no decoder or landing reaches the placement and a seek cannot step the stage aside`() {
        assertEquals(
            listOf(HereticalTemperedSnapshot::class.java, Int::class.javaPrimitiveType, Long::class.javaPrimitiveType, Boolean::class.javaPrimitiveType),
            placeMethod.parameterTypes.toList(),
        )
        val instanceFields = placeMethod.returnType.declaredFields.filterNot { java.lang.reflect.Modifier.isStatic(it.modifiers) }.map { it.name }.sorted()
        assertEquals("the placement holds a build and a level and nothing that could name a step-aside", listOf("build", "level"), instanceFields)

        val fs = 48_000
        val x = stress(StageStress.KICKS, fs, 0.3, 80.0)
        val snap = snapshotOfStress(x, fs)
        for (rate in intArrayOf(44_100, 48_000, 96_000, 192_000, 705_600)) for (frame in longArrayOf(0L, 1L, 1_234_567L, Long.MAX_VALUE)) run {
            val p = place(snap, rate, frame)
            assertNotNull("rate $rate frame $frame: a build", p.build)
            assertNotNull("rate $rate frame $frame: a level", p.level)
            assertTrue(buildChain(p.build, fs, x, 0).third.temperedActive)
        }
        // the placement gives nothing for a snapshot that never wanted the stage, and says nothing about a seek there either
        val none = place(HereticalTemperedSnapshot(tempered = false, measured = null, resolveAt = { null }), 48_000, 5L)
        assertNull(none.build); assertNull(none.level)
    }

    /**
     * TA1 (PIN, source text: `create` cannot run to a decoded chunk on the JVM): the PCM arm hands the placement the frame the seek REQUESTED, the same frame it passed to `resolvedSource.seekTo`, on
     *   every decoder: `seekRequestedFrame = srcSeek` follows `resolvedSource.seekTo(srcSeek)` with nothing between them, and nowhere in the factory is a landing, a decoder label or MediaCodec
     *   consulted for the stage's placement (the placement call's arguments are `requestedFrame = seekRequestedFrame` and no seek flag); the heretical decode sources carry no
     *   landed-frame accessor the factory could read.
     * TA2: as above.
     * TA3: this lane builds a fresh stage per create, so the rule is `requestedFrame == 0L` (frame 0 a cold start). USB differs by design: its stage persists across a live seek, so it passes `fromRest = false`.
     */
    @Test
    fun `source pin - the PCM arm hands over the requested frame and no decoder or landing is consulted`() {
        val src = factorySource
        val seek = src.indexOf("resolvedSource.seekTo(srcSeek)")
        val record = src.indexOf("seekRequestedFrame = srcSeek")
        assertTrue(seek > 0 && record > seek)
        assertEquals("nothing between the seek and the record but the whitespace", "", src.substring(seek + "resolvedSource.seekTo(srcSeek)".length, record).trim())
        val call = src.substringAfter("val temperedPlacement = placeTemperedStage(").substringBefore(")\n")
        assertFalse("no seek flag reaches the placement", Regex("""\bseekRequested\s*=""").containsMatchIn(call))
        assertTrue(call.contains("requestedFrame = seekRequestedFrame"))
        assertTrue(call.contains("deferReset = deferOutputChain"))
        val body = src.substringAfter("private fun placeTemperedStage(").substringBefore("\n    }\n")
        for (word in listOf("landed", "landing", "MediaCodec", "decoderLabel", "FFmpeg", "Flac", "position")) assertFalse("the placement never reads '$word'", body.contains(word, ignoreCase = true))
        assertTrue(body.contains("fromRest = requestedFrame == 0L, trackFrame = requestedFrame"))
        for (rel in listOf("heretical/decode/FfmpegPcmSource.kt", "heretical/decode/FlacPcmSource.kt")) {
            val d = source("src/main/java/com/voxmachinaaudio/player/$rel")
            assertFalse("$rel offers no landed-frame accessor", Regex("""(?i)(landed|landing|actualSeek|seekLanded)""").containsMatchIn(d))
        }
    }

    // ------------------------------------------------------------------------------------------------------------------------------ item 3: DSD and Penitent

    /**
     * TA1 (behavioural for the frame arithmetic and the placement; the assignment line is a PIN): the DSD seek resets at `srcSeekDsd`, the frame the DSD source was asked to seek to, in the stage's own
     *   (decimator-rate) frames. For each DSD rate the factory decimates at `selectDsdIntermediateRateHz`, the requested output frame converts with the real `HereticalSeekMath.outputToSource` to `srcSeekDsd`,
     *   and the placement for that frame is `fromRest = false`, `trackFrame = srcSeekDsd` (not the output frame, unless the rates coincide); the stage the chain builder holds is active,
     *   at that intermediate rate. With no seek the placement is from rest at 0.
     *   Pin: `dsdToPcm.seekTo(srcSeekDsd)` is followed by `seekRequestedFrame = srcSeekDsd`, with the same try/catch refusing (not stepping aside) on a failed seek.
     * TA2: a DSD listener's seek keeps BassPrint on, aligned to the frame asked for.
     * TA3: `HereticalSessionFactory.buildAudioSource` DSD arm; `HereticalSeekMath`.
     */
    @Test
    fun `DSD - the seek resets the stage at srcSeekDsd in the decimated frames`() {
        val outputRate = 48_000
        val outputFrame = 3L * 60 * outputRate + 17 // 3:00 and 17 frames
        val x = stress(StageStress.KICKS, 48_000, 0.2, 80.0)
        val snap = snapshotOfStress(x, 48_000)
        var differing = 0
        for (rate in DsdRate.values()) {
            val intermediate = HereticalSessionFactory.selectDsdIntermediateRateHz(rate)
            val srcSeekDsd = HereticalSeekMath.outputToSource(outputFrame, intermediate, outputRate)
            assertTrue("$rate: the conversion is the real one", srcSeekDsd == outputFrame * intermediate / outputRate)
            val p = place(snap, intermediate, requestedFrame = srcSeekDsd)
            assertFalse("$rate: a seek is not from rest", p.build!!.fromRest)
            assertEquals("$rate: the reset frame is srcSeekDsd", srcSeekDsd, p.build!!.trackFrame)
            if (srcSeekDsd != outputFrame) differing++
            assertTrue("$rate: the stage is active at the intermediate rate", HereticalDspChainBuilder.build(
                baseSource = ArraySource(x, 0, intermediate), sourceSampleRateHz = intermediate,
                getEqConfiguration = { null }, getConvolverConfiguration = { null }, getLoadedConvolverIr = { null },
                getCrossfeedConfiguration = { null }, getAuditoryCompConfiguration = { null }, temperedBuild = p.build,
            ).third.temperedActive)
            val rest = place(snap, intermediate, requestedFrame = 0L)
            assertTrue(rest.build!!.fromRest); assertEquals(0L, rest.build!!.trackFrame)
        }
        assertTrue("the table reached rates whose decimated frame differs from the output frame ($differing)", differing > 0)

        val src = factorySource
        val dsdSeek = src.indexOf("dsdToPcm.seekTo(srcSeekDsd)")
        val record = src.indexOf("seekRequestedFrame = srcSeekDsd")
        assertTrue("PIN: the DSD arm records the frame it asked the source to seek to", dsdSeek > 0 && record > dsdSeek)
        val between = src.substring(dsdSeek, record)
        assertTrue("PIN: a failed DSD seek refuses the build, before the record", between.contains("return BuildResult.Failed(RejectionReason.NO_AUDIO_SOURCE)"))
        assertEquals("PIN: one record per arm, PCM and DSD", 2, Regex("""seekRequestedFrame = srcSeek""").findAll(src).count())
    }

    /**
     * TA1 (behavioural model of the factory's formula; the formula's line and its order are PINS): the Penitent deferred reset. The early build places the stage with `deferReset = true`,
     *   `fromRest = true`, `trackFrame = 0`, and the chain builder leaves it UNRESET (inactive in the stage, live in the state: the reset follows the applied seek). The factory then resets it, after
     *   the applied seek, at `penitentSeekFrame` (the frame the deferred seek was applied at; 0 when no seek applies) with `fromRest = (penitentSeekFrame == 0L)`: modelled here with that exact
     *   formula on the built chain's own stage, the output is bit-identical to a reference stage reset at the applied seek frame (and, with no seek applied, from rest).
     *   Pins on the factory text: `var penitentSeekFrame = 0L`; `penitentSeekFrame = srcSeek` only after `seekBase.seekTo(srcSeek)`; the reset line `stage.reset(level.resolution, fromRest = penitentSeekFrame == 0L,
     *   trackFrame = penitentSeekFrame)` after the seek block and before the sink; and a seek that is not applied (`seekableBase` null) leaves the frame 0, which is from rest.
     * TA2: a Penitent listener's seek keeps BassPrint on at the right phase; a seek that could not apply is not pretended.
     * TA3: `HereticalSessionFactory.createForPenitent`.
     */
    @Test
    fun `Penitent - the deferred stage is reset at the applied seek frame and from rest when no seek applies`() {
        val fs = 48_000
        val x = stress(StageStress.KICKS, fs, 4.0, 80.0)
        val snap = snapshotOfStress(x, fs)
        val deferred = place(snap, fs, requestedFrame = 0L, defer = true)
        assertTrue(deferred.build!!.deferReset); assertTrue(deferred.build!!.fromRest); assertEquals(0L, deferred.build!!.trackFrame)

        for (penitentSeekFrame in longArrayOf(0L, 31_337L)) {
            val startFrame = penitentSeekFrame.toInt()
            val chain = buildChain(deferred.build, fs, x, startFrame)
            assertTrue("the deferred stage reads as live in the state", chain.third.temperedActive)
            val stage = chain.first.temperedStage!!
            assertFalse("and is unreset until the factory resets it after the applied seek", stage.isActive)
            // the factory's formula, createForPenitent, after the applied seek:
            stage.reset(deferred.level!!.resolution, fromRest = penitentSeekFrame == 0L, trackFrame = penitentSeekFrame)
            assertTrue(stage.isActive)
            val got = readAll(chain.first, x.size / 2 - startFrame)
            assertTrue(
                "applied seek $penitentSeekFrame: bit-identical to a stage reset at it, fromRest = ${penitentSeekFrame == 0L}",
                bitsEqual(got, reference(deferred.level!!, fs, x, startFrame, fromRest = penitentSeekFrame == 0L, trackFrame = penitentSeekFrame)),
            )
        }

        val src = factorySource
        val init = src.indexOf("var penitentSeekFrame = 0L")
        val seekCall = src.indexOf("seekBase.seekTo(srcSeek)")
        val assign = src.indexOf("penitentSeekFrame = srcSeek")
        val reset = src.indexOf("stage.reset(level.resolution, fromRest = penitentSeekFrame == 0L, trackFrame = penitentSeekFrame)")
        val sink = src.indexOf("val aaudioSink = HereticalAAudioSink(")
        assertTrue("PIN: init, then the applied seek, then its record, then the reset, then the sink", init in 0 until seekCall && seekCall < assign && assign < reset && reset < sink)
        assertEquals("PIN: the frame is recorded in one place only", 1, Regex("""penitentSeekFrame = srcSeek""").findAll(src).count())
        assertTrue("PIN: the applied-seek conversion is the identity at the request's rate", src.substring(init, seekCall).contains("sourceRateHz = tryAAudio.request.sampleRateHz") &&
            src.substring(init, seekCall).contains("outputRateHz = tryAAudio.request.sampleRateHz"))
    }
}
