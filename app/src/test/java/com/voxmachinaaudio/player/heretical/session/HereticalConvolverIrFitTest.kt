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

import com.voxmachinaaudio.player.heretical.dsp.ConvolverConfiguration
import com.voxmachinaaudio.player.heretical.dsp.ConvolverIr
import com.voxmachinaaudio.player.heretical.dsp.IrResampleDispatcher
import com.voxmachinaaudio.player.heretical.source.PcmFloatSource
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs
import kotlin.math.log10

/**
 * Rite of the Weighed Kernel G2 (the matched room, heretical path): the pure function
 * [fitConvolverIrToRate] and the builder wiring that consumes it. WK-I3 (the heretical convolver is built only
 * with an IR whose finalRateHz is the rate it runs at) and WK-I4 (the re-fit writes nothing outside its own build).
 *
 * The function is exercised on the JVM with a recording fake [IrResampleDispatcher], so no native library is
 * loaded. The builder itself cannot run on the JVM with the convolver on (the heretical NativeConvolverBridge
 * throws an Error off-device), so its wiring is pinned structurally in the second half of this file. These tests
 * prove the wiring and the arithmetic of the fit, not the level or the rate a listener hears; the device witness
 * proves those.
 */
class HereticalConvolverIrFitTest {

    /** Records every call and returns a configured array (or null). */
    private class RecordingDispatcher(private val output: FloatArray?) : IrResampleDispatcher {
        var calls = 0
        var lastSamples: FloatArray? = null
        var lastChannels = -1
        var lastSourceRate = -1
        var lastTargetRate = -1

        override fun resample(samples: FloatArray, channels: Int, sourceRate: Int, targetRate: Int): FloatArray? {
            calls++
            lastSamples = samples
            lastChannels = channels
            lastSourceRate = sourceRate
            lastTargetRate = targetRate
            return output
        }
    }

    /** Counts how many times the factory lambda is invoked, then hands out [dispatcher]. */
    private class CountingFactory(private val dispatcher: IrResampleDispatcher) {
        var constructed = 0
        val lambda: () -> IrResampleDispatcher = { constructed++; dispatcher }
    }

    /**
     * A valid heretical IR stored at [finalRateHz] from a file at [originalRateHz]. Samples and rawSamples are
     * distinct arrays with distinct content so a read of the wrong one is visible.
     */
    private fun makeIr(
        channels: Int = 2,
        originalRateHz: Int = 44_100,
        finalRateHz: Int = 44_100,
        rawFrames: Int = 8,
    ): ConvolverIr {
        val raw = FloatArray(rawFrames * channels) { (it + 1) * 0.01f }
        val samples = FloatArray(rawFrames * channels) { -(it + 1) * 0.02f }
        return ConvolverIr(
            samples = samples,
            taps = rawFrames,
            channels = channels,
            originalRateHz = originalRateHz,
            finalRateHz = finalRateHz,
            peakGainDb = 20f * log10(samples.maxOf { abs(it) }),
            displayName = "room",
            sourceUri = "content://test/room.wav",
            rawSamples = raw,
            spectrumDb = FloatArray(4) { -60f },
        )
    }

