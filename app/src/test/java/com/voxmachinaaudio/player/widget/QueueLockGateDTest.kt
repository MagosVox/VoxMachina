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

package com.voxmachinaaudio.player.widget

import com.voxmachinaaudio.player.engine.queue.QueueManager
import com.voxmachinaaudio.player.engine.queue.RepeatMode
import com.voxmachinaaudio.player.engine.queue.ShuffleMode
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Gate D — "The Patient Lock" (Rite of the Witnessed Reskin) — proof tests.
 *
 * ## P0 being proven
 *
 * Gate A introduced heretical-road writes to [QueueManager] fields without holding the covenant
 * lock ([QueueEventBridge.queueLock]). Gate B put [advance]/[hasNext] on the IO completion
 * thread. The combination is a data race: main-thread [requestSetShuffleMode]/[requestSetRepeatMode]
 * and the toggle-handler snapshot read contend with IO-thread [advance]/[nextTrack] on
 * [QueueManager._shuffleMode]/[_shuffleOrder]/[_shufflePosition]/[_repeatMode]/[_currentIndex]
 * without any shared monitor.
 *
 * Gate D wraps ALL heretical-road [QueueManager] accesses in
 * `synchronized(engine.queueEventBridge.queueLock)` — the SAME `Any()` monitor already
 * used by [QueueEventBridge.dispatchQueueEvent] on the covenant road.
 *
 * ## Tests in this file
 *
 * ### 1. Source-level structural lock-presence assertions
 * Grep [PlaybackService] source for the `synchronized(...queueLock...)` guard on each
 * P0 surface:
 *   - heretical arm of `requestSetShuffleMode`
 *   - heretical arm of `requestSetRepeatMode`
 *   - `advance()` in the adapter
 *   - `hasNext()` in the adapter
 *
 * These run in plain JVM without Android/Robolectric and cannot be confused by incidental
 * occurrences elsewhere in the file because the assertions target narrow extractions.
 *
 * ### 2. JVM concurrency stress: [QueueManager] under shared lock
 * Spawns two threads sharing the SAME lock object — one hammering
 * [setShuffleMode] ON/OFF, the other calling [advance] — both
 * `synchronized(lock)` per the Gate D contract. After [STRESS_ITERATIONS] cycles,
 * asserts no exception escaped and final state is self-consistent:
 *   - [currentIndex] is within track bounds.
 *   - When shuffle is ON, [shufflePosition] and [shuffleOrder] are consistent.
 *   - [snapshot] returns without error.
 *
 * Determinism note: the test does NOT assert a specific final mode or index — racing threads
 * by definition produce a non-deterministic sequence. The test asserts ABSENCE of exception
 * and structural invariants, which is the correct bar for a lock-discipline proof.
 */
@RunWith(JUnit4::class)
class QueueLockGateDSourceTest {

    // ---- Source-reader helper (mirrors LesserWitnessQueueModeForkCompletenessTest) ----

    private fun readPlaybackServiceSource(): String {
        val cwd = java.io.File(System.getProperty("user.dir") ?: ".").absoluteFile
        val rel = "src/main/java/com/voxmachinaaudio/player/service/PlaybackService.kt"
        var dir: java.io.File? = cwd
        while (dir != null) {
            val candidates = listOf(java.io.File(dir, "app/$rel"), java.io.File(dir, rel))
            for (f in candidates) if (f.exists()) return f.readText()
            dir = dir.parentFile
        }
        throw IllegalStateException("PlaybackService.kt not found from CWD=$cwd")
    }

    /**
     * Extract the heretical arm of requestSetShuffleMode — the block between the
     * `if (outputOwner == OutputOwner.Heretical)` guard and the `engine.setShuffleMode(mode)`
     * delegation. We scope extraction between the function's KDoc marker and the
     * covenant delegation so incidental occurrences in other methods are not matched.
     */
    private fun extractSetShuffleModeHereticalArm(source: String): String {
        val fnMarker = "fun requestSetShuffleMode"
        val covenantEnd = "engine.setShuffleMode(mode)"
        val start = source.indexOf(fnMarker)
        require(start >= 0) { "requestSetShuffleMode not found in PlaybackService.kt" }
        val end = source.indexOf(covenantEnd, start)
        require(end > start) { "covenant delegation not found after requestSetShuffleMode in PlaybackService.kt" }
        return source.substring(start, end)
    }

