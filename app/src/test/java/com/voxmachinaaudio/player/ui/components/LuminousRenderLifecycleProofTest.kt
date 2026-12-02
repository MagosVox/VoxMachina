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

import com.voxmachinaaudio.player.data.lyrics.MainSource
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/**
 * Rite of the Luminous Immersion, G5 cure (F1, F2, R27) -- the prerender lifecycle, RUN. The stage's composable cannot be
 * hosted on the JVM, so what is run is the CONTRACT the stage builds on, on the real renderers (Robolectric supplies the
 * Bitmaps) and on `prerenderOffThread`; the stage's own use of that contract is pinned structurally in the last test.
 *
 * TA1 (F1, swap cancelled and relaunched): `discard()` frees the installed set and NEVER bumps the epoch, so a successor
 *   whose render is already in flight still lands with metal (the render's result is `true` and the metal draws); the
 *   contrast, `release()`, supersedes the render in flight (`false`, no metal). A prerender that does not install (no
 *   layout yet; superseded by a release) returns false, which is what keeps the stage from flipping the display to a
 *   renderer without metal.
 * TA1 (F2): `prerenderOffThread` catches an `OutOfMemoryError` and returns null (the caller then keeps its metal), frees
 *   nothing it never got, and leaves the gate usable; renders are serialized by the process-wide `RenderGate` (eight
 *   concurrent renders never overlap, and a cancelled one releases the gate for the next).
 * TA1 (R27): `release()` (ON_STOP) frees the held set; a render in flight when it lands is freed and not installed
 *   (nothing leaks, and the result is false); a later `prerender()` (ON_START) installs a fresh set.
 * TA2: a swap that is cancelled, an out-of-memory render, or a trip to the background never leaves the Emblem or the cog
 *   without metal for longer than the next render, and never holds two sets.
 * TA3: F1, F2, R27. NOT covered: the composable's effect scheduling (a device matter); the OOM inside a real metal
 *   render (it cannot be injected without a production seam; `prerenderOffThread`'s catch is the proof and the
 *   renderers' `?: return false` before `metal = fresh` is pinned).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LuminousRenderLifecycleProofTest {

    private fun emblem() = EmblemRenderer(Random(1)).also { it.layout(200f, 100f, 1f, 5f) }
    private fun cog() = FilamentCogRenderer(Random(1)).also { it.layout(300f, 200f, 1f, 0f) }

    private fun held(r: StageRenderer): Any? = when (r) {
        is FilamentCogRenderer -> FilamentCogRenderer::class.java.getDeclaredField("metal").also { it.isAccessible = true }.get(r)
        is EmblemRenderer -> EmblemRenderer::class.java.getDeclaredField("metal").also { it.isAccessible = true }.get(r)
        else -> null
    }

    private val renderers: List<Pair<String, () -> StageRenderer>> = listOf("emblem" to ::emblem, "cog" to ::cog)

    @Test
    fun aDiscardNeverSupersedesARenderInFlight_aReleaseDoes() {
        for ((name, make) in renderers) {
            // The successor's render is in flight (epoch taken) when the cancelled swap's cleanup runs.
            val r = make()
            var landed: Boolean? = null
            runBlocking {
                val successor = launch(start = CoroutineStart.UNDISPATCHED) { landed = r.prerender() }
                r.discard()
                successor.join()
            }
            assertEquals("$name: the successor still lands", true, landed)
            assertNotNull("$name: and has metal", held(r))

            // A discard of an installed set frees it, and a re-render after it installs again.
            r.discard()
            assertNull("$name: discard frees", held(r))
            assertEquals("$name: a render after a discard installs", true, runBlocking { r.prerender() })
            assertNotNull(held(r))

            // The contrast: a release supersedes the render in flight.
            r.release()
            var superseded: Boolean? = null
            runBlocking {
                val job = launch(start = CoroutineStart.UNDISPATCHED) { superseded = r.prerender() }
                r.release()
                job.join()
            }
            assertEquals("$name: a release supersedes the render in flight", false, superseded)
            assertNull("$name: and nothing is installed", held(r))
        }
    }

    @Test
    fun aSwapCancelledAndRelaunchedMidRenderStillLandsWithMetal() {
        for ((name, make) in renderers) {
            val incoming = make()
            var flipped = false
            // The stage's swap, as the stage runs it: flip only on a landed render; clean up with discard, never release.
            suspend fun swap() {
                try {
                    if (incoming.prerender()) flipped = true
                } finally {
                    if (!flipped) incoming.discard()
                }
            }
            runBlocking {
                val first = launch(start = CoroutineStart.UNDISPATCHED) { swap() }
                first.cancelAndJoin()                   // the pick reversed / the size changed: the swap is cancelled mid-render
                assertFalse("$name: a cancelled swap does not flip", flipped)
                swap()                                  // relaunched
            }
            assertTrue("$name: the relaunched swap flips", flipped)
            assertNotNull("$name: with metal installed", held(incoming))
        }
    }

    @Test
    fun aPrerenderThatDoesNotInstallReportsFalse_soTheDisplayNeverFlips() {
        // No layout yet: nothing to render.
        assertEquals(false, runBlocking { EmblemRenderer(Random(1)).prerender() })
        assertEquals(false, runBlocking { FilamentCogRenderer(Random(1)).prerender() })
        // Superseded by a release while it rendered: the set is freed, and the answer is false.
        for ((name, make) in renderers) {
            val r = make()
            var result: Boolean? = null
            runBlocking {
                val job = launch(start = CoroutineStart.UNDISPATCHED) { result = r.prerender() }
                r.release()
                job.join()
            }
            assertEquals("$name: superseded", false, result)
            assertNull("$name: nothing held", held(r))
        }
    }

    @Test
    fun aBackgroundReleaseFreesTheSet_aStopMidRenderLeaksNothing_andAStartReRenders() {
        for ((name, make) in renderers) {
            val r = make()
            assertEquals(true, runBlocking { r.prerender() })
            assertNotNull(held(r))
            r.release()   // ON_STOP
            assertNull("$name: the set is freed on stop", held(r))
            assertEquals("$name: ON_START re-renders", true, runBlocking { r.prerender() })
            assertNotNull(held(r))

            // A stop while a render is in flight: freed, not installed, nothing left behind.
            r.release()
            var result: Boolean? = null
            runBlocking {
                val job = launch(start = CoroutineStart.UNDISPATCHED) { result = r.prerender() }
                r.release()   // ON_STOP lands mid-render
                job.join()
            }
            assertEquals(false, result)
            assertNull("$name: nothing installed behind the stop", held(r))
            assertEquals("$name: and the next start renders", true, runBlocking { r.prerender() })
            r.release()
        }
    }

    @Test
    fun anOutOfMemoryRenderReturnsNull_freesNothingItNeverGot_andLeavesTheGateUsable() {
        val freed = ArrayList<String>()
        val result = runBlocking { prerenderOffThread({ false }, { freed.add(it) }) { if (freed.size >= 0) throw OutOfMemoryError("test"); "never" } }
        assertNull("the caller is told nothing landed and keeps its metal", result)
        assertTrue("no set existed to free", freed.isEmpty())
        // The gate was released by the failure: the next render runs.
        assertEquals("next", runBlocking { prerenderOffThread({ false }, { freed.add(it) }) { "next" } })
    }

    @Test
    fun theRenderGateSerialisesRenders_andACancelledRenderReleasesIt() {
        val running = AtomicInteger()
        val peak = AtomicInteger()
        val done = AtomicInteger()
        runBlocking {
            val all = (0 until 8).map {
                async {
                    prerenderOffThread<String>({ false }, { }) {
                        val now = running.incrementAndGet()
                        peak.updateAndGet { p -> maxOf(p, now) }
                        Thread.sleep(25)
                        running.decrementAndGet()
                        done.incrementAndGet()
                        "set"
                    }
                }
            }
            all.awaitAll()
        }
        assertEquals(8, done.get())
        assertEquals("at most one render at a time", 1, peak.get())

        // A cancelled waiter or runner must not wedge the gate.
        runBlocking {
            val blocker = launch {
                prerenderOffThread<String>({ false }, { }) {
                    while (true) { Thread.sleep(5); ensureActive() }
                    @Suppress("UNREACHABLE_CODE") "never"
                }
            }
            Thread.sleep(50)
            blocker.cancelAndJoin()
            assertEquals("after", prerenderOffThread({ false }, { }) { "after" })
        }
    }

    /**
     * TA1 (run, the displayed-renderer effect): the effect renders the renderer displayed WHEN IT RUNS. A swap lands while
     *   an old displayed render is in flight: the swap releases the outgoing renderer A, so A's stale render is freed and
     *   not installed (A holds no metal, the call returns false); the effect that runs after the swap re-reads the displayed
     *   holder, so it renders B, never A. A release AFTER an install also leaves nothing, and a render begun on A after its
     *   release (the failure a captured renderer would allow) is the one thing the re-read prevents, which is why the
     *   re-read is pinned below.
     * TA2: the metal of a renderer the swap released is never installed again behind the swap.
     * TA3: the round-2 ON_START cure. NOT covered: the composable's effect scheduling.
     */
    @Test
    fun aDisplayedRenderNeverInstallsOnARendererTheSwapReleased() {
        val a = emblem()
        val b = cog()
        val displayed = java.util.concurrent.atomic.AtomicReference<StageRenderer>(a)   // the stage's `activeRenderer.value`
        var staleResult: Boolean? = null
        var nextResult: Boolean? = null
        runBlocking {
            // The displayed effect for A is in flight ...
            val stale = launch(start = CoroutineStart.UNDISPATCHED) { staleResult = displayed.get().prerender() }
            // ... the swap lands: B is displayed, A is released.
            displayed.set(b)
            a.release()
            stale.join()
            // The effect that runs after the swap re-reads the holder.
            nextResult = displayed.get().prerender()
        }
        assertEquals("the stale render on A did not install", false, staleResult)
        assertNull("A holds no metal", held(a))
        assertEquals("the re-read effect rendered B", true, nextResult)
        assertNotNull("B holds metal", held(b))
        assertNull("and A still holds none", held(a))

        // Released after an install: nothing remains either.
        assertEquals(true, runBlocking { a.prerender() })
        a.release()
        assertNull(held(a))
        b.release()
    }

    /**
     * TA1 (structural): the stage's use of the contract. ON_STOP releases BOTH renderers and clears `started`; ON_START sets
     * `started` and counts the start (`startCount++`); the swap effect and the displayed effect are keyed on `startCount`
     * (an Int that changes at every ON_START, so a stop and start inside one composition pass still relaunch them, which a
     * Boolean key would not); the displayed effect renders `activeRenderer.value` (re-read when it runs, not captured) and
     * only while `started`; the swap flips only inside `if (incoming.prerender()) {` and its `finally` is a `discard`,
     * never a `release`; the retry machinery of R32 is gone (no `prerenderWithRetry`, `RENDER_RETRIES`, `RENDER_RETRY_MS` or
     * `delay`), and R46 (the Regent's narrowing) is exactly ONE immediate re-issue of a failed displayed render, only while
     * the same renderer is current, started, sized and its epoch is unmoved. Since R44 the lifecycle, the flags and these
     * effects live in `rememberLuminousMetalHolder` (same file), read through `holder.`; the pins moved with them; every renderer's `prerender` returns Boolean and returns false (the `?: return false`)
     * BEFORE it replaces the held set, and its `release()` is `epoch++` then `discard()`, whose body never touches the
     * epoch; `prerenderOffThread` runs under the gate and catches the OOM.
     */
    @Test
    fun theStageUsesTheContract_asRuled() {
        fun String.lf() = replace("\r\n", "\n")
        val stage = MainSource.read("ui/components/LuminousStage.kt").lf()
        // R44: the lifecycle, the flags and the effects moved from the stage into the holder (`rememberLuminousMetalHolder`, the
        // same file). Every invariant stands; only where the code lives, and the names it reads through `holder.`, changed.
        val onStop = stage.substringAfter("Lifecycle.Event.ON_STOP -> {").substringBefore("}")
        assertTrue(onStop.contains("holder.started = false") && onStop.contains("holder.release()"))
        val holderRelease = stage.substringAfter("    fun release() {").substringBefore("    }\n")
        assertTrue("the holder's release frees BOTH renderers (ON_STOP's pair)", holderRelease.contains("emblem.release()") && holderRelease.contains("cog.release()"))
        val onStart = stage.substringAfter("Lifecycle.Event.ON_START -> {").substringBefore("}")
        assertTrue(onStart.contains("holder.started = true") && onStart.contains("if (!wasStarted) holder.startCount++"))
        assertTrue("an Int counter", stage.contains("var startCount by mutableIntStateOf(0)"))
        assertEquals("one swap effect, keyed on the counter (and, P2-5, the floor stamp)", 1, Regex(Regex.escape("LaunchedEffect(variant, holder.layoutStamp, holder.startCount, holder.floorStamp) {")).findAll(stage).count())
        // R46 narrows R32: a failed render is re-issued ONCE, and only while the same renderer is current, started, sized and
        // its epoch unmoved (a release, a swap-out or ON_STOP all fail one of those). The effect still re-reads the renderer
        // displayed when it runs, and renders only while started.
        val display = stage.substringAfter("LaunchedEffect(holder.layoutStamp, holder.startCount) {").substringBefore("    return holder")
        assertEquals(
            "the displayed effect: guard, current renderer, its epoch, one prerender, one same-epoch retry",
            "if (!holder.started) return@LaunchedEffect val r = holder.current val began = r.epoch " +
                "if (!r.prerender() && holder.size[0] > 0f && holder.started && holder.current === r && r.epoch == began) { r.prerender() } }",
            display.replace(Regex("""\s+"""), " ").trim(),
        )
        assertEquals("one retry, never a loop: two prerender calls in the effect", 2, Regex("""r\.prerender\(\)""").findAll(display).count())
        assertFalse("no loop or wait in the effect", display.contains("while") || display.contains("repeat(") || display.contains("delay"))
        assertTrue(stage.contains("val activeRenderer = rememberUpdatedState(renderer)"))
        assertFalse("no Boolean-keyed render effect remains", stage.contains("LaunchedEffect(layoutStamp, started)") || stage.contains("LaunchedEffect(variant, layoutStamp, started)") || stage.contains("LaunchedEffect(holder.layoutStamp, holder.started)"))

        val swap = stage.substringAfter("LaunchedEffect(variant, holder.layoutStamp, holder.startCount, holder.floorStamp) {").substringBefore("LaunchedEffect(holder.layoutStamp, holder.startCount) {")
        assertTrue("no metal is built while backgrounded", swap.contains("if (!holder.started) return@LaunchedEffect"))
        assertTrue("the flip is guarded by the landed render", swap.contains("if (incoming.prerender() || (holder.started && incoming.epoch == began && incoming.prerender())) {"))
        val flip = swap.substringAfter("if (incoming.prerender()) {").substringBefore("} finally {")
        assertTrue("the flip is inside the landed branch", flip.contains("holder.displayed = variant") && flip.contains("outgoing.release()"))
        val fin = swap.substringAfter("} finally {")
        assertTrue("the cleanup is a discard", fin.contains("if (holder.displayed != variant) incoming.discard()"))
        assertFalse("and never a release", fin.contains("incoming.release()"))

        // R32's backoff machinery stays gone (R46 is one immediate same-epoch re-issue, not a retry loop with a clock).
        for (gone in listOf("prerenderWithRetry", "RENDER_RETRIES", "RENDER_RETRY_MS")) assertFalse("no $gone in the stage", stage.contains(gone))
        assertEquals("C4: the one delay is the floor settle (not a render retry)", 1, Regex("""\bdelay\(""").findAll(stage).count())
        assertTrue(stage.contains("if (!metal.floorPx.isInfinite()) delay(FLOOR_SETTLE_MS)"))
        assertTrue(stage.contains("RenderGate.withLock { withContext(Dispatchers.Default) { out = render() } }"))
        assertTrue(stage.contains("} catch (e: OutOfMemoryError) {"))

        for (file in listOf("ui/components/LuminousEmblem.kt", "ui/components/LuminousFilamentCog.kt")) {
            val src = MainSource.read(file).lf()
            val prerender = src.substringAfter("override suspend fun prerender(): Boolean {").substringBefore("override fun release()")
            assertTrue("$file: returns false before it installs", prerender.indexOf("?: return false") in 0 until prerender.indexOf("= fresh"))
            assertTrue("$file: true only after the install", prerender.contains("return true"))
            val release = src.substringAfter("override fun release() {").substringBefore("override fun discard()")
            // The Filament and Cog supersedes through its FilamentThread (Rite of the Sounding Line: `epoch` lives there and is read through).
            val supersedes = release.contains("epoch++") || (file.endsWith("LuminousFilamentCog.kt") && release.contains("thread.release()") &&
                src.substringAfter("internal class FilamentThread {").substringBefore("fun arm()").contains("epoch++"))
            assertTrue("$file: release supersedes, then discards", supersedes && release.contains("discard()"))
            val discard = src.substringAfter("override fun discard() {").substringBefore("\n    }")
            assertFalse("$file: discard never touches the epoch", discard.contains("epoch"))
        }
    }
}