    // TA1: Builds a stereo IR stored at 44100 Hz from a 44100 Hz file, asks fitConvolverIrToRate for 48000 Hz with a recording
    //   fake dispatcher that returns a 10-frame stereo array whose largest magnitude is 0.5. Asserts the dispatcher was handed the
    //   IR's rawSamples (same reference), 2 channels, 44100 -> 48000, once; the factory lambda ran once; and the result has
    //   finalRateHz 48000, taps == 10 == frames, samples equal to the dispatcher's output, peakGainDb recomputed from those
    //   samples (20*log10(0.5)), spectrumDb null, and rawSamples the SAME reference as the source IR's.
    // TA2: A listener whose convolver room was fitted to another session rate hears it at the rate the track actually plays at:
    //   the room is not stretched or squeezed in time and pitch, and the Peak row reads the level of the kernel in use.
    // TA3: WK-I3 (the convolver is built only with an IR whose finalRateHz equals the rate it runs at); campaign section 3A, the
    //   cure's mismatch clause; P3 (re-resampling starts from rawSamples at originalRateHz, so the scale can never apply twice).
    @Test
    fun a_mismatched_ir_is_resampled_from_rawSamples_at_originalRate_to_the_target_rate() {
        val out = FloatArray(10 * 2) { if (it == 7) -0.5f else 0.1f }
        val fake = RecordingDispatcher(out)
        val factory = CountingFactory(fake)
        val ir = makeIr(channels = 2, originalRateHz = 44_100, finalRateHz = 44_100)

        val fitted = fitConvolverIrToRate(ir, 48_000, factory.lambda)

        assertNotNull(fitted)
        fitted!!
        assertEquals("one resample", 1, fake.calls)
        assertEquals("one factory call", 1, factory.constructed)
        assertSame("resampled from rawSamples, never samples", ir.rawSamples, fake.lastSamples)
        assertEquals(2, fake.lastChannels)
        assertEquals("from the file's own rate", 44_100, fake.lastSourceRate)
        assertEquals(48_000, fake.lastTargetRate)
        assertEquals(48_000, fitted.finalRateHz)
        assertEquals(44_100, fitted.originalRateHz)
        assertEquals(10, fitted.taps)
        assertEquals(fitted.samples.size / fitted.channels, fitted.taps)
        assertArrayEquals(out, fitted.samples, 0f)
        assertEquals(20f * log10(0.5f), fitted.peakGainDb, 1e-4f)
        assertNull("the spectrum cache is dropped", fitted.spectrumDb)
        assertSame("rawSamples ride by reference", ir.rawSamples, fitted.rawSamples)
        assertEquals(ir.displayName, fitted.displayName)
        assertEquals(ir.sourceUri, fitted.sourceUri)
        assertEquals(ir.channels, fitted.channels)
    }

    // TA1: Asks fitConvolverIrToRate for the rate the IR is already stored at (44100 -> 44100) with a recording fake and a
    //   counting factory lambda. Asserts the result is the SAME instance as the argument, the dispatcher was never called, and the
    //   factory lambda was never invoked (so the lazy native-loading dispatcher is never built on the matched path).
    // TA2: A listener whose IR already matches the track's rate hears exactly the room they had, with no re-fit cost on the
    //   track start and nothing changed in a matched session.
    // TA3: WK-I4 (the matched-IR path stays byte-identical to HEAD); campaign section 3A, "returns ir itself when finalRateHz == rateHz,
    //   and constructs no dispatcher in that case".
    @Test
    fun a_matched_ir_returns_the_same_instance_and_never_invokes_the_factory() {
        val fake = RecordingDispatcher(FloatArray(4) { 0.3f })
        val factory = CountingFactory(fake)
        val ir = makeIr(originalRateHz = 96_000, finalRateHz = 44_100)

        val fitted = fitConvolverIrToRate(ir, 44_100, factory.lambda)

        assertSame(ir, fitted)
        assertEquals("the factory is never invoked", 0, factory.constructed)
        assertEquals("the dispatcher is never called", 0, fake.calls)
    }

    // TA1: Drives fitConvolverIrToRate on a mismatched IR with a fake dispatcher that returns null, and then with one that returns
    //   an empty array. Asserts the result is null in both cases and the dispatcher was asked exactly once each time.
    // TA2: When the resampler refuses a room, the track plays with no convolver at all rather than with a wrong-rate room or a
    //   crash at the start of the track.
    // TA3: Campaign section 3A, "returns null if the resample is null or yields zero frames"; P8 (a null re-fit is reachable and
    //   its state is the ruled residue F-WK3).
    @Test
    fun a_null_resample_and_a_zero_length_resample_both_return_null() {
        val nullFake = RecordingDispatcher(null)
        val nullFactory = CountingFactory(nullFake)
        assertNull(fitConvolverIrToRate(makeIr(), 48_000, nullFactory.lambda))
        assertEquals(1, nullFake.calls)
        assertEquals(1, nullFactory.constructed)

        val emptyFake = RecordingDispatcher(FloatArray(0))
        val emptyFactory = CountingFactory(emptyFake)
        assertNull(fitConvolverIrToRate(makeIr(), 48_000, emptyFactory.lambda))
        assertEquals(1, emptyFake.calls)
        assertEquals(1, emptyFactory.constructed)
    }