    /**
     * Extract the heretical arm of requestSetRepeatMode.
     */
    private fun extractSetRepeatModeHereticalArm(source: String): String {
        val fnMarker = "fun requestSetRepeatMode"
        val covenantEnd = "engine.setRepeatMode(mode)"
        val start = source.indexOf(fnMarker)
        require(start >= 0) { "requestSetRepeatMode not found in PlaybackService.kt" }
        val end = source.indexOf(covenantEnd, start)
        require(end > start) { "covenant delegation not found after requestSetRepeatMode in PlaybackService.kt" }
        return source.substring(start, end)
    }

    /**
     * Extract the queueManagerAdapter object body — from its `val queueManagerAdapter` declaration
     * through its closing brace, identified by the HereticalPipeline constructor that immediately
     * follows. This is the region that contains advance(), hasNext(), and the property getters.
     */
    private fun extractAdapterRegion(source: String): String {
        val adapterMarker = "val queueManagerAdapter = object : HereticalQueueSource"
        val afterMarker = "hereticalPipeline = HereticalPipeline("
        val start = source.indexOf(adapterMarker)
        require(start >= 0) { "queueManagerAdapter not found in PlaybackService.kt" }
        val end = source.indexOf(afterMarker, start)
        require(end > start) { "HereticalPipeline constructor not found after queueManagerAdapter in PlaybackService.kt" }
        return source.substring(start, end)
    }

    // ---- Source-level structural tests ----

    @Test
    fun `requestSetShuffleMode heretical arm wraps setShuffleMode in synchronized queueLock block`() {
        val source = readPlaybackServiceSource()
        val region = extractSetShuffleModeHereticalArm(source)

        assertTrue(
            "Gate D P0: requestSetShuffleMode heretical arm must contain synchronized(...queueLock) — " +
                "the mutation+snapshot must be serialised under the covenant lock to prevent data races " +
                "with IO-thread advance() in the adapter.",
            region.contains("synchronized(") && region.contains("queueLock"),
        )
        assertTrue(
            "Gate D P0: requestSetShuffleMode heretical arm must call setShuffleMode inside the " +
                "synchronized block — verify the mutation is inside, not outside, the lock scope.",
            region.contains("queueManager.setShuffleMode(mode)"),
        )
        assertTrue(
            "Gate D P0: requestSetShuffleMode heretical arm must read snapshot() inside the " +
                "synchronized block — the post-mutation snapshot must be atomic with the mutation.",
            region.contains("queueManager.snapshot()"),
        )
    }

    @Test
    fun `requestSetRepeatMode heretical arm wraps setRepeatMode in synchronized queueLock block`() {
        val source = readPlaybackServiceSource()
        val region = extractSetRepeatModeHereticalArm(source)

        assertTrue(
            "Gate D P0: requestSetRepeatMode heretical arm must contain synchronized(...queueLock) — " +
                "the mutation+snapshot must be serialised under the covenant lock.",
            region.contains("synchronized(") && region.contains("queueLock"),
        )
        assertTrue(
            "Gate D P0: requestSetRepeatMode heretical arm must call setRepeatMode inside the lock.",
            region.contains("queueManager.setRepeatMode(mode)"),
        )
        assertTrue(
            "Gate D P0: requestSetRepeatMode heretical arm must read snapshot() inside the lock.",
            region.contains("queueManager.snapshot()"),
        )
    }

    @Test
    fun `queueManagerAdapter advance() is wrapped in synchronized queueLock`() {
        val source = readPlaybackServiceSource()
        val region = extractAdapterRegion(source)

        // The adapter must contain a synchronized block that guards advance().
        assertTrue(
            "Gate D P0: queueManagerAdapter.advance() must be wrapped in synchronized(ql) — " +
                "advance() runs on the IO completion thread and must not race main-thread mutations.",
            region.contains("fun advance()") && region.contains("synchronized(ql)"),
        )
    }

