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

package com.voxmachinaaudio.player.data.loudness.scan

import com.voxmachinaaudio.player.data.loudness.TempoDecodeTap
import androidx.room.Room
import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.loudness.FingerprintDecodeTap
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDecoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Rite of the Abiding Measure G3, as cured after the Regent's ruling on the floor ("It is not taken below 20% battery";
 * charging is no exception): the real [BackfillPass.run] driven with a recording [MeasurementCpuHold]. The one site is each
 * claim of a High-Speed pass: battery at or above 20 percent calls `acquire(timeoutMs)` (the take and every renewal are the same
 * call); below 20 calls `release()`; and run's finally calls `release()` once on every exit. Each test records "acquire",
 * "release" and "decode:<id>" into ONE list, so order is asserted as well as count.
 *
 * What the JVM cannot reach is not faked here: whether PowerManager honours the lock, whether the CPU stays awake, and
 * whether WorkManager cancels a real worker. The production holder's text is pinned in AbidingMeasureWiringPinsTest.
 *
 * Figures are hand-written: 600,000 ms is ten minutes, 20 is the floor; neither is read from production.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BackfillPassCpuHoldTest {

    private lateinit var db: AppDatabase
    private val clock = AtomicLong(JOB_START)

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .fallbackToDestructiveMigration().allowMainThreadQueries().build()
    }

    @After
    fun tearDown() {
        if (::db.isInitialized) db.close()
        Dispatchers.resetMain()
    }

    private class RecordingHold(
        val events: MutableList<String> = Collections.synchronizedList(mutableListOf()),
    ) : MeasurementCpuHold {
        val timeouts: MutableList<Long> = Collections.synchronizedList(mutableListOf())
        override fun acquire(timeoutMs: Long) {
            events += "acquire"
            timeouts += timeoutMs
        }
        override fun release() {
            events += "release"
        }
        fun count(what: String) = events.count { it == what }
    }

    private class FakeClock {
        @Volatile var ns = 0L
        val reader: () -> Long = { ns }
    }

    private class StarvingSource(private val clock: FakeClock) : PcmFloatSource {
        override val sampleRateHz: Int = 8_000
        override val channelCount: Int = 2
        override val sourceBitDepth: Int = 16
        override val isExhausted: Boolean get() = false
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int { clock.ns += 1_000_000_000L; return 0 }
        override fun close() {}
    }

    private class HoldDecoder(
        private val events: MutableList<String>,
        private val script: (HoldDecoder, Long) -> LoudnessMeasurementDecoder.Result?,
        val fakeClock: FakeClock = FakeClock(),
    ) : LoudnessMeasurementDecoder(RuntimeEnvironment.getApplication(), nanoTime = fakeClock.reader) {
        val cancelSeen = CountDownLatch(1)
        override fun cancel() { super.cancel(); cancelSeen.countDown() }
        override fun measure(
            uriString: String, displayName: String, requestMimeType: String?, producerPriority: Int,
            requestCompressionType: String?, durationMs: Long, onProgress: (Float) -> Unit,
            fingerprintTap: FingerprintDecodeTap?,
            tempoTap: TempoDecodeTap?,
        ): Result? {
            val id = uriString.substringAfterLast("/").toLong()
            events += "decode:$id"
            return script(this, id)
        }
        fun waitForCancelThenEnd(): Result? {
            check(cancelSeen.await(5, TimeUnit.SECONDS)) { "cancel() never arrived" }
            return runAccumulationLoop(StarvingSource(fakeClock), "t", 200_000L, {}, null, false) {}
        }
    }

    private fun song(id: Long) = SongEntity(
        id = id, title = "Title $id", artist = "Artist", album = "Album", albumId = 0L, durationMs = 200_000L,
        uri = "content://stub/$id", albumArtUri = null, embeddedArtPath = null, artResolved = false,
        canonicalLocation = "/storage/x/$id", dateAdded = 0L, bitDepth = 16, sampleRate = 44_100, dateModified = 0L,
        mimeType = "audio/flac", fileSize = 40_000_000L,
    )

    private fun seed(count: Int) = runBlocking { db.songDao().upsert((1L..count).map { song(it) }) }

    private fun inputs(
        charging: Boolean = true,
        level: Int = 90,
        thermal: ScanGovernor.ThermalStatus = ScanGovernor.ThermalStatus.NONE,
        assay: Boolean = false,
    ) = ScanGovernor.ScanGovernorInputs(
        isCharging = charging, batteryLevelPercent = level, isPowerSaveMode = false, coreCount = 8, isLowRamDevice = false,
        thermalStatus = thermal, msSinceThermalRecovery = null, sessionActive = false,
        assayInFlight = assay, isInteractive = false,
    )

    private fun measured() = LoudnessMeasurementDecoder.Result(integratedLufs = -18.0, truePeakDbtp = -1.0)

    private fun committed(): Int = runBlocking { db.loudnessMeasurementDao().count() }

    private suspend fun runPass(
        hold: MeasurementCpuHold,
        fullSpeed: Boolean = true,
        acquisitionEnabled: Boolean = true,
        workers: Int = 1,
        governor: () -> ScanGovernor.ScanGovernorInputs = { inputs() },
        events: MutableList<String>,
        broker: LoudnessDecodeBroker = LoudnessDecodeBroker(),
        script: (HoldDecoder, Long) -> LoudnessMeasurementDecoder.Result? = { _, _ -> measured() },
    ) = BackfillPass.run(
        songDao = db.songDao(),
        loudnessDao = db.loudnessMeasurementDao(),
        failureDao = db.loudnessScanFailureDao(),
        broker = broker,
        decoderFactory = { HoldDecoder(events, script) },
        governorInputs = governor,
        fullSpeed = fullSpeed,
        acquisitionEnabled = acquisitionEnabled,
        workerCount = workers,
        nowMs = { clock.get() },
        jobStartMs = JOB_START,
        boundMs = BOUND,
        cpuHold = hold,
    )

    private fun joinWithin(job: Job) = runBlocking { withTimeout(15_000) { job.join() } }

    // TA1: High-Speed, charging, three candidates, one worker, every decode returns at once, a counter on the governor; asserts the
    //      recorded order is exactly (acquire, decode) for each of the three tracks then ONE release, that every acquire carries the
    //      600,000 ms timeout, three rows committed, and that the governor was read four times (three claims and the exhausted
    //      check): the hold makes no governor read of its own.
    // TA2: while a High-Speed pass measures the phone's processor is kept awake, for a bounded ten minutes at a time, and let go the
    //      moment the pass ends.
    // TA3: L15 (taken and renewed at each claim, released on exit); L15a (ten-minute timeout); I-AM-20.
    @Test
    fun `a High-Speed pass acquires at each claim and releases once on a normal end`() = runBlocking {
        seed(3)
        val hold = RecordingHold()
        val governorReads = AtomicInteger(0)
        runPass(hold, events = hold.events, governor = { governorReads.incrementAndGet(); inputs() })

        assertEquals(
            listOf("acquire", "decode:1", "acquire", "decode:2", "acquire", "decode:3", "release"),
            hold.events.toList(),
        )
        assertEquals(List(3) { 600_000L }, hold.timeouts.toList())
        assertEquals(3, committed())
        assertEquals("no governor read beyond the loop's own", 4, governorReads.get())
    }

    // TA1: the same three candidates with the pass reading High-Speed OFF (a Normal pass), a counter on the governor; asserts no
    //      acquire at all (the finally's release on the holder is allowed), three rows committed, and four governor reads.
    // TA2: a pass the listener did not ask to run at full speed never keeps the phone awake.
    // TA3: I-AM-21; L15 ("A Normal pass never takes it").
    @Test
    fun `a Normal pass never acquires the hold`() = runBlocking {
        seed(3)
        val hold = RecordingHold()
        val governorReads = AtomicInteger(0)
        runPass(hold, fullSpeed = false, events = hold.events, governor = { governorReads.incrementAndGet(); inputs() })

        assertEquals("no acquire", 0, hold.count("acquire"))
        assertEquals(listOf("decode:1", "decode:2", "decode:3"), hold.events.filter { it.startsWith("decode") })
        assertEquals(3, committed())
        assertEquals(4, governorReads.get())
    }

    // TA1: High-Speed with acquisitionEnabled = false; asserts the pass returns, nothing is decoded, and the holder was never
    //      acquired.
    // TA2: turning library measurement off means nothing is measured and the phone is not kept awake for it.
    // TA3: I-AM-21 ("A pass whose consent read is off never takes it"); INV-19.
    @Test
    fun `a disabled pass never acquires the hold`() = runBlocking {
        seed(3)
        val hold = RecordingHold()
        runPass(hold, acquisitionEnabled = false, events = hold.events)

        assertEquals(0, hold.count("acquire"))
        assertEquals(0, committed())
    }

    // TA1: High-Speed; the governor turns SEVERE after the first decode; asserts acquire, decode 1, release, one row, and nothing
    //      after the halt.
    // TA2: when the phone runs hot the pass stops and the processor hold is dropped at once, not left to time out.
    // TA3: I-AM-20 (released on a halt after measuring); L15; INV-20.
    @Test
    fun `a governor halt after measuring releases the hold`() = runBlocking {
        seed(3)
        val hold = RecordingHold()
        runPass(hold, events = hold.events, governor = { if (hold.events.contains("decode:1")) inputs(thermal = ScanGovernor.ThermalStatus.SEVERE) else inputs() })

        assertEquals(listOf("acquire", "decode:1", "release"), hold.events.toList())
        assertEquals(1, committed())
    }

    // TA1: High-Speed with the governor halting at the very FIRST check, once on heat and once on an examination in flight; asserts
    //      the holder was never acquired and nothing was decoded.
    // TA2: a pass that is halted before it measures anything never keeps the phone awake, so a hot or busy phone is not held up by
    //      a pass that does nothing.
    // TA3: I-AM-20 (held only while a track is claimed); INV-20; L15 ("Nothing is held ... after a halt").
    @Test
    fun `a pass halted at its first governor check never acquires`() {
        for (halting in listOf(inputs(thermal = ScanGovernor.ThermalStatus.SEVERE), inputs(assay = true))) {
            seed(3)
            val hold = RecordingHold()
            runBlocking { runPass(hold, events = hold.events, governor = { halting }) }
            assertEquals(0, hold.count("acquire"))
            assertEquals(0, hold.events.count { it.startsWith("decode") })
        }
    }

    // TA1: High-Speed; the first decode carries the clock past the 1,000 ms bound; asserts acquire, decode 1, release, one row.
    // TA2: a pass that has run its five minutes lets the processor go before the next request takes over.
    // TA3: I-AM-20 (released on the bound); L7; L15.
    @Test
    fun `the time bound releases the hold`() = runBlocking {
        seed(3)
        val hold = RecordingHold()
        runPass(hold, events = hold.events, script = { _, _ -> clock.set(JOB_START + 10_000L); measured() })

        assertEquals(listOf("acquire", "decode:1", "release"), hold.events.toList())
        assertEquals(1, committed())
    }

    // TA1: High-Speed; the pass's job is cancelled while a decode is blocked until its cancel() arrives; asserts the pass ended in a
    //      cancellation and the events are acquire, decode 1, release (release last). The release is the finally's: this stays green
    //      with the bridge removed (the double there waits five seconds for a cancel() that never comes, then throws), so it proves
    //      the finally, not L11.
    // TA2: when Android stops the measurement the processor is released with it, so a stopped job does not keep the phone awake.
    // TA3: I-AM-20 (released on cancellation); L15 (released in a finally on every exit). Not an L11 proof.
    @Test
    fun `the finally releases the hold when the pass is cancelled`() {
        seed(3)
        val hold = RecordingHold()
        val entered = CountDownLatch(1)
        val sawCancel = AtomicBoolean(false)
        val scope = CoroutineScope(Dispatchers.Default + Job())
        val job = scope.launch {
            try {
                runPass(hold, events = hold.events, script = { d, _ -> entered.countDown(); d.waitForCancelThenEnd() })
            } catch (e: CancellationException) {
                sawCancel.set(true)
                throw e
            }
        }
        assertTrue(entered.await(10, TimeUnit.SECONDS))
        job.cancel()
        joinWithin(job)

        assertTrue(sawCancel.get())
        assertEquals(listOf("acquire", "decode:1", "release"), hold.events.toList())
    }

    // TA1: High-Speed; the first decode throws an Error (nothing in the pass absorbs it); asserts run throws that Error and the
    //      events are acquire, decode 1, release.
    // TA2: a crash inside the pass cannot leave the processor held for the rest of the ten minutes.
    // TA3: I-AM-20 (released on an exception while measuring); L15 ("every exit ... exception").
    @Test
    fun `an exception while measuring releases the hold`() = runBlocking {
        seed(3)
        val hold = RecordingHold()
        val thrown = try {
            runPass(hold, events = hold.events, script = { _, _ -> throw AssertionError("boom") })
            null
        } catch (t: Throwable) {
            t
        }

        assertTrue("the Error escaped run: $thrown", thrown is AssertionError)
        assertEquals(listOf("acquire", "decode:1", "release"), hold.events.toList())
    }

    // TA1: High-Speed with the database closed, so the work-list assembly throws before any track is claimed; asserts run throws and
    //      the holder was never acquired.
    // TA2: a pass that fails before it starts measuring never keeps the phone awake.
    // TA3: I-AM-20; L15.
    @Test
    fun `an exception while the pass assembles never acquires the hold`() = runBlocking {
        seed(3)
        db.close()
        val hold = RecordingHold()
        val thrown = try {
            runPass(hold, events = hold.events)
            null
        } catch (t: Throwable) {
            t
        }

        assertTrue("run threw", thrown != null)
        assertEquals(0, hold.count("acquire"))
    }

    // TA1: one candidate, High-Speed, at 19 / 20 / 21 percent (three passes), charging in one set and off the charger in the other;
    //      asserts at 19: no acquire and a release at the claim BEFORE the decode (and the finally's); at 20 and 21: acquire, decode,
    //      release; the track is measured at every level, charging or not.
    // TA2: a phone below a fifth of its charge is never kept awake by the scan, on the charger or off it, though High-Speed still
    //      measures; at a fifth or more it is.
    // TA3: I-AM-22; L16 (the Regent: "It is not taken below 20% battery"; "below" excludes 20; charging is no exception).
    @Test
    fun `below the floor the hold is released at the claim and at or above it acquired, charging or not`() {
        for (charging in listOf(true, false)) {
            for ((level, acquires) in listOf(19 to false, 20 to true, 21 to true)) {
                runBlocking { db.loudnessMeasurementDao().deleteByIds(listOf(1L)) }
                seed(1)
                val hold = RecordingHold()
                runBlocking { runPass(hold, events = hold.events, governor = { inputs(charging = charging, level = level) }) }
                val ev = hold.events.toList()
                val tag = "charging=$charging level=$level: $ev"
                if (acquires) {
                    assertEquals(tag, listOf("acquire", "decode:1", "release"), ev)
                } else {
                    assertEquals(tag, 0, hold.count("acquire"))
                    assertTrue(tag, ev.indexOf("release") in 0 until ev.indexOf("decode:1"))
                    assertEquals(tag, "release", ev.last())
                }
                assertEquals(tag, 1, committed())
            }
        }
    }

    // TA1: one candidate, High-Speed, ON THE CHARGER at 0 and 5 percent; asserts the holder is never acquired and the track is still
    //      measured.
    // TA2: a nearly flat phone on the charger is not kept awake by the scan (the earlier charging exception is struck).
    // TA3: I-AM-22; L16 as ruled by the Regent.
    @Test
    fun `charging at a very low level never acquires`() {
        for (level in listOf(0, 5)) {
            runBlocking { db.loudnessMeasurementDao().deleteByIds(listOf(1L)) }
            seed(1)
            val hold = RecordingHold()
            runBlocking { runPass(hold, events = hold.events, governor = { inputs(charging = true, level = level) }) }
            assertEquals("level $level", 0, hold.count("acquire"))
            assertEquals("level $level still measures", 1, committed())
        }
    }

    // TA1: three candidates, High-Speed, 50 percent; the first decode drops the reading to 19; asserts one acquire, then a release at
    //      the next claim and again at the one after, no further acquire, all three tracks measured, and the finally's release last.
    // TA2: a phone draining below a fifth in the middle of a pass lets the processor go at its next track.
    // TA3: I-AM-22 (below the floor the hold is dropped, checked at each claim); L16.
    @Test
    fun `a battery that falls below the floor mid-pass releases at the next claim and acquires no more`() = runBlocking {
        seed(3)
        val hold = RecordingHold()
        val level = AtomicInteger(50)
        runPass(hold, events = hold.events, governor = { inputs(charging = false, level = level.get()) }, script = { _, _ -> level.set(19); measured() })

        assertEquals(
            listOf("acquire", "decode:1", "release", "decode:2", "release", "decode:3", "release"),
            hold.events.toList(),
        )
        assertEquals(3, committed())
    }

    // TA1: three candidates, High-Speed; the reading is 50 for track 1, 19 for track 2 (set by decode 1) and 50 again for track 3
    //      (set by decode 2); asserts acquire, decode 1, release, decode 2, acquire, decode 3, release.
    // TA2: a phone that recovers above a fifth is held awake again for the rest of the pass.
    // TA3: I-AM-22; L16 ("a pass climbing back takes again").
    @Test
    fun `a battery climbing back above the floor acquires again`() = runBlocking {
        seed(3)
        val hold = RecordingHold()
        val level = AtomicInteger(50)
        runPass(
            hold, events = hold.events, governor = { inputs(charging = false, level = level.get()) },
            script = { _, id -> level.set(if (id == 1L) 19 else 50); measured() },
        )

        assertEquals(
            listOf("acquire", "decode:1", "release", "decode:2", "acquire", "decode:3", "release"),
            hold.events.toList(),
        )
    }

    // TA1: three candidates, High-Speed, at 19 percent (withheld at the first claim); the first decode raises the reading to 50;
    //      asserts nothing acquired before decode 1, then acquire at the claims of tracks 2 and 3 and the final release. Charging is
    //      false throughout; it no longer matters.
    // TA2: a phone recovered to a fifth or more mid-pass is kept awake from then on; one that stays below is never.
    // TA3: L16 ("checked at each claim"); I-AM-20.
    @Test
    fun `a start below the floor is first acquired at a later claim once the level is at or above it`() = runBlocking {
        seed(3)
        val hold = RecordingHold()
        val level = AtomicInteger(19)
        runPass(hold, events = hold.events, governor = { inputs(charging = false, level = level.get()) }, script = { _, _ -> level.set(50); measured() })

        val ev = hold.events.toList()
        assertEquals("nothing acquired before decode 1", 0, ev.take(ev.indexOf("decode:1")).count { it == "acquire" })
        assertEquals(listOf("decode:1", "acquire", "decode:2", "acquire", "decode:3", "release"), ev.dropWhile { it != "decode:1" })
    }

    // TA1: two High-Speed passes at once, each with its own holder; pass A is blocked in a decode, pass B runs to its end; asserts
    //      B's holder recorded its release while A's holder recorded none; then A is let go and records exactly one release.
    // TA2: one library measurement finishing never lets go of the processor hold another still needs.
    // TA3: I-AM-23 (separate holders; one's exit never releases the other's).
    @Test
    fun `two passes at once hold separately and one ending does not release the other`() {
        seed(2)
        val holdA = RecordingHold()
        val holdB = RecordingHold()
        val inDecodeA = CountDownLatch(1)
        val gateA = CountDownLatch(1)
        val scope = CoroutineScope(Dispatchers.Default + Job())
        val jobA = scope.launch {
            runPass(holdA, events = holdA.events, script = { _, _ ->
                inDecodeA.countDown()
                check(gateA.await(10, TimeUnit.SECONDS)) { "gate A never opened" }
                measured()
            })
        }
        assertTrue(inDecodeA.await(10, TimeUnit.SECONDS))
        runBlocking { runPass(holdB, events = holdB.events) }

        assertEquals(1, holdB.count("release"))
        assertEquals("A still holds: no release yet", 0, holdA.count("release"))
        assertFalse("A is still running", jobA.isCompleted)

        gateA.countDown()
        joinWithin(jobA)
        assertEquals(1, holdA.count("release"))
        assertEquals(1, holdB.count("release"))
    }

    // TA1: three workers on real threads, nine candidates, a recording holder; asserts at least three acquires, exactly one release,
    //      that release is the final event, and that no acquire follows it; all nine tracks measured. The per-worker battery read
    //      race (one worker reading the floor before another's decode moves it) is declared and not asserted away.
    // TA2: a full-width High-Speed pass lets the processor go once, at the very end, and never takes it again after letting go.
    // TA3: I-AM-20 (held only until the pass returns); I-AM-23; L15 (each worker renews at its claim; one release at the exit).
    @Test
    fun `several workers acquire only before the one final release`() = runBlocking {
        seed(9)
        val hold = RecordingHold()
        runPass(hold, workers = 3, events = hold.events)

        val ev = hold.events.toList()
        assertEquals(9, committed())
        assertTrue("at least three acquires: $ev", hold.count("acquire") >= 3)
        assertEquals("one release", 1, hold.count("release"))
        assertEquals("release is last", "release", ev.last())
        assertEquals("no acquire after the release", -1, ev.drop(ev.indexOf("release") + 1).indexOf("acquire"))
    }

    // TA1: the REAL AndroidMeasurementCpuHold (Robolectric PowerManager shadow) injected into the REAL pass, High-Speed, charging,
    //      two candidates; inside each decode the shadow's latest wake lock is read; asserts it was held during both decodes and is
    //      not held after run returns.
    // TA2: while a High-Speed pass measures the phone's processor is held through the platform's lock, and a finished pass leaves no
    //      lock behind.
    // TA3: L15 (partial lock held while a High-Speed pass measures, released on exit); I-AM-20; composes the two halves the fake
    //      holder and the shadow test prove apart.
    @Test
    fun `the real holder is held during a decode and free after a normal end`() = runBlocking {
        seed(2)
        val heldDuring = Collections.synchronizedList(mutableListOf<Boolean>())
        val events = Collections.synchronizedList(mutableListOf<String>())
        runPass(
            AndroidMeasurementCpuHold(RuntimeEnvironment.getApplication()), events = events,
            script = { _, _ -> heldDuring += org.robolectric.shadows.ShadowPowerManager.getLatestWakeLock().isHeld; measured() },
        )

        assertEquals(listOf(true, true), heldDuring.toList())
        assertFalse("free after the pass", org.robolectric.shadows.ShadowPowerManager.getLatestWakeLock().isHeld)
        assertEquals(2, committed())
    }

    // TA1: the same real holder; a decode is blocked until cancel() arrives; asserts the lock is held while the decode is in flight,
    //      and not held after the cancelled pass has ended.
    // TA2: a stopped library measurement leaves the processor free, not held for the rest of the ten minutes.
    // TA3: L15 ("by every exit ... cancellation"); I-AM-20.
    @Test
    fun `the real holder is held during a decode and free after a cancelled pass`() {
        seed(2)
        val events = Collections.synchronizedList(mutableListOf<String>())
        val heldDuring = AtomicBoolean(false)
        val entered = CountDownLatch(1)
        val scope = CoroutineScope(Dispatchers.Default + Job())
        val job = scope.launch {
            runPass(
                AndroidMeasurementCpuHold(RuntimeEnvironment.getApplication()), events = events,
                script = { d, _ ->
                    heldDuring.set(org.robolectric.shadows.ShadowPowerManager.getLatestWakeLock().isHeld)
                    entered.countDown()
                    d.waitForCancelThenEnd()
                },
            )
        }
        assertTrue(entered.await(10, TimeUnit.SECONDS))
        job.cancel()
        joinWithin(job)

        assertTrue("held while the decode was in flight", heldDuring.get())
        assertFalse("free after the cancelled pass", org.robolectric.shadows.ShadowPowerManager.getLatestWakeLock().isHeld)
    }

    private companion object {
        const val BOUND = 1_000L
        const val JOB_START = 7_000L
    }
}