    // TA1: Fits a mismatched stereo IR with a fake that returns a DIFFERENT array, and captures the source IR's samples and
    //   rawSamples references and a content snapshot of each beforehand. Asserts afterwards that the IR still holds the same two
    //   references, that their contents equal the snapshots, that the spectrumDb is still present, and that the result's samples
    //   are not either source array.
    // TA2: Re-fitting the room for one track never alters the room the listener loaded: the next track, the engine's own session
    //   and the IR picker still see the original taps, so a later re-fit starts from the file's own samples every time.
    // TA3: WK-I4 (the heretical re-fit writes nothing outside its own build: rawSamples and the engine's IR stay byte-identical);
    //   P3 (the scale can never apply twice, because rawSamples are never written).
    @Test
    fun the_source_ir_is_never_mutated_by_reference_or_by_content() {
        val ir = makeIr()
        val samplesRef = ir.samples
        val rawRef = ir.rawSamples
        val spectrumRef = ir.spectrumDb
        val samplesBefore = samplesRef.copyOf()
        val rawBefore = rawRef.copyOf()
        val spectrumBefore = spectrumRef!!.copyOf()
        val fake = RecordingDispatcher(FloatArray(12 * 2) { 0.25f })

        val fitted = fitConvolverIrToRate(ir, 48_000, CountingFactory(fake).lambda)

        assertNotNull(fitted)
        assertSame(samplesRef, ir.samples)
        assertSame(rawRef, ir.rawSamples)
        assertSame(spectrumRef, ir.spectrumDb)
        assertArrayEquals(samplesBefore, ir.samples, 0f)
        assertArrayEquals(rawBefore, ir.rawSamples, 0f)
        assertArrayEquals(spectrumBefore, ir.spectrumDb, 0f)
        assertEquals(44_100, ir.finalRateHz)
        assertNotSame(fitted, ir)
        assertNotSame(samplesRef, fitted!!.samples)
        assertNotSame(rawRef, fitted.samples)
    }

    // TA1: Fits a mismatched stereo IR to 48 kHz (ceiling 131,072) with a fake that returns 131,072 + 500 frames whose values vary by index. Asserts the result
    //   has exactly 131,072 taps, samples.size == 131,072 * 2, and the samples are the LEADING 131,072 frames of the output
    //   (the prefix, not the tail), and that peakGainDb is taken over the capped samples.
    // TA2: A very long room is trimmed at the convolver's own length limit, keeping the start of the room (the direct sound
    //   and early reflections) and never refusing the IR or building a convolver the native side would reject.
    // TA3: Campaign section 3A, "caps at the room's ceiling(rate)" (Anchored Ceiling G1); ConvolverIr's own range require (taps in 1..ceiling(finalRateHz)), which would
    //   otherwise throw inside the builder's try and drop the convolver.
    @Test
    fun an_overlong_resample_is_capped_at_the_ceiling_frames() {
        val frames = 131_072 + 500
        val out = FloatArray(frames * 2) { (it % 7) * 0.1f }
        // The values after the cap are loud, so a peak taken over the uncapped output would differ.
        for (i in 131_072 * 2 until out.size) out[i] = 5f
        val fake = RecordingDispatcher(out)

        val fitted = fitConvolverIrToRate(makeIr(), 48_000, CountingFactory(fake).lambda)

        assertNotNull(fitted)
        fitted!!
        assertEquals(131_072, fitted.taps)
        assertEquals(131_072 * 2, fitted.samples.size)
        assertArrayEquals(out.copyOf(131_072 * 2), fitted.samples, 0f)
        assertEquals(20f * log10(0.6f), fitted.peakGainDb, 1e-3f)
        assertEquals(48_000, fitted.finalRateHz)
    }

    // ══ A convolver the builder cannot build is a warning, never silence ═══════════════════════════

    private class EmptySource(override val sampleRateHz: Int) : PcmFloatSource {
        override val channelCount: Int = 2
        override val sourceBitDepth: Int = 24
        override val isExhausted: Boolean = true
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int = 0
        override fun close() {}
    }