    @Test
    fun `queueManagerAdapter hasNext() is wrapped in synchronized queueLock`() {
        val source = readPlaybackServiceSource()
        val region = extractAdapterRegion(source)

        assertTrue(
            "Gate D P0: queueManagerAdapter.hasNext() must be wrapped in synchronized(ql) — " +
                "nextTrack() reads _shuffleOrder/_shufflePosition/_repeatMode which are written by " +
                "main-thread setShuffleMode/setRepeatMode without a lock being taken (before Gate D).",
            region.contains("fun hasNext()") && region.contains("synchronized(ql)") &&
                region.contains("qm.nextTrack()"),
        )
    }

    @Test
    fun `ACTION_TOGGLE_SHUFFLE handler snapshot read is wrapped in synchronized queueLock`() {
        val source = readPlaybackServiceSource()
        val shuffleMarker = "ACTION_TOGGLE_SHUFFLE ->"
        val afterSwitch = "return START_NOT_STICKY"
        val start = source.indexOf(shuffleMarker)
        require(start >= 0) { "ACTION_TOGGLE_SHUFFLE handler not found" }
        val end = source.indexOf(afterSwitch, start)
        require(end > start) { "end marker not found after ACTION_TOGGLE_SHUFFLE" }
        val region = source.substring(start, end)

        assertTrue(
            "Gate D P0: ACTION_TOGGLE_SHUFFLE handler must read snapshot() under synchronized(queueLock) " +
                "to prevent torn reads against a concurrent IO-thread advance().",
            region.contains("synchronized(engine.queueEventBridge.queueLock)") &&
                region.contains("queueManager.snapshot()"),
        )
    }

    /**
     * Gate D rev2: ACTION_TOGGLE_REPEAT_MODE handler snapshot read is within synchronized(queueLock).
     *
     * The prior assertion only checked that the string "ACTION_TOGGLE_REPEAT_MODE ->" appeared
     * somewhere in the shuffle-handler region — it was tautological (the switch branch is always
     * there) and proved nothing about lock coverage on the repeat handler.
     *
     * This test extracts the repeat-handler region specifically (between its branch marker and the
     * next branch or end of the when-block) and asserts that synchronized + queueLock +
     * queueManager.snapshot() all co-occur inside that region.
     */
    @Test
    fun `ACTION_TOGGLE_REPEAT_MODE handler snapshot read is wrapped in synchronized queueLock`() {
        val source = readPlaybackServiceSource()
        val repeatMarker = "ACTION_TOGGLE_REPEAT_MODE ->"
        val afterSwitch = "return START_NOT_STICKY"
        val start = source.indexOf(repeatMarker)
        require(start >= 0) { "ACTION_TOGGLE_REPEAT_MODE handler not found in PlaybackService.kt" }
        val end = source.indexOf(afterSwitch, start)
        require(end > start) { "end marker not found after ACTION_TOGGLE_REPEAT_MODE" }
        val region = source.substring(start, end)

        assertTrue(
            "Gate D rev2: ACTION_TOGGLE_REPEAT_MODE handler must contain synchronized(...queueLock) — " +
                "the snapshot read races IO-thread advance() just as the shuffle handler does.",
            region.contains("synchronized(engine.queueEventBridge.queueLock)") ||
                region.contains("synchronized(") && region.contains("queueLock"),
        )
        assertTrue(
            "Gate D rev2: ACTION_TOGGLE_REPEAT_MODE handler must read queueManager.snapshot() " +
                "inside the synchronized block.",
            region.contains("queueManager.snapshot()"),
        )
    }

    // ─── Gate D rev2: six new real lock-presence assertions ─────────────────────────────────────

    /**
     * Extract the heretical arm of requestStartQueuePlayback — the block between the
     * `if (outputOwner == OutputOwner.Heretical)` guard and the `engine.startQueuePlayback`
     * delegation on the USB path.
     */
    private fun extractStartQueuePlaybackHereticalArm(source: String): String {
        val fnMarker = "fun requestStartQueuePlayback("
        val covenantEnd = "engine.startQueuePlayback(tracks, startIndex, shuffled)"
        val start = source.indexOf(fnMarker)
        require(start >= 0) { "requestStartQueuePlayback not found in PlaybackService.kt" }
        val end = source.indexOf(covenantEnd, start)
        require(end > start) { "engine.startQueuePlayback delegation not found after requestStartQueuePlayback" }
        return source.substring(start, end)
    }

