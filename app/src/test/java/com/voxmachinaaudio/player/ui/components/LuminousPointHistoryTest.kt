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

package com.voxmachinaaudio.player.ui.components

import com.voxmachinaaudio.player.audio.luminous.LuminousRingFormat
import com.voxmachinaaudio.player.data.lyrics.MainSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Rite of the Luminous Immersion, G3 -- the stage's point history ([LuminousPointHistory]) and the rules of the
 * stage source that feed it (invariant P13).
 *
 * What runs. The history class is exercised directly (plain JVM). The stage composable itself cannot be driven in
 * this source set: it has no Compose test dependency (`app/build.gradle.kts` wires `ui-test-junit4` to
 * `androidTest` only; the repo's own JVM Compose precedents say so), so the clearing rules, the single draw call
 * and the polling gate are pinned STRUCTURALLY against `LuminousStage.kt` and say so. The one allocation claim has
 * both a structural pin and a counted assertion (below).
 *
 * Attestations are per test (`Doctrine/test_attestation_charter.md`, TA1 / TA2 / TA3).
 */
class LuminousPointHistoryTest {

    private fun String.lf() = replace("\r\n", "\n")

    /** The i-th appended point's data, derived so a read can be checked against it. */
    private fun endOf(i: Int) = (i + 1) * 1008L
    private fun maxOf(i: Int) = (i % 7) / 10f
    private fun minOf(i: Int) = -(i % 5) / 10f

    private fun LuminousPointHistory.fill(from: Int, until: Int) {
        for (i in from until until) append(endOf(i), minOf(i), maxOf(i))
    }

    /**
     * TA1 (what tested): a new history is empty; after `append` of three points `size` is 3 and `endAt/minAt/maxAt`
     *   return them oldest first; `clear()` empties it and a following append is read at index 0.
     * TA2 (user-observable): after an epoch change the stage restarts its trace from nothing; no point of the old
     *   track is read again.
     * TA3 (semantics): section 5.4 ("a reader never draws across an epoch" is by clearing the history). NOT covered:
     *   WHEN the stage clears (the structural pin below).
     */
    @Test
    fun appendReadAndClear() {
        val h = LuminousPointHistory()
        assertEquals(0, h.size)
        h.fill(0, 3)
        assertEquals(3, h.size)
        for (k in 0 until 3) {
            assertEquals(endOf(k), h.endAt(k))
            assertEquals(minOf(k), h.minAt(k), 0f)
            assertEquals(maxOf(k), h.maxAt(k), 0f)
        }
        h.clear()
        assertEquals(0, h.size)
        h.append(5L, -0.5f, 0.5f)
        assertEquals(1, h.size)
        assertEquals(5L, h.endAt(0))
    }

    /**
     * TA1 (what tested): the default capacity is the ring's own `RING_CAPACITY` (16384, 2.048 s; it was 8192 before the
     *   G3 fix pass); filling it exactly keeps all points in order; appending 37 more drops the OLDEST 37 (size
     *   stays at capacity, `endAt(0)` is the 38th point's, the newest is the last), and every read across the physical
     *   wrap of the ring returns the point with the expected end, min and max in strict order; after a further whole
     *   lap the order still holds.
     * TA2 (user-observable): a long-running stage (a lead of a second, then hours) never draws a point out of
     *   order or a stale one after the buffer wraps.
     * TA3 (semantics): the history's contract (capacity is the most the native ring can hold ahead of the heard
     *   position, so the history is never the narrower vessel; at capacity the oldest is overwritten). The pin keeps
     *   its intent (wrap correctness at the capacity) and follows the new figure. NOT covered: a lead longer than
     *   the ring (the ring laps, and `lapped` clears the history; a stage matter, pinned in the stage test).
     */
    @Test
    fun wrapsCorrectlyAtTheRingCapacity() {
        val cap = LuminousPointHistory.DEFAULT_CAPACITY
        assertEquals("the history is as wide as the ring", LuminousRingFormat.RING_CAPACITY, cap)
        assertEquals(16384, cap)
        val h = LuminousPointHistory()
        h.fill(0, cap)
        assertEquals(cap, h.size)
        assertEquals(endOf(0), h.endAt(0))
        assertEquals(endOf(cap - 1), h.endAt(cap - 1))

        h.fill(cap, cap + 37)
        assertEquals("size holds at capacity", cap, h.size)
        assertEquals("the 37 oldest are gone", endOf(37), h.endAt(0))
        assertEquals(endOf(cap + 36), h.endAt(cap - 1))
        for (k in 0 until cap) {
            val i = k + 37
            assertEquals("end at $k", endOf(i), h.endAt(k))
            assertEquals("min at $k", minOf(i), h.minAt(k), 0f)
            assertEquals("max at $k", maxOf(i), h.maxAt(k), 0f)
        }

        h.fill(cap + 37, 2 * cap + 37)
        assertEquals(cap, h.size)
        for (k in 0 until cap) assertEquals(endOf(k + cap + 37), h.endAt(k))
    }

    /**
     * TA1 (what tested): 500 points whose ends are 1008, 2016, ... are appended; the content clock stands
     *   between point 399's end and point 400's (`contentStamp = end(399) + 504`). `trimToWindow(contentStamp, 168)`
     *   returns 168 heard points; the 168th heard point (index 167) is the one ending at the clock's last heard
     *   end, the oldest kept is point 232 (400 - 168), and the 100 points AHEAD of the clock are kept after it
     *   untouched (size 268, `endAt(168)` = end(400)). A clock exactly ON a point's end counts that point as
     *   heard. With fewer heard points than the window nothing is dropped and the count is the heard count; with
     *   the clock before every point the count is 0 and nothing is dropped. The same on a history that has
     *   wrapped (20000 appended into 16384).
     * TA2 (user-observable): the 21 ms picture drawn is exactly the 168 points the listener's ear has reached,
     *   ending at what is sounding now; the points still in flight to the DAC wait their turn and never draw early.
     * TA3 (semantics): P13 ("168 points of 1/8 ms ... ending at the content stamp"); section 5.4 (trails from the
     *   reader's own history). NOT covered: the clock's own placement (`LuminousContentClockPlacementTest`).
     */
    @Test
    fun theWindowOf168EndsAtTheContentStamp() {
        assertEquals(168L, LuminousRingFormat.SCREEN_POINTS)
        assertEquals("one point is 1/8 ms", 125L, LuminousRingFormat.SLICE_MICROS)
        assertEquals("the window is the 21 ms screen of 1/8 ms points", LuminousRingFormat.SCREEN_MILLIS * 1000L, LuminousRingFormat.SCREEN_POINTS * LuminousRingFormat.SLICE_MICROS)

        val h = LuminousPointHistory()
        h.fill(0, 500)
        val heard = h.trimToWindow(endOf(399) + 504.0, 168)
        assertEquals(168, heard)
        assertEquals(268, h.size)
        assertEquals("oldest kept is point 232", endOf(232), h.endAt(0))
        assertEquals("the window's last point ends at the clock", endOf(399), h.endAt(167))
        assertEquals("points ahead of the clock are kept", endOf(400), h.endAt(168))
        assertEquals(endOf(499), h.endAt(267))
        assertTrue("every window point has ended at or before the clock", (0 until heard).all { h.endAt(it) <= endOf(399) + 504.0 })

        // A clock exactly on an end stamp: that point is heard (at or before).
        val on = LuminousPointHistory().apply { fill(0, 500) }
        assertEquals(168, on.trimToWindow(endOf(399).toDouble(), 168))
        assertEquals(endOf(399), on.endAt(167))
        val before = LuminousPointHistory().apply { fill(0, 500) }
        assertEquals("a clock one stamp short of an end does not hear that point", 168, before.trimToWindow(endOf(399) - 1.0, 168))
        assertEquals(endOf(398), before.endAt(167))

        // Fewer heard than the window: nothing dropped.
        val few = LuminousPointHistory().apply { fill(0, 500) }
        assertEquals(100, few.trimToWindow(endOf(99).toDouble(), 168))
        assertEquals(500, few.size)
        assertEquals(endOf(0), few.endAt(0))
        // The clock before everything: none heard, none dropped.
        val none = LuminousPointHistory().apply { fill(0, 500) }
        assertEquals(0, none.trimToWindow(0.0, 168))
        assertEquals(500, none.size)

        // The same on a wrapped history.
        val wrapped = LuminousPointHistory()
        wrapped.fill(0, 20000)
        val clock = endOf(19500) + 1.0
        assertEquals(168, wrapped.trimToWindow(clock, 168))
        val oldestKept = 19500 - 168 + 1
        assertEquals(endOf(oldestKept), wrapped.endAt(0))
        assertEquals(endOf(19500), wrapped.endAt(167))
        assertEquals(endOf(19501), wrapped.endAt(168))
        assertEquals(20000 - oldestKept, wrapped.size)
    }

    /**
     * TA1 (V9): the pinned 3-argument `append(end, min, max)` still exists and writes ZEROS for the additive fields and
     *   `isPcm = false`: on a fresh history, and on a recycled slot (a capacity-4 history filled with non-zero fields then
     *   overwritten by 3-argument appends: no old side energy, frame count, crossing count or flag survives). The pinned
     *   API (`maxAt`, `minAt`, `endAt`, `trimToWindow`, `clear`, the default capacity) is unchanged.
     * TA3 (semantics): V9 "the pinned API is kept".
     */
    @Test
    fun theThreeArgumentAppendWritesZerosAndNotPcm() {
        val fresh = LuminousPointHistory()
        fresh.append(7L, -0.5f, 0.25f)
        assertEquals(7L, fresh.endAt(0))
        assertEquals(-0.5f, fresh.minAt(0), 0f)
        assertEquals(0.25f, fresh.maxAt(0), 0f)
        assertEquals(0f, fresh.sideSqAt(0), 0f)
        assertEquals(0, fresh.framesAt(0))
        assertEquals(0, fresh.zeroCrossAt(0))
        assertEquals(0, fresh.fullScaleAt(0))
        assertFalse(fresh.isPcmAt(0))
        assertEquals(LuminousRingFormat.RING_CAPACITY, LuminousPointHistory.DEFAULT_CAPACITY)

        val small = LuminousPointHistory(4)
        for (i in 1..4) small.append(i * 10L, -1f, 1f, 9f, 6, 5, 3, true)
        small.append(50L, 0f, 0.5f)
        small.append(60L, 0f, 0.6f)
        assertEquals(4, small.size)
        assertEquals(30L, small.endAt(0))
        for (k in 2 until 4) {
            assertEquals(0f, small.sideSqAt(k), 0f)
            assertEquals(0, small.framesAt(k))
            assertEquals(0, small.zeroCrossAt(k))
            assertEquals(0, small.fullScaleAt(k))
            assertFalse("slot $k reused: not PCM", small.isPcmAt(k))
        }
        for (k in 0 until 2) {
            assertEquals("the survivors keep theirs", 9f, small.sideSqAt(k), 0f)
            assertTrue(small.isPcmAt(k))
        }
    }

    /**
     * TA1 (V9): at the DEFAULT capacity (the ring's 16384 points) the structure wraps: after 20000 eight-field appends
     *   the history holds the newest 16384, and EVERY field of EVERY point is the one its end stamp says (index-aligned
     *   through the wrap); a trim to a 168-point window keeps the newest 168 heard with every field aligned; `clear` and a
     *   re-fill start from index 0 again.
     * TA3 (semantics): V9 "append, trim and clear cannot desync".
     */
    @Test
    fun everyFieldStaysAlignedThroughTheRingsOwnWrap() {
        val h = LuminousPointHistory()
        fun add(id: Int) = h.append(id * 10L, -id.toFloat(), id.toFloat(), id * 0.5f, 100 + id % 50, id % 9, id % 4, id % 3 != 0)
        fun check(why: String) {
            for (k in 0 until h.size) {
                val id = (h.endAt(k) / 10L).toInt()
                assertEquals("$why min $k", -id.toFloat(), h.minAt(k), 0f)
                assertEquals("$why max $k", id.toFloat(), h.maxAt(k), 0f)
                assertEquals("$why side $k", id * 0.5f, h.sideSqAt(k), 0f)
                assertEquals("$why frames $k", 100 + id % 50, h.framesAt(k))
                assertEquals("$why zc $k", id % 9, h.zeroCrossAt(k))
                assertEquals("$why fs $k", id % 4, h.fullScaleAt(k))
                assertEquals("$why pcm $k", id % 3 != 0, h.isPcmAt(k))
            }
        }
        for (id in 1..20_000) add(id)
        assertEquals(16_384, h.size)
        assertEquals(20_000 - 16_384 + 1, (h.endAt(0) / 10L).toInt())
        assertEquals(20_000, (h.endAt(h.size - 1) / 10L).toInt())
        check("wrapped")
        val heard = h.trimToWindow(19_990 * 10.0, 168)
        assertEquals(168, heard)
        assertEquals(19_990 - 167, (h.endAt(0) / 10L).toInt() + 0)
        assertEquals(20_000 - (19_990 - 167) + 1, h.size)
        check("trimmed")
        h.clear()
        assertEquals(0, h.size)
        for (id in 1..3) add(id)
        assertEquals(1, (h.endAt(0) / 10L).toInt())
        check("refilled")
    }

    /**
     * TA1 (what tested): (counted) after a warm-up, 50 000 frames of the stage's own per-frame history work (one
     *   eight-field `append`, one `trimToWindow` with the 168-point window, and a read of every field of every window point) allocate at most 64 KiB on the calling thread in total (one object per frame would be
     *   over 800 KiB), measured with the JVM's per-thread allocation counter; the assertion is skipped on a JVM that
     *   does not expose it. (structural) the class body of [LuminousPointHistory] allocates nothing outside its
     *   three field initialisers: no collection, array constructor, lambda or boxing token in any member.
     * TA2 (user-observable): the stage adds no garbage-collection stutter at 120 frames a second.
     * TA3 (semantics): P13 ("no per-frame allocation in stage code"). NOT covered: allocation by the Compose
     *   runtime, the Canvas, the reader's one small `Presentation` per poll (G1 code, docketed), or the stage's
     *   own composable body, which is covered only by the structural pin in `stageSource_pinsTheClearingPollingAndDrawRules` below.
     */
    @Test
    fun theHistoryAllocatesNothingPerFrame() {
        val src = MainSource.read("ui/components/LuminousStage.kt").lf()
        val body = src.substringAfter("internal class LuminousPointHistory(").substringBefore("private class StageTicker(")
        val members = body.substringAfter("private var head = 0").lines()
            .filter { !it.trim().startsWith("*") && !it.trim().startsWith("/*") && !it.trim().startsWith("//") }.joinToString("\n")
        for (token in listOf("listOf(", "mutableListOf(", "arrayOf(", "ArrayList", "FloatArray(", "LongArray(", "IntArray(", "BooleanArray(", "toList(", ".map {", "Pair(", "->", "lazy", "by ")) {
            assertFalse("history member code must not contain $token", members.contains(token))
        }
        // G4b folded the additive fields in: eight arrays by type (1 Long, 3 Float, 3 Int, 1 Boolean), each allocated once
        // in an initialiser, and ONE head and ONE size serve them all.
        assertEquals("one Long array", 1, Regex("""LongArray\(capacity\)""").findAll(body).count())
        assertEquals("three Float arrays", 3, Regex("""FloatArray\(capacity\)""").findAll(body).count())
        assertEquals("three Int arrays", 3, Regex("""IntArray\(capacity\)""").findAll(body).count())
        assertEquals("one Boolean array", 1, Regex("""BooleanArray\(capacity\)""").findAll(body).count())
        assertEquals("every array is an initialiser, none is built in a member", 8, Regex("""private val \w+ = (Long|Float|Int|Boolean)Array\(capacity\)""").findAll(body).count())
        assertEquals("one head", 1, Regex("""private var head""").findAll(body).count())

        val bean = java.lang.management.ManagementFactory.getThreadMXBean()
        val sun = bean as? com.sun.management.ThreadMXBean
        assumeTrue("the JVM exposes per-thread allocation counters", sun != null && sun.isThreadAllocatedMemorySupported)
        sun!!.isThreadAllocatedMemoryEnabled = true
        val id = Thread.currentThread().id
        val h = LuminousPointHistory()
        var sink = 0f
        fun frame(i: Int) {
            h.append(endOf(i), minOf(i), maxOf(i), 0.5f, 6, i and 7, i and 3, (i and 1) == 0)
            val heard = h.trimToWindow(endOf(i) + 1.0, 168)
            for (k in 0 until heard) {
                sink += h.minAt(k) + h.maxAt(k) + h.endAt(k) + h.sideSqAt(k) + h.framesAt(k) + h.zeroCrossAt(k) + h.fullScaleAt(k)
                if (h.isPcmAt(k)) sink += 1f
            }
        }
        for (i in 0 until 5_000) frame(i)    // warm up (JIT, class loading)
        val before = sun.getThreadAllocatedBytes(id)
        for (i in 5_000 until 55_000) frame(i)
        val after = sun.getThreadAllocatedBytes(id)
        assertTrue("sink is used so the loop is not dead code ($sink)", sink != Float.MAX_VALUE)
        assertTrue("allocated ${after - before} bytes over 50 000 frames", after - before <= 64 * 1024)
    }

    /**
     * TA1 (what tested): the source of `LuminousStage.kt` (structural; the composable cannot run in this source
     *   set; the per-frame logic is run by `LuminousStageTickerTest` and `LuminousStageLookTest`), RE-PINNED at G4a:
     *   (1) the history is cleared in `LuminousFeed.poll` (`LuminousFeed.kt`; `StageTicker.onFrame` delegates to
     *   it since the Rite of the Sounding Line G1) under exactly `!frame.ok || !frame.owned ||
     *   frame.epochChanged || frame.lapped`, and the clear is one line (no second `history.clear()` in `poll`);
     *   (2) the effect is keyed on `running` and `started`, returns before the loop when either is false, and calls
     *   `reader.reset()` before the loop; (3) the loop is `withFrameNanos(ticker.frameCallback)`, the STORED callback,
     *   the reader is polled exactly once, inside `LuminousFeed.poll`, which `onFrame` calls and only that callback calls `onFrame`; (4) `started` follows the
     *   host lifecycle; (5) NO `RenderEffect`/`renderEffect`, no `Modifier.blur`, no animated radius or alpha
     *   (`animate*AsState`, `Animatable`, `infiniteRepeatable`) in the stage or in `LuminousEffects.kt`; the three bloom
     *   layers take their radius from the FIXED `LUMINOUS_BLOOM_RADIUS_DP` array (2, 5, 12 dp), and the only
     *   RenderEffect in the path is built by `blurredAlphaLayer(Float, Float)` inside `remember(blurRadiusPx)`;
     *   (6) the allocation-free per-frame code (`onFrame`, `appendPoint`, `stepLook`, and the draw lambdas of the
     *   stage, located by their markers) contains no allocating token; (7) the thread's height is linear (the strand's
     *   `hi = c - max * h`, `lo = c - min * h`, centre their mean (G4a cure: the L10 envelope)) and the stage file itself has no transcendental function; (8) the picture is derived
     *   per tick: `windowCount` and `drawLine` are assigned in BOTH arms of the placed-and-playing test, and no
     *   starvation flag exists to latch; (9) the window is the format's 168 points; (10) both channels (R-c):
     *   `entryChannels(i) >= 2` appends the envelope, else the left channel.
     * TA2 (user-observable): the stage draws only while it is shown and the app is in front, clears with the track,
     *   never joins two songs, a stall while playing keeps the picture, a signal on one channel is drawn, and the
     *   glow never breathes by an animated blur nor allocates per frame.
     * TA3 (semantics): P13 and L9, K5 and K10 (G4a), section 5.2 U10, R-c. WHAT CHANGED against G3 and WHY: G3's
     *   "exactly one `drawLines(` and no other draw primitive, no blur, no Brush, no BlendMode, no graphicsLayer" is
     *   SUPERSEDED BY DESIGN (the G4a effect stack draws through the painter, by `BlendMode.PLUS`, bloom layers and
     *   a `DstIn` lit mask); it is replaced by the K5 pin (no animated blur, no per-frame renderEffect, fixed radii)
     *   and by the per-frame allocation pin on the new code. "Linear height" moved from the stage's own draw line
     *   (`mid - history.maxAt(j)...`) to the strand's compute line in `LuminousLight.kt`. The hot-code token pin now
     *   covers `onFrame`/`appendPoint`/`stepLook` and the draw lambdas instead of the G3 Canvas lambda. The clear,
     *   poll, lifecycle, both-channel and derive-per-tick rules stand unchanged. NOT covered: the effect and the
     *   Canvas under a real frame clock (a device matter), the Canvas pixels, and the painter's own draw code
     *   (`EmblemPainter` draws with preallocated paints by construction; its allocation is a device-leg profile).
     */
    @Test
    fun stageSource_pinsTheClearingPollingAndDrawRules() {
        fun code(of: String) = of.lf().lines().filter { !it.trim().startsWith("//") && !it.trim().startsWith("*") && !it.trim().startsWith("/*") }.joinToString("\n")
        val code = code(MainSource.read("ui/components/LuminousStage.kt"))
        val feedCode = code(MainSource.read("ui/components/LuminousFeed.kt"))   // the feed's half of the old ticker (Sounding Line G1)
        val effects = code(MainSource.read("ui/components/LuminousEffects.kt"))
        val light = code(MainSource.read("ui/components/LuminousLight.kt"))
        val blurSrc = MainSource.read("ui/components/AmbientStyleBlur.kt").lf()

        // (1) the single-line clear on an epoch change.
        assertEquals(
            1,
            Regex(Regex.escape("if (!frame.ok || !frame.owned || frame.epochChanged || frame.lapped) history.clear()")).findAll(feedCode).count(),
        )
        assertEquals("and the stage file holds no such clear", 0, Regex(Regex.escape("frame.epochChanged || frame.lapped) history.clear()")).findAll(code).count())
        val stageOnFrame = code.substringAfter("private fun onFrame(frameNs: Long) {").substringBefore("    private var seekAge")
        val onFrame = feedCode.substringAfter("fun poll(frameNs: Long) {").substringBefore("private fun appendPoint(")   // the feed's poll: the old onFrame derivation
        assertEquals("the clear is one line in the feed's poll", 1, Regex("""history\.clear\(\)""").findAll(onFrame).count())
        // G4b: the clear is bracketed by `hadPoints` and the trails' own reset (the history's additive fields went with it).
        val flat = onFrame.replace(Regex("""\s+"""), " ")
        val hadAt = onFrame.indexOf("val hadPoints = history.size > 0")
        val clearAt = onFrame.indexOf("history.clear()")
        val resetAt = flat.indexOf("if (hadPoints && history.size == 0) heard = 0")
        assertTrue("hadPoints is read before the clear", hadAt in 0 until clearAt)
        assertTrue("the trails follow the clear", resetAt > flat.indexOf("history.clear()"))

        // (2)(3)(4) polling only while shown and STARTED.
        val effect = code.substringAfter("LaunchedEffect(running, started) {").substringBefore("    Box(")
        assertTrue(effect.contains("if (!running || !started) return@LaunchedEffect"))
        assertTrue("reset precedes the loop", effect.indexOf("reader.reset()") in 1 until effect.indexOf("while (true)"))
        assertTrue("the guard precedes reset", effect.indexOf("return@LaunchedEffect") < effect.indexOf("reader.reset()"))
        assertEquals("the loop hands the STORED callback", 1, Regex(Regex.escape("withFrameNanos(ticker.frameCallback)")).findAll(code).count())
        assertEquals("no other frame wait in the file", 1, Regex("""withFrameNanos""").findAll(code.replace("import androidx.compose.runtime.withFrameNanos", "")).count())
        assertTrue(code.contains("val frameCallback: (Long) -> Unit = { frameNs -> onFrame(frameNs) }"))
        assertEquals("onFrame is called only by the stored callback", 1, Regex("""\bonFrame\(frameNs\)""").findAll(code).count())
        assertEquals("the reader is polled once, in the feed's poll", 1, Regex("""reader\.poll\(""").findAll(feedCode).count())
        assertEquals("the stage itself never polls the reader", 0, Regex("""reader\.poll\(""").findAll(code).count())
        assertTrue(feedCode.indexOf("fun poll(frameNs: Long) {") < feedCode.indexOf("reader.poll(frameNs)"))
        assertTrue("the stage's onFrame hands the frame time to the feed's poll and steps the look", stageOnFrame.contains("feed.poll(frameNs)") && stageOnFrame.contains("stepLook(frameNs, feed.frame, feed.playing, feed.live)"))
        assertEquals("no sleeping in the stage, and one delay: C4's floor settle, never the frame loop", listOf("delay(FLOOR_SETTLE_MS)"), Regex("""\bdelay\([^)]*\)|Thread\.sleep""").findAll(code).map { it.value }.toList())
        assertTrue("that delay is the floor effect's, after its first measurement", code.contains("if (!metal.floorPx.isInfinite()) delay(FLOOR_SETTLE_MS)"))
        // G4b: the one `LaunchedEffect(Unit)` is a one-shot (no loop, no wait): the first entry's look onto the ticker.
        assertEquals("one keyless effect, and it is the one-shot look install", 1, Regex("""LaunchedEffect\(Unit\)""").findAll(code).count())
        assertTrue(code.contains("LaunchedEffect(Unit) { ticker.useLook(metal.current.look, metal.displayed) }"))
        assertTrue(code.contains("LuminousMetalHolder(variant, lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))"))
        // R27 + the ON_START cure: ON_START sets `started` AND counts the start (`startCount`), which keys the render effects.
        val onStart = code.substringAfter("Lifecycle.Event.ON_START -> {").substringBefore("}")
        assertTrue(onStart.contains("started = true") && onStart.contains("startCount++"))
        // G5 (R27): ON_STOP still clears `started`, and now also releases both renderers' metal (see LuminousRenderLifecycleProofTest).
        val onStop = code.substringAfter("Lifecycle.Event.ON_STOP -> {").substringBefore("}")
        assertTrue(onStop.contains("started = false") && onStop.contains("holder.release()"))

        // (5) K5: no render effect built in the frame path, no animated blur radius, fixed bloom radii. The stage's two arrival
        // fades (R45) and the lit cover's crossfade (R55) animate an ALPHA only; nothing animates a blur radius.
        val cogSrc = code(MainSource.read("ui/components/LuminousFilamentCog.kt"))
        val threadSrc = code(MainSource.read("ui/components/LuminousThread.kt"))
        val variantSrc = code(MainSource.read("ui/components/LuminousVariant.kt"))
        val banned = listOf("RenderEffect", "renderEffect", "Modifier.blur(", "animateDpAsState", "animateFloat(", "infiniteRepeatable", "rememberInfiniteTransition", "updateTransition")
        for ((name, src) in listOf("LuminousStage" to code, "LuminousEffects" to effects, "LuminousFilamentCog" to cogSrc, "LuminousThread" to threadSrc, "LuminousVariant" to variantSrc)) {
            for (token in banned) assertFalse("no $token in $name", src.contains(token))
        }
        assertEquals("the stage animates only the two arrival alphas", 2, Regex("""animateFloatAsState\(""").findAll(code).count())
        assertEquals("the lit background animates only its cover crossfade", 1, Regex("""\bAnimatable\(""").findAll(effects).count())
        assertEquals("three fixed bloom radii", 1, Regex("""floatArrayOf\(2f, 5f, 12f\)""").findAll(effects).count())
        assertTrue("the stage draws the three bloom layers from the trails", Regex("""TrailLayer\.BLOOM_FINE[\s\S]*TrailLayer\.BLOOM_MID[\s\S]*TrailLayer\.BLOOM_WIDE""").containsMatchIn(code))
        // G5 (R30): the lit cover's blur is a remembered dp-to-px constant, the mask's sigma a fraction of the box's own short side (no device configuration).
        assertTrue("the lit blurs are px constants", effects.contains("remember(density) { with(density) { LIT_COVER_BLUR_DP.dp.toPx() } }") &&
            effects.contains("min(box.width, box.height) * MASK_BLUR_FRACTION") && !effects.contains("LocalConfiguration"))

        // (6) K10: no allocating token in the per-frame step and draw code.
        val appendPoint = feedCode.substringAfter("private fun appendPoint(frame: LuminousRingReader.Frame, i: Int) {").substringBefore("private companion object")
        val stepLook = code.substringAfter("private fun stepLook(frameNs: Long, frame: LuminousRingReader.Frame, playing: Boolean, live: Boolean) {").substringBefore("\n    }\n}")
        val drawLambdas = code.substringAfter("light.stageRootY = p.y").substringBefore("internal fun drawHushAndGrain")
        assertTrue("markers found", onFrame.length > 200 && stageOnFrame.length > 50 && appendPoint.length > 200 && stepLook.length > 200 && drawLambdas.length > 200)
        // G4a cure pass: the gestures' frame step and the markers' per-tick derivation are per-frame code too.
        val gesturesSrc = code(MainSource.read("ui/components/LuminousGestures.kt"))
        val gesturesStep = gesturesSrc.substringAfter("    fun <G : StageGeometry> step(").substringBefore("    private fun <G : StageGeometry> startWhip")
        val markersTick = code(MainSource.read("ui/components/LuminousSurgeMarkers.kt")).substringAfter("    fun onTick(").substringBefore("    private fun fromDelta")
        assertTrue("gesture and marker markers found", gesturesStep.length > 300 && markersTick.length > 300)
        for ((where, hot) in listOf("the feed's poll" to onFrame, "the stage's onFrame" to stageOnFrame, "appendPoint" to appendPoint, "stepLook" to stepLook, "the draw lambdas" to drawLambdas, "LuminousGestures.step" to gesturesStep, "SurgeMarkers.onTick" to markersTick)) {
            for (token in listOf("FloatArray(", "LongArray(", "IntArray(", "BooleanArray(", "arrayOf(", "floatArrayOf(", "listOf(", "mutableListOf(", "ArrayList", "Path()", "Paint()", "RadialGradient(", "LinearGradient(", "Bitmap.create", ".map {", ".filter {", ".toList(", "String.format", "\"", "withFrameNanos")) {
                assertFalse("$where contains no $token", hot.contains(token))
            }
            assertFalse("$where constructs no Color, Offset, Rect, RectF or Size", Regex("""(?<![A-Za-z])(Color|Offset|Rect|RectF|Size)\(""").containsMatchIn(hot))
        }

        // (6b) K10, G4b: the new renderers' per-frame code allocates nothing either (their constructors and the cog's
        // one-off prerender build paints, shaders and bitmaps; a frame builds none).
        val hotTokens = listOf("FloatArray(", "LongArray(", "IntArray(", "BooleanArray(", "arrayOf(", "floatArrayOf(", "intArrayOf(", "listOf(", "mutableListOf(", "ArrayList", "Path()", "Paint()", "Paint(", "RadialGradient(", "LinearGradient(", "Bitmap.create", "extractAlpha", "ColorFilter", ".map {", ".filter {", ".toList(", "String.format", "withFrameNanos", "RenderEffect", "\"")
        val cogHot = mapOf(
            "FilamentGeometry" to cogSrc.substringAfter("    override fun x(u: Float): Float = width * (-0.01f + 1.02f * u)").substringBefore("    override val boreArea"),
            "CogSparkThrower.spawn" to cogSrc.substringAfter("    override fun spawn(v: Float, g: FilamentGeometry, field: SparkField) {").substringBefore("    companion object"),
            "FilamentCogPainter (drawCog, drawFarCogs, drawSparks; the constructor's paints are one-off)" to cogSrc.substringAfter("    fun drawCog(canvas: Canvas, g: FilamentGeometry, metal: CogMetal, light: LuminousLight, arrival: Float = 1f) {").substringBefore("    companion object"),
            "FilamentCogRenderer draws" to cogSrc.substringAfter("    fun drawCog(canvas: Canvas, light: LuminousLight, arrival: Float = 1f) {").substringBefore("@Composable"),
            "FilamentCogLayers" to cogSrc.substringAfter("internal fun FilamentCogLayers("),
            "LuminousThreadPainter" to threadSrc.substringAfter("    fun drawTrails(canvas: Canvas, ring: LuminousTrailRing, light: LuminousLight, layer: TrailLayer) {").substringBefore("    private companion object"),
        )
        for ((where, hot) in cogHot) {
            assertTrue("$where found", hot.length > 150)
            for (token in hotTokens) assertFalse("$where contains no $token", hot.contains(token))
            assertFalse("$where constructs no Color, Offset, Rect, RectF or Size", Regex("""(?<![A-Za-z])(Color|Offset|Rect|RectF|Size)\(""").containsMatchIn(hot))
        }
        // The variant enum is read, never built, in a frame: no allocating token (its labels are the file's only strings).
        for (token in hotTokens.filter { it != "\"" }) assertFalse("LuminousVariant contains no $token", variantSrc.contains(token))

        // (6c) V2 + R13 (pre-warm, then swap), G4b: the swap changes the renderer only, and the incoming set lands BEFORE the
        // flip. The polling effect is NOT keyed on the renderer or the variant and never mentions them; the ticker and the
        // history are unkeyed; the reader is reset in that one effect and nowhere else; the swap effect resets and clears
        // nothing; both renderers live for the stage's life.
        assertEquals(1, Regex("""LaunchedEffect\(running, started\)""").findAll(code).count())
        assertFalse("the polling effect has no other key", code.contains("LaunchedEffect(running, started,"))
        assertFalse("the polling effect knows no renderer", effect.contains("renderer") || effect.contains("variant") || effect.contains("useLook") || effect.contains("displayed"))
        assertTrue(code.contains("val history = remember { LuminousPointHistory() }"))
        assertTrue(code.contains("val ticker = remember { StageTicker(reader, history, enginePlayingNow, light, signals, metal.current.look) }"))
        assertTrue("both renderers are held by the holder, for the screen's life (R44; it was the stage's life)", code.contains("    val emblem = EmblemRenderer()") && code.contains("    val cog = FilamentCogRenderer()"))
        assertEquals("the reader is reset in the polling effect alone", 1, Regex("""reader\.reset\(\)""").findAll(code).count())
        assertEquals("the picture is reset in the polling effect alone", 1, Regex("""ticker\.resetPicture\(\)""").findAll(code).count())
        assertFalse("no renderer-keyed effects remain", code.contains("LaunchedEffect(renderer") || code.contains("DisposableEffect(renderer") || code.contains("LaunchedEffect(holder.layoutStamp, renderer"))

        // R13 + G5 (R27, F1): the swap effect is keyed (variant, layoutStamp, startCount) and runs fit, prerender, useLook, flip,
        // release, in that order, the flip only when the prerender landed; no metal is built while stopped.
        assertEquals(1, Regex("""LaunchedEffect\(variant, holder\.layoutStamp, holder\.startCount, holder\.floorStamp\) \{""").findAll(code).count())
        val swap = code.substringAfter("LaunchedEffect(variant, holder.layoutStamp, holder.startCount, holder.floorStamp) {").substringBefore("    LaunchedEffect(holder.layoutStamp, holder.startCount) {")   // (this `code` has its comments stripped: the next effect is the end)
        assertTrue("no metal while backgrounded", swap.contains("if (!holder.started) return@LaunchedEffect"))
        assertTrue(swap.length > 300)
        assertFalse("the swap effect resets nothing", swap.contains("reset") || swap.contains("clear"))
        assertTrue("a pick equal to what is displayed does nothing", swap.contains("if (variant == holder.displayed) return@LaunchedEffect"))
        val noSize = swap.substringAfter("if (holder.size[0] <= 0f) {").substringBefore("return@LaunchedEffect")
        // R44: the ticker belongs to the stage; the holder reaches it only through `landing`, in the step that flips the display.
        assertTrue("with no size yet the pick is shown at once", noSize.contains("holder.landing?.invoke(incoming, variant)") && noSize.contains("holder.displayed = variant"))
        val tryBlock = swap.substringAfter("        try {").substringBefore("        } finally {")
        val iLayout = tryBlock.indexOf("incoming.layout(holder.size[0], holder.size[1], holder.density, holder.marginPx, holder.floorPx)")
        val iPre = tryBlock.indexOf("incoming.prerender()")
        val iLook = tryBlock.indexOf("holder.landing?.invoke(incoming, variant)")
        val iFlip = tryBlock.indexOf("holder.displayed = variant")
        val iRel = tryBlock.indexOf("outgoing.release()")
        assertTrue("fit, prerender, useLook, flip, release in that order: $iLayout $iPre $iLook $iFlip $iRel", iLayout in 0 until iPre && iPre < iLook && iLook < iFlip && iFlip < iRel)
        assertEquals("the outgoing is released once, after the flip", 1, Regex("""outgoing\.release\(\)""").findAll(swap).count())
        val fin = swap.substringAfter("} finally {")
        // G5 (F1): the cleanup is a `discard` (frees an installed set, never supersedes the successor's render in flight).
        assertTrue("a never-displayed incoming renderer is discarded", fin.replace(Regex("""\s+"""), " ").contains("if (holder.displayed != variant) incoming.discard()"))
        assertFalse("and never released there", fin.contains("incoming.release()"))
        assertEquals("the ticker's useLook has two callers, both the stage's: the first entry and the landing", 2, Regex("""ticker\.useLook\(""").findAll(code).count())
        assertTrue(code.contains("metal.landing = { r, v -> ticker.useLook(r.look, v) }"))
        assertEquals("every flip of the display is paired with a landing in the same step: the no-size flip and the landed swap", 2, Regex("""holder\.landing\?\.invoke\(""").findAll(code).count())
        assertEquals("and the display is flipped in exactly those two places", 2, Regex("""holder\.displayed = variant""").findAll(code).count())
        assertTrue(code.contains("LaunchedEffect(Unit) { ticker.useLook(metal.current.look, metal.displayed) }"))
        val useLook = code.substringAfter("    fun useLook(next: StageLook<*>, variant: LuminousVariant) {").substringBefore("    fun resetPicture()")
        assertTrue(useLook.contains("light.selectVariant(variant)") && useLook.contains("next.resetSparks()") && useLook.contains("look = next") && useLook.contains("gestures.reset()"))
        assertTrue("the incoming thrower is reset BEFORE it is installed (D1)", useLook.indexOf("next.resetSparks()") < useLook.indexOf("look = next"))
        for (untouched in listOf("history", "reader", "markers", "colours", "resetTrails", "resetPicture", "everPlayed", "lastFrameNs")) {
            assertFalse("a swap never touches $untouched", useLook.contains(untouched))
        }
        // The displayed renderer's own prerender is keyed on the size and `started`; dispose releases BOTH renderers; and release
        // is called in exactly the places above and ON_STOP's pair (R27).
        // R44/R46: the displayed renderer's prerender (one effect, keyed on the size and the start count, run only while started).
        assertEquals(1, Regex("""LaunchedEffect\(holder\.layoutStamp, holder\.startCount\) \{\s+if \(!holder\.started\) return@LaunchedEffect\s+val r = holder\.current""").findAll(code).count())
        assertTrue("the holder is released when the screen leaves composition", code.replace(Regex("""\s+"""), " ").contains("DisposableEffect(holder) { onDispose { holder.release() } }"))
        assertEquals("release is called nowhere else: the outgoing, the holder's ON_STOP and dispose calls, the holder's own two", 5, Regex("""\.release\(\)""").findAll(code).count())

        // (7) the amplitude is linear.
        for (nonLinear in listOf("log(", "log10(", "ln(", "pow(", "sqrt(", "exp(", "tanh(", "sin(", "cos(")) {
            assertFalse("amplitude is linear: no $nonLinear in the stage", code.contains(nonLinear))
        }
        assertTrue("linear height: the band is the true max and min, the centre line their mean", light.contains("y[k] = c - 0.5f * (presentMin[k] + presentMax[k]) * h") &&
            light.contains("hi[k] = c - presentMax[k] * h") && light.contains("lo[k] = c - presentMin[k] * h"))

        // (10) R-c: both channels, a mono tap uses the left.
        // G4b: the append moved into `appendPoint` (ONE `history.append`, the folded eight-field form).
        assertTrue("the feed's poll appends through appendPoint", onFrame.contains("appendPoint(frame, i)"))
        assertEquals("one history.append in the whole feed", 1, Regex("""history\.append\(""").findAll(feedCode).count())
        assertEquals("and none in the stage file", 0, Regex("""history\.append\(""").findAll(code).count())
        assertEquals(1, Regex("""history\.append\(""").findAll(appendPoint).count())
        assertTrue(appendPoint.contains("val stereo = frame.entryChannels(i) >= 2"))
        assertTrue(
            "both channels' envelope, a mono tap's left",
            appendPoint.replace(Regex("""\s+"""), " ").contains(
                "history.append( frame.endStamp(i), if (stereo) minOf(frame.minL(i), frame.minR(i)) else frame.minL(i), if (stereo) maxOf(frame.maxL(i), frame.maxR(i)) else frame.maxL(i),",
            ),
        )
        assertTrue("full scale from the ring's FLAGS", appendPoint.contains("FLAG_FS_POS_L or LuminousRingFormat.FLAG_FS_POS_R") && appendPoint.contains("FLAG_FS_NEG_L or LuminousRingFormat.FLAG_FS_NEG_R"))
        assertTrue("PCM from the entry's mode", appendPoint.contains("frame.entryMode(i) == LuminousRingFormat.MODE_PCM"))

        // (8) derived per tick: both arms assign both fields.
        val tick = onFrame.substringAfter("if (live) {")
        val placedArm = tick.substringBefore("} else {")
        val flatArm = tick.substringAfter("} else {")
        assertTrue(placedArm.contains("windowCount = minOf(heard, WINDOW_POINTS)") && placedArm.contains("drawLine = false"))
        assertTrue(flatArm.contains("windowCount = 0") && flatArm.contains("drawLine = true"))
        assertFalse("starvation is derived per tick, there is no latch", Regex("""(?i)starv""").containsMatchIn(code) || Regex("""(?i)starv""").containsMatchIn(feedCode))
        assertTrue(onFrame.contains("val placed = frame.ok && frame.owned && !frame.contentStamp.isNaN()"))
        assertTrue(onFrame.contains("playing = enginePlaying.value()") && onFrame.contains("live = placed && playing"))

        // (9) the window.
        assertTrue(feedCode.contains("WINDOW_POINTS = LuminousRingFormat.SCREEN_POINTS.toInt()"))
        // The engine's playing truth is read once in the feed (one derivation, never two reads that could disagree).
        assertEquals("one enginePlaying.value() read in the feed", 1, Regex("""enginePlaying\.value\(\)""").findAll(feedCode).count())
    }
}
