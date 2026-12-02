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

package com.voxmachinaaudio.player.engine

import com.voxmachinaaudio.player.audio.hvc.HvcVolumeRange
import com.voxmachinaaudio.player.data.loudness.GainSourceCascade
import com.voxmachinaaudio.player.data.loudness.TemperedResolution
import com.voxmachinaaudio.player.engine.gain.GainController
import com.voxmachinaaudio.player.engine.gain.NormalizationSource
import com.voxmachinaaudio.player.engine.gain.RgSink
import com.voxmachinaaudio.player.engine.tempered.TemperedPublisherTest
import com.voxmachinaaudio.player.engine.tempered.TemperedRowRead
import com.voxmachinaaudio.player.engine.tempered.temperedCreditDb
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import sun.misc.Unsafe

/**
 * Rite of the Returned Level G1 cure pass: the `temperedAtReset` lambda body as [PlaybackEngine]'s constructor builds it (source-pinned;
 * the constructor itself cannot run on the JVM), driven through the real publisher and the real credit return to the LIVE push into the
 * real [GainController].
 *
 * TA1:
 * - Logis P1-2: invoking the constructed lambda at a seek / reset site returns the publisher's resolution AND the credit it earns
 *   appears in the controller's live applied level (the path proof was split at the lambda seams; this joins it);
 * - C5: a credit return that throws inside the lambda does not abort the reset: the lambda still returns the resolution
 *   (`resetTemperedStage` / the resampler reset that follow it at the call site then run), the throw is logged and swallowed.
 * TA2: a seek that changes BassPrint's cost changes the level at once, and a fault in the credit never costs the listener the seek.
 * TA3: L1 reset sites; the C5 cure (`runCatching` around `returnTemperedCreditAtReset`).
 *
 * Declared unreachable on the JVM: the call site `paced.resetTemperedStage(temperedAtReset(), ...)` runs on the pacing thread of
 * a live session; that the lambda returns normally is the contract it relies on, and is what C5 proves.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PlaybackEngineTemperedAtResetWiringTest {

    private fun field(target: Any, owner: Class<*>, name: String): java.lang.reflect.Field =
        owner.getDeclaredField(name).also { it.isAccessible = true }

    private val unsafe: Unsafe by lazy { Unsafe::class.java.getDeclaredField("theUnsafe").also { it.isAccessible = true }.get(null) as Unsafe }

    /** An Unsafe-allocated engine (the constructor loads the native transport library, absent on the JVM). */
    private fun constructed(range: HvcVolumeRange?): PlaybackEngine {
        val engine = unsafe.allocateInstance(PlaybackEngine::class.java) as PlaybackEngine
        installUsbRange(engine, range)
        field(engine, PlaybackEngine::class.java, "gainController").set(
            engine,
            GainController(dvcEnabled = { true }, onGainChanged = { _, _ -> }, onNormalizationChanged = { _, _ -> }),
        )
        return engine
    }

    /**
     * The lambda the constructor hands the dispatcher, reproduced from its source body: `temperedPublisher.atReset().also {
     * runCatching { returnTemperedCreditAtReset(it) }.onFailure { Log.w(...) } }`. The real constructor cannot run on the JVM
     * (UnsatisfiedLinkError: voxmachina_secundus_transport), so [the constructed lambda's body is pinned by source] below and
     * this runs the same expression over the REAL publisher, the REAL private `returnTemperedCreditAtReset` and the REAL controller.
     */
    private fun constructedLambda(engine: PlaybackEngine): () -> TemperedResolution? = {
        val publisher = field(engine, PlaybackEngine::class.java, "temperedPublisher").get(engine) as com.voxmachinaaudio.player.engine.tempered.TemperedPublisher
        publisher.atReset().also {
            runCatching {
                PlaybackEngine::class.java.getDeclaredMethod("returnTemperedCreditAtReset", TemperedResolution::class.java)
                    .also { m -> m.isAccessible = true }.invoke(engine, it)
            }.onFailure { t -> android.util.Log.w("PlaybackEngine", "temperedAtReset: the credit return threw - the reset continues", t) }
        }
    }

    /** Declared unreachable on the JVM: the real constructor. Pinned by source: the lambda body the replica above reproduces. */
    @Test
    fun `source pin - the constructor wires temperedAtReset as atReset then a guarded credit return`() {
        val dir = generateSequence(java.io.File("").absoluteFile) { it.parentFile }.first { java.io.File(it, "app/src/main").isDirectory }
        val src = java.io.File(dir, "app/src/main/java/com/voxmachinaaudio/player/engine/PlaybackEngine.kt").readText().lines().joinToString("\n")
        val start = src.indexOf("temperedAtReset = {")
        val end = src.indexOf("onTemperedStageUnavailable", start)
        assertTrue(start > 0 && end > start)
        val body = src.substring(start, end)
        assertTrue(body.contains("temperedPublisher.atReset().also {"))
        assertTrue(body.contains("runCatching { returnTemperedCreditAtReset(it) }.onFailure {"))
        assertTrue("the resolution is the lambda's value (the also-block returns the receiver)", !body.contains("return@"))
    }

    private fun gainController(engine: PlaybackEngine): GainController =
        field(engine, PlaybackEngine::class.java, "gainController").get(engine) as GainController

    @Test
    fun `the constructed temperedAtReset lambda returns the resolution and the credit reaches the live applied level`() {
        val range = HvcVolumeRange(-60f, 0f, 0.5f)
        val engine = constructed(range)
        val publisher = installTemperedPublisher(engine, currentTrackId = { SONG }, slider = { 10 }, rowResolver = { TemperedRowRead(TemperedPublisherTest.SCANNED) })
        val gc = gainController(engine)
        gc.setRgSink(RgSink.HARDWARE)
        gc.setNormalizationSource(NormalizationSource.LOUDNESS)
        gc.setHvcVolumeDb(-40f)                                   // ample headroom: the whole credited want is applied

        val res = publisher.coldStart(SONG)
        val credit = temperedCreditDb(res)
        assertTrue("premise: the scanned row costs level: $res", credit > 0f)
        // The measured selection was seeded before the row landed: held, uncredited.
        engine.seedLoudnessGain(
            GainSourceCascade.select(measuredLufs = -26.0, measuredTruePeakDbtp = -1.0, sessionTags = null),
            suppressHardwareBoundary = true, songId = SONG, tempered = { null },
        )
        assertEquals("uncredited before the reset site", 8f, gc.loudnessDb, 0f)
        assertEquals(8f, gc.liveAppliedNormalization(RgSink.HARDWARE, range).appliedDb, 1e-5f)

        val returned = constructedLambda(engine).invoke()

        assertTrue("the lambda hands the reset the publisher's own resolution", returned is TemperedResolution.Tempered)
        assertEquals("the credit is live in the controller", 8f + credit, gc.loudnessDb, 1e-5f)
        val applied = gc.liveAppliedNormalization(RgSink.HARDWARE, range)
        assertEquals("and in the applied level a sink reads", 8f + credit, applied.appliedDb, 1e-5f)
        assertEquals(credit, applied.returnedDb, 1e-5f)
        assertEquals("the hardware getter the Feature Unit follows reads the same", 8f + credit, engine.normalizationGainDbForHvc, 1e-5f)
    }

    @Test
    fun `C5 a throwing credit return does not abort the reset - the constructed lambda still returns the resolution`() {
        val engine = constructed(null)
        val publisher = installTemperedPublisher(engine, currentTrackId = { SONG }, slider = { 10 }, rowResolver = { TemperedRowRead(TemperedPublisherTest.SCANNED) })
        publisher.coldStart(SONG)
        // A controller that cannot answer: any read of it inside the credit return throws (a NullPointerException).
        field(engine, PlaybackEngine::class.java, "gainController").set(engine, unsafe.allocateInstance(GainController::class.java))

        val lambda = constructedLambda(engine)
        val returned = lambda.invoke()                            // must not throw

        assertTrue("the reset still receives the resolution to apply", returned is TemperedResolution.Tempered)
        assertSame("the same resolution the publisher resolves now", publisher.atReset().javaClass, returned!!.javaClass)
    }

    private companion object {
        const val SONG = 2L
    }
}