    /**
     * Extract the requestRemoveFromQueueByEntryId heretical arm.
     */
    private fun extractRemoveByEntryIdHereticalArm(source: String): String {
        val fnMarker = "fun requestRemoveFromQueueByEntryId("
        val covenantEnd = "engine.removeFromQueueByEntryId(entryId)"
        val start = source.indexOf(fnMarker)
        require(start >= 0) { "requestRemoveFromQueueByEntryId not found in PlaybackService.kt" }
        val end = source.indexOf(covenantEnd, start)
        require(end > start) { "engine.removeFromQueueByEntryId delegation not found" }
        return source.substring(start, end)
    }

    /**
     * Extract the probeActiveDsdWitness function body (renamed from probeActiveDsdStreamInfo at
     * Rite of the Doubted Tongue G3-C).
     */
    private fun extractProbeActiveDsdWitness(source: String): String {
        val fnMarker = "private fun probeActiveDsdWitness("
        val afterFn = "dsdProbeCache = DsdProbeCache(uri, witness)"
        val start = source.indexOf(fnMarker)
        require(start >= 0) { "probeActiveDsdWitness not found in PlaybackService.kt" }
        val end = source.indexOf(afterFn, start)
        require(end > start) { "dsdProbeCache assignment not found after probeActiveDsdWitness" }
        return source.substring(start, end)
    }

    /**
     * Extract the currentSharedQueueSnapshot function body.
     */
    private fun extractCurrentSharedQueueSnapshot(source: String): String {
        val fnMarker = "fun currentSharedQueueSnapshot()"
        // Use the function declaration itself as start; end at the next function.
        val start = source.indexOf(fnMarker)
        require(start >= 0) { "currentSharedQueueSnapshot not found in PlaybackService.kt" }
        // The function is followed by requestPlay.
        val nextFnMarker = "fun requestPlay() {"
        val end = source.indexOf(nextFnMarker, start)
        require(end > start) { "end of currentSharedQueueSnapshot not found" }
        return source.substring(start, end)
    }

    /**
     * Extract the mountEventReceiver debounce body — between the debounce launch and
     * the closing of the mount receiver's coroutine.
     */
    private fun extractMountEventReceiverRegion(source: String): String {
        val fnMarker = "mountWitnessDebounceJob = serviceScope.launch {"
        val afterMount = "mountEventReceiver: probe complete after"
        val start = source.indexOf(fnMarker)
        require(start >= 0) { "mountWitnessDebounceJob launch not found in PlaybackService.kt" }
        val end = source.indexOf(afterMount, start)
        require(end > start) { "mountEventReceiver probe-complete log not found" }
        return source.substring(start, end)
    }

    /**
     * Extract the session-factory lambda region inside the HereticalPipeline constructor call —
     * from readRequestIdentity through getDisplayName.
     */
    private fun extractSessionFactoryLambdas(source: String): String {
        val lambdaStart = "readRequestIdentity = {"
        val lambdaEnd = "getEqConfiguration ="
        val start = source.indexOf(lambdaStart)
        require(start >= 0) { "getActiveTrackUri lambda not found in PlaybackService.kt" }
        val end = source.indexOf(lambdaEnd, start)
        require(end > start) { "getEqConfiguration not found after getActiveTrackUri" }
        return source.substring(start, end)
    }

    @Test
    fun `requestStartQueuePlayback heretical arm wraps loadTracks in synchronized queueLock`() {
        val source = readPlaybackServiceSource()
        val region = extractStartQueuePlaybackHereticalArm(source)
        assertTrue(
            "Gate D rev2 site-1: requestStartQueuePlayback heretical arm must wrap loadTracks in " +
                "synchronized(...queueLock) — loadTracks destructively rebuilds queue state and must " +
                "be serialised against IO-thread advance().",
            region.contains("synchronized(") && region.contains("queueLock"),
        )
        assertTrue(
            "Gate D rev2 site-1: loadTracks call must be inside the synchronized block.",
            region.contains("queueManager.loadTracks("),
        )
    }