    private fun buildWithConvolver(ir: ConvolverIr, fs: Int, dispatcher: IrResampleDispatcher) = HereticalDspChainBuilder.build(
        baseSource = EmptySource(fs), sourceSampleRateHz = fs,
        getEqConfiguration = { null },
        getConvolverConfiguration = { ConvolverConfiguration(enabled = true, activeIrUri = "content://test/room.wav", activeIrDisplayName = "room") },
        getLoadedConvolverIr = { ir },
        getCrossfeedConfiguration = { null }, getAuditoryCompConfiguration = { null },
        irResampleDispatcher = { dispatcher },
    )

    // TA1: Builds a chain with the convolver ON over an IR already at the source rate, so the processor is constructed; off-device the native bridge throws an Error (not an Exception) from the ConvolverProcessor
    //   constructor. Asserts build() returns and dspWarnings carries one "ConvolverProcessor construction failed at 44100Hz: <Type>: <message>" entry (the EQ branch's shape).
    // TA2: A listener whose room could not be built is told so, and the session plays on without it instead of losing the track to a thrown Error.
    // TA3: Rite of the Anchored Ceiling G1 cure (debugger P1): the convolver catch is Throwable and warns exactly as the EQ branch does.
    @Test
    fun a_convolver_construction_that_throws_warns_and_the_chain_still_builds() {
        val ir = makeIr(originalRateHz = 44_100, finalRateHz = 44_100)
        val (_, warnings, _) = buildWithConvolver(ir, 44_100, RecordingDispatcher(null))
        assertEquals(warnings.toString(), 1, warnings.size)
        assertTrue(warnings[0], warnings[0].startsWith("ConvolverProcessor construction failed at 44100Hz: "))
    }

    // TA1: Builds with the convolver ON over an IR stored at another rate and a dispatcher that refuses (null). Asserts exactly one "ConvolverProcessor IR could not be fitted to 48000Hz" warning.
    // TA2: A listener whose room the resampler refused is told the room is gone, not left to wonder why it is silent.
    // TA3: Rite of the Anchored Ceiling G1 cure (debugger P1): the null re-fit path was a log line only.
    @Test
    fun a_null_refit_warns() {
        val ir = makeIr(originalRateHz = 44_100, finalRateHz = 44_100)
        val (_, warnings, _) = buildWithConvolver(ir, 48_000, RecordingDispatcher(null))
        assertEquals(warnings.toString(), listOf("ConvolverProcessor IR could not be fitted to 48000Hz"), warnings)
    }

    // ══ Structural pin: the builder consumes the fitted IR

