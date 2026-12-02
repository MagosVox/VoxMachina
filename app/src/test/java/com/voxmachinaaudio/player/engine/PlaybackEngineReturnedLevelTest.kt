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
import com.voxmachinaaudio.player.engine.gain.DrainSwapLoudnessPendingCache
import com.voxmachinaaudio.player.engine.gain.GainController
import com.voxmachinaaudio.player.engine.gain.NO_CEILING_DB
import com.voxmachinaaudio.player.engine.gain.NormalizationSource
import com.voxmachinaaudio.player.engine.gain.NormalizationWrite
import com.voxmachinaaudio.player.engine.gain.RgSink
import com.voxmachinaaudio.player.engine.queue.PlaybackQueueCoordinator
import com.voxmachinaaudio.player.engine.queue.QueueEventBridge
import com.voxmachinaaudio.player.engine.queue.QueueManager
import com.voxmachinaaudio.player.engine.tempered.TemperedPublisher
import com.voxmachinaaudio.player.engine.tempered.TemperedPublisherTest
import com.voxmachinaaudio.player.engine.tempered.TemperedRowRead
import com.voxmachinaaudio.player.engine.tempered.temperedCreditDb
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import sun.misc.Unsafe
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.pow

/**
 * Rite of the Returned Level G1, the engine's seams (L1, L2, I2, I6, the Woven Passage), on the REAL [PlaybackEngine] methods
 * over an Unsafe-allocated engine, a REAL [GainController] and a REAL [TemperedPublisher]. No DAO: the selection resolver is
 * injected, and the publisher's rows are the publisher suite's own scanned row.
 *
 * TA1:
 * - the credit applies to a Measured selection of the loudness source only (a SafeDuck, a tag-bootstrap selection and a
 *   non-LOUDNESS source carry credit 0);
 * - the drain-swap apply takes the resolution its placement returned, null when the join failed;
 * - the async backstop reads the publisher's carried pair only for its own song (a stale seed never credits a later track);
 * - a seek / Apply Now / withdrawn-stage reset re-credits the held track LIVE with no DAO read, on LOUDNESS only, and the
 *   HARDWARE late-correction fires on a change and not otherwise;
 * - the Woven Passage's level is the APPLIED level on both sinks, and the hardware getter is bounded by the unit.
 * TA2: a track plays at the level its own BassPrint resolution earned, a skipped or stacked track never inherits another's, and
 *   a seek that changes BassPrint's cost changes the level at once.
 * TA3: L1, L2, I2, I6; Woven Passage (passageLevelLinear).
 *
 * Rite of the Heard Level: the G1 `chain` tests that stood here were moved by its G2 to `HeardLevelWindowTest`, whose rig
 * wires the controller's pending window to the bridge's own ledger (this rig's controller has no window, so the heard read
 * would equal the live one everywhere and could prove nothing about a window).
 *
 * Declared unreachable on the JVM: the native factor's byte-exact join at the staged threshold (the FIFO is C++); the T14 cut's
 * third argument is pinned by source in [PlaybackEngineTrueBoundaryStagingTest], the join's is proved through the real bridge in
 * `CodaSeekProductionPathRigTest`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PlaybackEngineReturnedLevelTest {

    private val unsafe: Unsafe by lazy {
        Unsafe::class.java.getDeclaredField("theUnsafe").also { it.isAccessible = true }.get(null) as Unsafe
    }

    private fun setField(target: Any, name: String, value: Any?) {
        PlaybackEngine::class.java.getDeclaredField(name).also { it.isAccessible = true }.set(target, value)
    }

    private fun lin(db: Double): Float = 10.0.pow(db / 20.0).toFloat()

    private data class Push(val linear: Float, val write: NormalizationWrite, val ceiling: Float = NO_CEILING_DB)

    private inner class Rig(
        val engine: PlaybackEngine,
        val gc: GainController,
        val publisher: TemperedPublisher,
        val pushes: MutableList<Push>,
        val resolverCalls: AtomicInteger,
        val currentTrack: () -> Long,
        val setCurrent: (Long) -> Unit,
        val bridge: QueueEventBridge,
        val coordinator: PlaybackQueueCoordinator,
    )

    private val rows = mutableMapOf<Long, TemperedRowRead?>(
        B to TemperedRowRead(TemperedPublisherTest.SCANNED),
        C to TemperedRowRead(TemperedPublisherTest.SCANNED),
    )

    /** An engine with the loudness source, a measured resolver (+8 dB want, ceiling +1 dB), a real publisher and the DAC [range]. */
    private fun rig(
        sink: RgSink = RgSink.DIGITAL,
        source: NormalizationSource = NormalizationSource.LOUDNESS,
        range: HvcVolumeRange? = null,
        currentTrackId: Long = B,
    ): Rig {
        val engine = unsafe.allocateInstance(PlaybackEngine::class.java) as PlaybackEngine
        installUsbRange(engine, range)
        var current = currentTrackId
        val publisher = installTemperedPublisher(engine, currentTrackId = { current }, slider = { 10 }, rowResolver = { id -> rows[id] })
        val pushes = Collections.synchronizedList(mutableListOf<Push>())
        var armed = false
        val gc = GainController(
            dvcEnabled = { true },
            onGainChanged = { _, _ -> },
            onNormalizationChanged = { l, w -> if (armed) pushes.add(Push(l.factor, w, l.ceiling)) },
        )
        gc.setRgSink(sink)
        gc.setNormalizationSource(source)
        armed = true
        setField(engine, "gainController", gc)
        setField(engine, "appContext", RuntimeEnvironment.getApplication())
        setField(engine, "scope", CoroutineScope(SupervisorJob() + Dispatchers.Default))
        setField(engine, "cachedReplayGainTags", null)
        setField(engine, "drainSwapLoudnessCache", DrainSwapLoudnessPendingCache())
        val resolverCalls = AtomicInteger(0)
        val resolver: suspend (Long, com.voxmachinaaudio.player.audio.diagnostics.ReplayGainTags?) -> GainSourceCascade.Selection? =
            { _, _ ->
                resolverCalls.incrementAndGet()
                measured()
            }
        setField(engine, "loudnessSelectionResolver", resolver)
        val bridge = unsafe.allocateInstance(QueueEventBridge::class.java) as QueueEventBridge
        fun bset(n: String, v: Any?) = QueueEventBridge::class.java.getDeclaredField(n).also { it.isAccessible = true }.set(bridge, v)
        val coordinator = PlaybackQueueCoordinator(QueueManager(tracks = emptyList()))
        bset("queueCoordinator", coordinator)
        val qm = QueueManager(tracks = listOf(OneFilePlaybackRequest(id = currentTrackId, uriString = "content://stub/$currentTrackId", displayName = "T")))
        bset("queueManager", qm)
        bset("queueLock", Any())
        bset("passagePublishLock", Any())
        setField(engine, "queueEventBridge", bridge)
        return Rig(engine, gc, publisher, pushes, resolverCalls, { current }, { id ->
            current = id
            val q = QueueManager(tracks = listOf(OneFilePlaybackRequest(id = id, uriString = "content://stub/$id", displayName = "T")))
            bset("queueManager", q)
        }, bridge, coordinator)
    }

    private fun measured(): GainSourceCascade.Selection =
        GainSourceCascade.select(measuredLufs = -26.0, measuredTruePeakDbtp = -1.0, sessionTags = null)  // want +8, ceiling +1

    private fun seed(r: Rig, selection: GainSourceCascade.Selection, songId: Long, tempered: TemperedResolution?) =
        r.engine.seedLoudnessGain(selection, suppressHardwareBoundary = true, songId = songId, tempered = { tempered })

    private fun creditOf(res: TemperedResolution): Float = temperedCreditDb(res).also { assertTrue("premise: the scanned row costs level: $res", it > 0f) }

    private fun applyDrainSwap(r: Rig, songId: Long, tempered: TemperedResolution?) {
        val m = PlaybackEngine::class.java.getDeclaredMethod(
            "applyDrainSwapLoudnessCorrection", Long::class.java, TemperedResolution::class.java,
        ).also { it.isAccessible = true }
        m.invoke(r.engine, songId, tempered)
    }

    private fun resetSite(r: Rig, resolution: TemperedResolution) {
        val m = PlaybackEngine::class.java.getDeclaredMethod("returnTemperedCreditAtReset", TemperedResolution::class.java)
            .also { it.isAccessible = true }
        m.invoke(r.engine, resolution)
    }

    private fun awaitUntil(cond: () -> Boolean): Boolean {
        val end = System.nanoTime() + 5_000_000_000L
        while (System.nanoTime() < end) { if (cond()) return true; Thread.sleep(5) }
        return cond()
    }

    // ---- L1: only a Measured selection takes the credit ----

    @Test
    fun `a Measured selection takes the returned credit, a SafeDuck and a tag-bootstrap selection take none`() {
        val r = rig()
        val res = r.publisher.coldStart(B)
        val credit = creditOf(res)

        seed(r, measured(), B, res)
        assertEquals("want + credit, sink-neutral", 8f + credit, r.gc.loudnessDb, 1e-5f)

        seed(r, GainSourceCascade.Selection.SafeDuck(), B, res)
        assertEquals("a SafeDuck carries credit 0", GainSourceCascade.SAFE_DUCK_DB, r.gc.loudnessDb, 0f)

        val tags = com.voxmachinaaudio.player.audio.diagnostics.ReplayGainTags(trackGainDb = -4f, albumGainDb = null, trackPeakLinear = 0.9f, albumPeakLinear = null)
        val tag = GainSourceCascade.select(measuredLufs = null, measuredTruePeakDbtp = null, sessionTags = tags)
        assertTrue(tag is GainSourceCascade.Selection.TagBootstrap)
        seed(r, tag, B, res)
        assertEquals("a tag-bootstrap selection carries credit 0", tag.wantDb, r.gc.loudnessDb, 0f)
    }

    @Test
    fun `an identity resolution and a failed join (null) earn no credit`() {
        val r = rig()
        seed(r, measured(), B, TemperedResolution.Identity(com.voxmachinaaudio.player.data.loudness.IdentityReason.NOT_MEASURED))
        assertEquals(8f, r.gc.loudnessDb, 0f)
        seed(r, measured(), B, null)
        assertEquals(8f, r.gc.loudnessDb, 0f)
    }

    // ---- the drain-swap apply (placement's own resolution) ----

    @Test
    fun `the drain-swap apply takes the resolution the placement returned, through the cached Measured selection`() {
        val r = rig()
        val res = r.publisher.coldStart(B)
        val credit = creditOf(res)
        val cache = PlaybackEngine::class.java.getDeclaredField("drainSwapLoudnessCache").also { it.isAccessible = true }.get(r.engine) as DrainSwapLoudnessPendingCache
        cache.insertWithEviction(B, DrainSwapLoudnessPendingCache.PendingEntry(cache.mintToken(), measured()))

        applyDrainSwap(r, B, res)

        assertEquals(8f + credit, r.gc.loudnessDb, 1e-5f)
        assertFalse("the entry is consumed", cache.contains(B))
        assertEquals("no DAO, no publisher re-read: the cache held the selection", 0, r.resolverCalls.get())
    }

    @Test
    fun `the drain-swap apply with a failed join (null resolution) leaves credit 0`() {
        val r = rig()
        val cache = PlaybackEngine::class.java.getDeclaredField("drainSwapLoudnessCache").also { it.isAccessible = true }.get(r.engine) as DrainSwapLoudnessPendingCache
        cache.insertWithEviction(B, DrainSwapLoudnessPendingCache.PendingEntry(cache.mintToken(), measured()))
        r.publisher.coldStart(B)                                // the publisher holds a resolution; the placement's own is null
        applyDrainSwap(r, B, null)
        assertEquals("the carried pair is never consulted by a placement's own seed", 8f, r.gc.loudnessDb, 0f)
    }

    @Test
    fun `the drain-swap apply under a non-LOUDNESS source changes nothing`() {
        val r = rig(source = NormalizationSource.REPLAYGAIN)
        val res = r.publisher.coldStart(B)
        creditOf(res)
        val before = r.gc.loudnessDb
        applyDrainSwap(r, B, res)
        assertEquals(before, r.gc.loudnessDb, 0f)
    }

    @Test
    fun `a cache-miss apply (no measured entry) resolves a SafeDuck and takes no credit even with a resolution in hand`() {
        val r = rig()
        val res = r.publisher.coldStart(B)
        creditOf(res)
        applyDrainSwap(r, B, res)
        assertEquals(GainSourceCascade.SAFE_DUCK_DB, r.gc.loudnessDb, 0f)
    }

    // ---- I2: the async backstop reads the carried pair for its own song only ----

    @Test
    fun `the async reseed credits the current track from the carried pair when it is that track's`() {
        val r = rig(currentTrackId = B)
        val res = r.publisher.coldStart(B)
        val credit = creditOf(res)

        r.engine.reseedLoudnessGainForCurrentTrack()

        assertTrue("the reseed landed", awaitUntil { r.gc.loudnessDb != 0f })
        assertEquals(8f + credit, r.gc.loudnessDb, 1e-5f)
    }

    @Test
    fun `I2 stacked A to B to C - a seed for B that lands after C has joined gets credit 0`() {
        val r = rig(currentTrackId = B)
        r.publisher.coldStart(B)
        r.publisher.coldStart(C)                                // C has joined: the pair now names C (the queue still reads B)

        r.engine.reseedLoudnessGainForCurrentTrack()            // B's late async seed

        assertTrue("the reseed landed", awaitUntil { r.gc.loudnessDb != 0f })
        assertEquals("B never wears C's credit", 8f, r.gc.loudnessDb, 0f)
    }

    // ---- seek / reset re-credit ----

    @Test
    fun `a seek re-credit writes LIVE with no DAO read, on the held track, on LOUDNESS`() {
        val r = rig()
        val res = r.publisher.coldStart(B)
        val credit = creditOf(res)
        seed(r, measured(), B, null)                            // held, uncredited (the cold start's row had not landed)
        r.pushes.clear()
        val calls = r.resolverCalls.get()

        resetSite(r, res)

        assertEquals(8f + credit, r.gc.loudnessDb, 1e-5f)
        assertEquals(1, r.pushes.size)
        assertEquals(NormalizationWrite.LIVE, r.pushes.single().write)
        assertEquals("DIGITAL: the pair carries the credited want, uncapped", lin((8f + credit).toDouble()), r.pushes.single().linear, 1e-4f)
        assertEquals("and the file's ceiling, +1 dB, rides with it", lin(1.0), r.pushes.single().ceiling, 0f)
        assertEquals("the applied scalar (lever 1) is held at the ceiling", lin(1.0), r.gc.effectiveNormalization(), 0f)
        assertEquals("no DAO read at a reset site", calls, r.resolverCalls.get())
    }

    @Test
    fun `a reset to identity removes the credit`() {
        val r = rig()
        val res = r.publisher.coldStart(B)
        creditOf(res)
        seed(r, measured(), B, res)
        assertTrue(r.gc.loudnessDb > 8f)
        resetSite(r, TemperedResolution.Identity(com.voxmachinaaudio.player.data.loudness.IdentityReason.SLIDER_AT_ZERO))
        assertEquals(8f, r.gc.loudnessDb, 0f)
    }

    @Test
    fun `a reset site under a non-LOUDNESS source does nothing`() {
        val r = rig(source = NormalizationSource.REPLAYGAIN)
        val res = r.publisher.coldStart(B)
        creditOf(res)
        seed(r, measured(), B, null)
        r.pushes.clear()
        resetSite(r, res)
        assertTrue(r.pushes.isEmpty())
        assertEquals(8f, r.gc.loudnessDb, 0f)
    }

    @Test
    fun `a reset site for a track the controller does not hold re-credits nothing`() {
        val r = rig()
        val res = r.publisher.coldStart(B)
        creditOf(res)
        seed(r, measured(), C, null)                            // the held level is C's; the publisher's published song is B
        r.pushes.clear()
        resetSite(r, res)
        assertTrue(r.pushes.isEmpty())
        assertEquals(8f, r.gc.loudnessDb, 0f)
    }

    @Test
    fun `HARDWARE fires the late-correction callback on a change and not when nothing changed`() {
        val r = rig(sink = RgSink.HARDWARE, range = HvcVolumeRange(-60f, 0f, 0.5f))
        val res = r.publisher.coldStart(B)
        creditOf(res)
        seed(r, measured(), B, null)
        var fired = 0
        r.engine.onLoudnessLateSeedCorrection = { fired++ }

        resetSite(r, res)
        assertEquals("the credit changed the applied level: the Feature Unit follows", 1, fired)
        resetSite(r, res)
        assertEquals("the same credit again changes nothing", 1, fired)
    }

    @Test
    fun `DIGITAL does not fire the HARDWARE late-correction callback`() {
        val r = rig(sink = RgSink.DIGITAL)
        val res = r.publisher.coldStart(B)
        creditOf(res)
        seed(r, measured(), B, null)
        var fired = 0
        r.engine.onLoudnessLateSeedCorrection = { fired++ }
        resetSite(r, res)
        assertEquals(0, fired)
    }

    // ---- the hardware getter and the Woven Passage read the applied level ----

    private fun passageLevel(r: Rig): Float =
        PlaybackEngine::class.java.getDeclaredMethod("passageLevelLinear").also { it.isAccessible = true }.invoke(r.engine) as Float

    @Test
    fun `the Woven Passage level on HARDWARE is the applied level, bounded by the unit and credited`() {
        val r = rig(sink = RgSink.HARDWARE, range = HvcVolumeRange(-60f, 0f, 0.5f))
        val res = r.publisher.coldStart(B)
        val credit = creditOf(res)
        seed(r, measured(), B, res)
        r.gc.setHvcVolumeDb(-3f)                                // headroom to unity: 3 dB
        val total = 8f + credit

        val applied = minOf(total, 3f)
        assertEquals(applied, r.engine.normalizationGainDbForHvc, 1e-5f)
        assertEquals("the Passage reads the same applied level, as a linear", lin(applied.toDouble()), passageLevel(r), 1e-6f)

        r.gc.setHvcVolumeDb(-40f)                               // plenty of headroom: the whole credited want
        assertEquals(total, r.engine.normalizationGainDbForHvc, 1e-5f)
        // Gliding Level G4 (L4', TA3 re-evaluated): the Passage's HARDWARE arm is the QUANTIZED level, formed as the dispatch forms its total, so
        // it lands on the DAC's grid. Hand-figure: the premise total is 15.43 dB (lin 5.9066); at setpoint -40 the raw -24.57 on the (-60, 0, 0.5)
        // grid is (35.43 / 0.5 = 70.86 -> 71 steps) -24.5, a landed offset of 15.5 dB, lin 5.9566. The readout getter above is unchanged and unquantized.
        assertEquals("the premise: the unquantized total", 15.43f, total, 0.01f)
        assertEquals(lin(15.5), passageLevel(r), 1e-4f)
        assertEquals("quantized, not the unquantized total", true, kotlin.math.abs(lin(total.toDouble()) - passageLevel(r)) > 0.01f)
    }

    @Test
    fun `the Woven Passage level on DIGITAL is the capped, credited factor`() {
        val r = rig(sink = RgSink.DIGITAL)
        val res = r.publisher.coldStart(B)
        creditOf(res)
        seed(r, measured(), B, res)                             // want 8 + credit, held at the +1 dB ceiling
        assertEquals(lin(1.0), passageLevel(r), 0f)
    }

    private fun ulpClose(a: Float, b: Float): Boolean = Math.abs(a - b) <= Math.ulp(maxOf(Math.abs(a), Math.abs(b)))

    /**
     * TA1 (what tested): The one level function and the readout agree on DIGITAL. For each hand-figured state the engine's Passage level
     *   (`passageLevelLinear`, which is `normalizationLevelLinear` over the pair and the live user lever) and the readout's
     *   `effectiveNormalization()` are both within 1 ulp of the larger value, and both within 1e-5 of the hand figure. States, with the cascade
     *   at target -18 LUFS so measured -26 gives want +8 dB with a +1 dB ceiling: (1) REPLAYGAIN cut -6 dB: 10^(-6/20) = 0.50119; (2)
     *   REPLAYGAIN boost +6 dB: 10^(6/20) = 1.99526 (unbounded, no ceiling); (3) LOUDNESS bounded, lever 1: want +8 held at the ceiling,
     *   10^(1/20) = 1.12202; (4) LOUDNESS unbounded (measured -12 LUFS: a -6 dB cut): 0.50119; (5) LOUDNESS bounded with the lever at -6 dB:
     *   the bound is ceiling / lever = 10^((1+6)/20) = 2.23872, below the factor 10^(8/20) = 2.51189; (6) LOUDNESS unbounded with the lever
     *   at -6 dB: the cut 0.50119 is unaffected by the lever.
     * TA2 (user-observable): The level the crossfade is built around is the level the loudness readout and the wire apply: no second formula
     *   that could put a track a fraction of a dB off its displayed level, at any volume setting or ceiling.
     * TA3 (semantics): Preserves G2 step 1 "one pure function over a pair and the sink ... There is one formula, not two pinned equal" and
     *   Heard Level's applied-level law (L4'), replacing the pin that read the since-deleted locked readout. Fails if the two routes
     *   diverge in a ReplayGain, bounded, unbounded or lever-reduced state.
     */
    @Test
    fun `the DIGITAL level function agrees with the readout across ReplayGain, loudness, the lever and the ceiling`() {
        fun both(r: Rig, hand: Float, label: String) {
            val engineLevel = passageLevel(r)
            val readout = r.gc.effectiveNormalization()
            assertEquals("$label: engine route vs hand", hand, engineLevel, 1e-5f)
            assertEquals("$label: readout vs hand", hand, readout, 1e-5f)
            assertTrue("$label: $engineLevel vs $readout within 1 ulp", ulpClose(engineLevel, readout))
        }
        val rgCut = rig(source = NormalizationSource.REPLAYGAIN).also { it.gc.setReplayGain(lin(-6.0)) }
        both(rgCut, 0.50118723f, "ReplayGain -6 dB")
        val rgBoost = rig(source = NormalizationSource.REPLAYGAIN).also { it.gc.setReplayGain(lin(6.0)) }
        both(rgBoost, 1.9952623f, "ReplayGain +6 dB")

        val bounded = rig().also { seed(it, measured(), B, null) }
        both(bounded, 1.1220185f, "loudness bounded at the ceiling")
        val cutSel = GainSourceCascade.select(measuredLufs = -12.0, measuredTruePeakDbtp = -1.0, sessionTags = null)
        val unbounded = rig().also { seed(it, cutSel, B, null) }
        both(unbounded, 0.50118723f, "loudness unbounded cut")

        val lowLever = rig().also { it.gc.setDigitalVolumeDb(-6f); seed(it, measured(), B, null) }
        both(lowLever, 2.2387211f, "loudness bounded, lever -6 dB: ceiling / lever")
        val lowLeverCut = rig().also { it.gc.setDigitalVolumeDb(-6f); seed(it, cutSel, B, null) }
        both(lowLeverCut, 0.50118723f, "loudness unbounded, lever -6 dB")
    }

    @Test
    fun `the Woven Passage level is unity on a DISABLED sink`() {
        val r = rig(sink = RgSink.DISABLED)
        seed(r, measured(), B, null)
        assertEquals(1.0f, passageLevel(r), 0f)
    }

    @Test
    fun `the hardware getter never lifts above the unit even for a ReplayGain boost`() {
        val r = rig(sink = RgSink.HARDWARE, source = NormalizationSource.REPLAYGAIN, range = HvcVolumeRange(-60f, 0f, 0.5f))
        r.gc.setReplayGain(lin(6.0))
        r.gc.setHvcVolumeDb(-2f)
        assertEquals("headroom 2 dB, not the +6 dB tag boost", 2f, r.engine.normalizationGainDbForHvc, 1e-4f)
    }

    @Test
    fun `the hardware getter carries no bound without a DAC range`() {
        val r = rig(sink = RgSink.HARDWARE, range = null)
        seed(r, measured(), B, null)
        r.gc.setHvcVolumeDb(-2f)
        assertEquals(8f, r.engine.normalizationGainDbForHvc, 0f)
    }

    private companion object {
        const val B = 2L
        const val C = 3L
    }
}