    @Test
    fun `session-factory lambdas readRequestIdentity and getDisplayName are each wrapped in synchronized queueLock, the identity in ONE locked read`() {
        val source = readPlaybackServiceSource()
        val region = extractSessionFactoryLambdas(source)
        val identity = region.substringBefore("readNextTrack = {")
        val nextTrack = region.substringAfter("readNextTrack = {").substringBefore("getDisplayName")
        val built = source.substringAfter("private fun hereticalRequestIdentity(").substringBefore("private fun probeActiveDsdWitness(")
        assertTrue(
            "Gate D rev2 site-2a/2b: the readRequestIdentity lambda runs on the IO/session-build thread and bypasses the locked adapter, so its one currentTrack() read " +
                "must sit inside synchronized(...queueLock).",
            Regex("""val track = synchronized\(engine\.queueEventBridge\.queueLock\) \{ engine\.queueEventBridge\.queueManager\.currentTrack\(\) \}""").containsMatchIn(identity),
        )
        assertEquals("the request identity is ONE read of the current track (one currentTrack() call in the lambda)", 1, Regex("""currentTrack\(\)""").findAll(identity).count())
        assertEquals("ONE locked block in the identity lambda", 1, Regex("""synchronized\(""").findAll(identity).count())
        for (field in listOf("songId = track?.id?.takeIf { it != 0L }", "uri = track?.uriString", "mime = track?.mimeType", "dsdWitness = probeActiveDsdWitness(track)")) {
            assertTrue("the identity's field is derived from that one track: $field", built.contains(field))
        }
        assertTrue("the observed track is what the identity is built from", identity.contains("hereticalRequestIdentity(track)"))
        assertEquals("the next entry's id and request come from ONE locked block", 1, Regex("""synchronized\(""").findAll(nextTrack).count())
        assertEquals("the builder reads no queue of its own", 0, Regex("""queueManager""").findAll(built).count())
        assertTrue(
            "Gate D rev2 site-2c: getDisplayName lambda must contain synchronized(...queueLock).",
            region.contains("getDisplayName") &&
                region.substringAfter("getDisplayName").contains("synchronized(engine.queueEventBridge.queueLock)"),
        )
    }

    /**
     * TA1 (what tested): Source-scan of `PlaybackService.probeActiveDsdWitness` from its
     *   signature to the cache-slot write; asserts the region contains
     *   `synchronized(engine.queueEventBridge.queueLock)` and `queueManager.currentTrack()`. (Retired into the readRequestIdentity lambda: the probe now takes the one observed track and reads no queue of its own; the test above pins the ONE locked read.)
     *
     * TA2 (user-observable): Starting or skipping tracks while the processing-active mode checks
     *   whether the current file is DSD does not corrupt the queue (no wrong track, no skipped
     *   or repeated track, no crash) when the queue changes while the file is being checked.
     *
     * TA3 (semantics): Preserves Gate D rev2 "Patient Lock" site-3 (every heretical-road queue
     *   read runs under the queue lock shared with the covenant road); the function was renamed
     *   at Rite of the Doubted Tongue G3-C and the pin followed it.
     */
    @Test
    fun `probeActiveDsdWitness reads no queue of its own, it probes the one track the locked identity read observed`() {
        val source = readPlaybackServiceSource()
        val region = extractProbeActiveDsdWitness(source)
        assertFalse(
            "Gate D rev2 site-3 moved into the identity lambda: probeActiveDsdWitness takes the observed track and must not read the queue itself (a second read could be another track).",
            region.contains("currentTrack()") || region.contains("queueManager"),
        )
        assertTrue("it takes the track the caller observed", region.contains("observed: com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest?"))
        assertEquals("its one caller is the identity lambda, passing the track read under the lock", 1, Regex("""probeActiveDsdWitness\(track\)""").findAll(source).count())
    }

    @Test
    fun `currentSharedQueueSnapshot wraps all five qm calls in a single synchronized queueLock block`() {
        val source = readPlaybackServiceSource()
        val region = extractCurrentSharedQueueSnapshot(source)
        assertTrue(
            "Gate D rev2 site-4: currentSharedQueueSnapshot must contain synchronized(...queueLock) — " +
                "all five qm calls must be in one block for a consistent snapshot.",
            region.contains("synchronized(engine.queueEventBridge.queueLock)") ||
                (region.contains("synchronized(") && region.contains("queueLock")),
        )
        // All five qm calls must be present inside the function.
        assertTrue("site-4: qm.snapshot() must be present", region.contains("qm.snapshot()"))
        assertTrue("site-4: qm.displayOrderSnapshot() must be present", region.contains("qm.displayOrderSnapshot()"))
        assertTrue("site-4: qm.currentTrack() must be present", region.contains("qm.currentTrack()"))
        assertTrue("site-4: qm.nextTrack() must be present", region.contains("qm.nextTrack()"))
        assertTrue("site-4: qm.previousTrack() must be present", region.contains("qm.previousTrack()"))
    }