    // TA1: Reads HereticalDspChainBuilder.kt with comments stripped. Within the convolver block (from the getConvolverConfiguration()
    //   call to the getCrossfeedConfiguration() call) and inside its try, asserts that fitConvolverIrToRate is called with
    //   sourceSampleRateHz, that its result is bound to a name, that ConvolverProcessor( follows it and receives `ir = <that name>`,
    //   and that the raw IR (the name bound from getLoadedConvolverIr()) is never passed to ConvolverProcessor. Asserts too that
    //   build() declares the defaulted irResampleDispatcher lambda parameter.
    // TA2: When the track's rate differs from the rate the listener's room was stored at, the heretical session plays the room
    //   re-fitted to the track's rate and not the engine's stale one (a room at the wrong rate sounds scaled in time and pitch).
    //   The builder cannot run on the JVM with the convolver on, so this pin is the standing guard that the wiring stays in place.
    // TA3: WK-I3 (the heretical convolver is constructed only with an IR whose finalRateHz equals the rate it runs at); campaign
    //   section 3A, "the builder calls the function and constructs the processor with its result"; the source-grep witness
    //   precedent (SingularSentinelWiringSourceGrepTest).
    @Test
    fun builder_constructs_the_convolver_with_the_fitted_ir_at_the_source_rate() {
        val src = stripC(readSource("src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalDspChainBuilder.kt"))

        assertTrue(
            "build() MUST declare the lazy irResampleDispatcher: () -> IrResampleDispatcher parameter with a default " +
                "(the native init loads the library, so the dispatcher is never built eagerly).",
            Regex("""irResampleDispatcher\s*:\s*\(\)\s*->\s*IrResampleDispatcher\s*=""").containsMatchIn(src),
        )

        val start = src.indexOf("getConvolverConfiguration()")
        val end = src.indexOf("getCrossfeedConfiguration()")
        assertTrue("convolver block markers found", start >= 0 && end > start)
        val block = src.substring(start, end)

        val rawName = Regex("""\b(\w+)\s*(?::[^=\n]+)?=\s*getLoadedConvolverIr\(\)""").find(block)?.groupValues?.get(1)
        assertNotNull("the raw engine IR is bound from getLoadedConvolverIr() in the convolver block", rawName)

        val fitCall = Regex("""\b(\w+)\s*(?::[^=\n]+)?=\s*fitConvolverIrToRate\(""").find(block)
        assertNotNull("the convolver block MUST bind the result of fitConvolverIrToRate(...)", fitCall)
        val fittedName = fitCall!!.groupValues[1]
        assertFalse("the fitted IR is a different binding from the raw engine IR ($rawName)", fittedName == rawName)

        val fitArgs = balanced(block, fitCall.range.last)
        assertTrue(
            "fitConvolverIrToRate MUST be called with sourceSampleRateHz (the rate the convolver runs at); got: $fitArgs",
            Regex("""\bsourceSampleRateHz\b""").containsMatchIn(fitArgs),
        )
        assertTrue(
            "fitConvolverIrToRate MUST be handed the builder's irResampleDispatcher lambda; got: $fitArgs",
            Regex("""\birResampleDispatcher\b""").containsMatchIn(fitArgs),
        )

        val procIdx = block.indexOf("ConvolverProcessor(")
        assertTrue("ConvolverProcessor( is constructed in the convolver block", procIdx >= 0)
        assertTrue("the fit call must PRECEDE the ConvolverProcessor construction", fitCall.range.first < procIdx)
        val tryIdx = block.indexOf("try")
        assertTrue("the fit and the construction sit inside the existing try", tryIdx in 0 until fitCall.range.first)
        val catchIdx = block.indexOf("catch", procIdx)
        assertTrue("the try's catch follows the construction", catchIdx > procIdx)

        val procArgs = balanced(block, procIdx + "ConvolverProcessor".length)
        assertTrue(
            "ConvolverProcessor MUST receive `ir = $fittedName`; got: $procArgs",
            Regex("""\bir\s*=\s*$fittedName\b""").containsMatchIn(procArgs),
        )
        assertTrue(
            "ConvolverProcessor MUST be built at sourceSampleRateHz; got: $procArgs",
            Regex("""sampleRateHz\s*=\s*sourceSampleRateHz\b""").containsMatchIn(procArgs),
        )
        // Negative: the raw engine IR (a kernel fitted to another rate) never reaches the processor.
        assertFalse(
            "ConvolverProcessor MUST NOT receive the raw engine IR `$rawName`; got: $procArgs",
            Regex("""\b$rawName\b""").containsMatchIn(procArgs),
        )
        assertFalse(
            "ConvolverProcessor MUST NOT call getLoadedConvolverIr() inline; got: $procArgs",
            procArgs.contains("getLoadedConvolverIr"),
        )
    }

    // ── helpers ──────────────────────────────────────────────────────────────────────────────────

    /** The text between the `(` at or after [from] and its matching `)`, inclusive of nested parentheses. */
    private fun balanced(s: String, from: Int): String {
        val open = s.indexOf('(', from)
        if (open < 0) return ""
        var depth = 0
        var i = open
        while (i < s.length) {
            when (s[i]) {
                '(' -> depth++
                ')' -> { depth--; if (depth == 0) return s.substring(open + 1, i) }
            }
            i++
        }
        return s.substring(open + 1)
    }

    private fun stripC(src: String): String {
        val noBlock = src.replace(Regex("""/\*[\s\S]*?\*/"""), " ")
        return noBlock.lineSequence().joinToString("\n") { line ->
            val i = line.indexOf("//")
            if (i >= 0) line.substring(0, i) else line
        }
    }

    private fun readSource(rel: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (f in listOf(File(dir, "app/$rel"), File(dir, rel))) if (f.exists()) return f.readText()
            dir = dir.parentFile
        }
        throw IllegalStateException("source not found: $rel")
    }
}