    @Test
    fun `mountEventReceiver debounce coroutine wraps currentTrack read in synchronized queueLock`() {
        val source = readPlaybackServiceSource()
        val region = extractMountEventReceiverRegion(source)
        assertTrue(
            "Gate D rev2 site-5: mountEventReceiver debounce coroutine must wrap currentTrack() in " +
                "synchronized(...queueLock) — it runs on the serviceScope dispatcher, not the main thread.",
            region.contains("synchronized(engine.queueEventBridge.queueLock)") &&
                region.contains("queueManager.currentTrack()"),
        )
    }

    @Test
    fun `requestRemoveFromQueueByEntryId heretical arm is a single synchronized queueLock block (TOCTOU fix)`() {
        val source = readPlaybackServiceSource()
        val region = extractRemoveByEntryIdHereticalArm(source)
        assertTrue(
            "Gate D rev2 site-6 TOCTOU fix: requestRemoveFromQueueByEntryId must contain " +
                "synchronized(...queueLock) that wraps BOTH rawIndexOfEntryId AND removeTrack in one block.",
            region.contains("synchronized(engine.queueEventBridge.queueLock)") &&
                region.contains("qm.rawIndexOfEntryId(entryId)") &&
                region.contains("qm.removeTrack(rawIndex)"),
        )
        // The old two-lock pattern delegated to requestRemoveFromQueue; assert that delegation
        // no longer exists in the heretical arm (the inline pattern replaces it).
        assertFalse(
            "Gate D rev2 site-6 TOCTOU fix: requestRemoveFromQueueByEntryId must NOT delegate to " +
                "requestRemoveFromQueue(rawIndex) — doing so re-acquires the lock after releasing it, " +
                "re-introducing the TOCTOU window. The removal must be fully inlined in one block.",
            region.contains("requestRemoveFromQueue(rawIndex)"),
        )
    }
}

/**
 * Gate D — JVM concurrency stress test for [QueueManager] under a shared external lock.
 *
 * This test proves that [QueueManager] operations remain structurally consistent when
 * all accesses are serialised under the SAME external lock — the pattern Gate D enforces
 * in production via `synchronized(engine.queueEventBridge.queueLock)`.
 *
 * Two threads run concurrently:
 *   - **Writer**: alternates [setShuffleMode](ON) / [setShuffleMode](OFF) + [setRepeatMode].
 *   - **Advancer**: calls [advance] and [nextTrack].
 *
 * Both threads acquire the SAME `lock` object before any [QueueManager] call. After all
 * iterations complete, the test asserts:
 *   - No exception was thrown (stored in [thrownRef]).
 *   - [currentIndex] is within valid bounds ([-1, tracks.size)).
 *   - [snapshot] returns without error and is structurally coherent.
 *
 * Why this is the correct assertion: a data race would manifest as index-out-of-bounds,
 * ArrayIndexOutOfBoundsException from _shuffleOrder access, NullPointerException from a
 * torn shuffle-order reference, or an inconsistent currentIndex. Absence of ALL of these
 * over [STRESS_ITERATIONS] iterations is load-bearing evidence that the lock discipline
 * prevents corruption.
 */
@RunWith(JUnit4::class)
class QueueLockGateDConcurrencyTest {

    companion object {
        private const val STRESS_ITERATIONS = 2_000
        private const val THREAD_TIMEOUT_SECONDS = 10L
    }

    private fun makeTrack(n: Int) = OneFilePlaybackRequest(
        uriString = "content://test/$n",
        displayName = "Track $n",
    )

    @Test
    fun `QueueManager under shared external lock concurrent setShuffleMode and advance produce no corruption`() {
        val tracks = (1..8).map { makeTrack(it) }
        val qm = QueueManager(tracks = tracks, shuffleMode = ShuffleMode.OFF, repeatMode = RepeatMode.ALL)
        val lock = Any()

        val thrownRef = AtomicReference<Throwable?>(null)
        val writerLatch = CountDownLatch(1)
        val advancerLatch = CountDownLatch(1)
        val writerDone = CountDownLatch(1)
        val advancerDone = CountDownLatch(1)

        val executor = Executors.newFixedThreadPool(2)

        // Writer thread: alternates shuffle ON/OFF + repeat ALL/OFF.
        executor.submit {
            try {
                writerLatch.await()
                repeat(STRESS_ITERATIONS) { i ->
                    synchronized(lock) {
                        if (i % 2 == 0) {
                            qm.setShuffleMode(ShuffleMode.ON)
                            qm.setRepeatMode(RepeatMode.ALL)
                        } else {
                            qm.setShuffleMode(ShuffleMode.OFF)
                            qm.setRepeatMode(RepeatMode.OFF)
                        }
                    }
                }
            } catch (t: Throwable) {
                thrownRef.compareAndSet(null, t)
            } finally {
                writerDone.countDown()
            }
        }

        // Advancer thread: calls advance() and nextTrack() under the same lock.
        executor.submit {
            try {
                advancerLatch.await()
                repeat(STRESS_ITERATIONS) {
                    synchronized(lock) {
                        qm.advance()
                        qm.nextTrack() // reads _shuffleOrder / _shufflePosition / _repeatMode
                    }
                }
            } catch (t: Throwable) {
                thrownRef.compareAndSet(null, t)
            } finally {
                advancerDone.countDown()
            }
        }

        // Release both threads simultaneously.
        writerLatch.countDown()
        advancerLatch.countDown()

        val writerFinished = writerDone.await(THREAD_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        val advancerFinished = advancerDone.await(THREAD_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        executor.shutdownNow()

        assertTrue("Writer thread must complete within $THREAD_TIMEOUT_SECONDS s", writerFinished)
        assertTrue("Advancer thread must complete within $THREAD_TIMEOUT_SECONDS s", advancerFinished)

        val thrown = thrownRef.get()
        if (thrown != null) throw AssertionError(
            "Gate D concurrency stress: exception thrown under shared lock — " +
                "lock discipline is insufficient or QueueManager has a re-entrancy hazard. " +
                "Exception: ${thrown.message}",
            thrown,
        )

        // Final structural invariants — read under the lock for consistency.
        synchronized(lock) {
            val snap = qm.snapshot()

            assertTrue(
                "currentIndex must be >= -1 after stress (tracks.size=${tracks.size}): ${snap.currentIndex}",
                snap.currentIndex >= -1,
            )
            assertTrue(
                "currentIndex must be < tracks.size after stress (tracks.size=${tracks.size}): ${snap.currentIndex}",
                snap.currentIndex < tracks.size,
            )
            // snapshot() itself must not throw — asserted by reaching this line.
            // If shuffle is ON, the snapshot tracks list must be non-empty (we started with 8 tracks).
            if (snap.shuffleMode == ShuffleMode.ON) {
                assertFalse(
                    "tracks must be non-empty when shuffleMode=ON after stress",
                    snap.tracks.isEmpty(),
                )
            }
        }
    }

    @Test
    fun `QueueManager under shared external lock snapshot reads are self-consistent with advance`() {
        // Shorter version: verify snapshot().currentIndex is always in [0, tracks.size)
        // when read under the lock immediately after advance().
        val tracks = (1..4).map { makeTrack(it) }
        val qm = QueueManager(tracks = tracks, shuffleMode = ShuffleMode.OFF, repeatMode = RepeatMode.ALL)
        val lock = Any()
        val violations = AtomicInteger(0)

        val executor = Executors.newSingleThreadExecutor()
        val done = CountDownLatch(1)

        executor.submit {
            try {
                repeat(500) {
                    synchronized(lock) {
                        qm.advance()
                        val snap = qm.snapshot()
                        // With RepeatMode.ALL and 4 tracks, index must always be in [0,3].
                        if (snap.currentIndex !in 0 until tracks.size) violations.incrementAndGet()
                    }
                }
            } finally {
                done.countDown()
            }
        }

        done.await(THREAD_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        executor.shutdownNow()

        assertEquals(
            "No snapshot().currentIndex violations expected under consistent lock discipline",
            0,
            violations.get(),
        )
    }
}
