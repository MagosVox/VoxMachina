package com.voxmachinaaudio.player.ui.components

import androidx.compose.animation.core.EaseInOutCubic
import com.voxmachinaaudio.player.ui.screens.COVER_CARD_ALPHA
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Frame-by-frame model of the cover on the player page while the Cantor dissolution opens and
 * closes. One frame holds the transition's target, the live eased progress, whether the cover art
 * has loaded, and (optionally) a rack-focus pull's own progress. The dissolution is drawn while
 * `target || progress > 0` and the card's share is read from the SAME progress State (no lag):
 * [COVER_CARD_ALPHA] when the dissolution is not drawing, `cantorModernLayerAlphas(...).card` on the
 * art-covers route, `lerp(COVER_CARD_ALPHA, 1, progress)` on the legacy, artless and art-not-yet-loaded
 * routes (the dissolution then gets cover alpha 1). The route is latched at the open edge.
 *
 * On every frame exactly one cover is present at the expected share: the card alone at the card
 * alpha when closed, else the stack's coverage at lerp(card alpha, 1, progress). The same model
 * run with the card reading the previous frame's progress (a value copied out by a SideEffect)
 * must fail.
 */
class CantorCoverFrameModelTest {

    private data class Frame(
        val target: Boolean,
        val progress: Float,
        val artLoaded: Boolean = true,
        val rackQ: Float? = null,
    )

    private enum class Read { LIVE, LAGGED }

    private enum class Route { MODERN_ART, LEGACY, ARTLESS }

    private fun ease(f: Float) = EaseInOutCubic.transform(f.coerceIn(0f, 1f))

    private fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t

    private fun tween(from: Float, to: Boolean, frames: Int): List<Frame> {
        val end = if (to) 1f else 0f
        return (1..frames).map { i ->
            Frame(to, if (i == frames) end else from + (end - from) * ease(i.toFloat() / frames))
        }
    }

    private val rest = listOf(Frame(false, 0f), Frame(false, 0f))

    private fun open() = rest + tween(0f, true, 30)

    private fun openThenClose() = open() + tween(1f, false, 30) + rest

    private fun interruptedOpen(): List<Frame> {
        val a = rest + tween(0f, true, 12)
        return a + tween(a.last().progress, false, 30) + rest
    }

    private fun interruptedClose(): List<Frame> {
        val a = open() + tween(1f, false, 12)
        return a + tween(a.last().progress, true, 30) + tween(1f, false, 30) + rest
    }

    // reduce-motion: progress equals the target in the very frame the target changes.
    private fun snapped() = rest + Frame(true, 1f) + Frame(true, 1f) + Frame(false, 0f) + rest

    /** Art that has not loaded at the open edge and succeeds part-way through the dissolve. */
    private fun artLoadsMidDissolve(): List<Frame> =
        openThenClose().mapIndexed { k, f -> f.copy(artLoaded = k >= 20) }

    /** Art loaded at the open edge, then leaving Success part-way: the card falls back to the lerp share. */
    private fun artLeavesMidDissolve(): List<Frame> =
        openThenClose().mapIndexed { k, f -> f.copy(artLoaded = k < 25 || k > 60) }

    /** A rack-focus pull (progress q, 500 ms) running under an opening and then a closing dissolution. */
    private fun rackUnderOpenAndClose(): List<Frame> {
        val tl = openThenClose()
        return tl.mapIndexed { k, f -> f.copy(rackQ = if (k in 10..70) ease((k - 10) / 60f) else null) }
    }

    private fun rackC(q: Float) = 1f - 0.2f * q * (1f - q)

    /** Failing-frame messages; empty means every frame holds exactly one cover at its share. */
    private fun failures(timeline: List<Frame>, read: Read, route: Route = Route.MODERN_ART): List<String> {
        val bad = mutableListOf<String>()
        var prev = Frame(false, 0f)
        var latchedCovers = false
        timeline.forEachIndexed { k, f ->
            val drawing = f.target || f.progress > 0f // the dissolution's own guard, live
            val prevDrawing = prev.target || prev.progress > 0f
            if (drawing && !prevDrawing) {
                // The route is latched at the open edge.
                latchedCovers = route == Route.MODERN_ART && f.artLoaded
            }
            // What the card reads: the live State, or (modelled lag) last frame's copy of it.
            val seen = if (read == Read.LIVE) f else prev
            val cardDrawing = if (read == Read.LIVE) drawing else (f.target || seen.progress > 0f)
            // Effective route: latched at the open edge AND the painter still Success (art leaving falls back).
            val covers = if (read == Read.LIVE) latchedCovers && f.artLoaded else (route == Route.MODERN_ART && f.artLoaded)
            val share = when {
                !cardDrawing -> COVER_CARD_ALPHA
                covers -> cantorModernLayerAlphas(COVER_CARD_ALPHA, seen.progress).card
                else -> lerp(COVER_CARD_ALPHA, 1f, seen.progress)
            }
            // The dissolution draws with its own cover alpha (0.9 on the covering route, else 1).
            val dissolutionCover = if (covers) COVER_CARD_ALPHA else 1f
            val m = cantorModernLayerAlphas(dissolutionCover, f.progress)
            val bottomPhys = if (drawing && covers && f.artLoaded) m.bottomArt else 0f
            val scrimPhys = if (drawing && covers) m.scrim else 0f
            val cardCoverage = if (f.rackQ != null) {
                val q = f.rackQ
                val stack = groupFadeAlphas(share, listOf(0.8f, 1f - q, q))
                val cov = 1f - stack.fold(1f) { acc, a -> acc * (1f - a) }
                if (abs(cov - share * rackC(q)) > 1e-4f) bad += "frame $k: rack stack $cov vs ${share * rackC(q)}"
                if (q >= 1f && abs(cov - share) > 1e-4f) bad += "frame $k: rack at rest $cov differs from the card $share"
                // The rack stack is only a stand-in for the card: compare totals at its rest value.
                share
            } else share
            val coverage = 1f - (1f - cardCoverage) * (1f - bottomPhys) * (1f - scrimPhys)
            val expected = if (drawing) lerp(COVER_CARD_ALPHA, 1f, f.progress) else COVER_CARD_ALPHA
            if (abs(coverage - expected) > 1e-4f) {
                bad += "frame $k target=${f.target} p=${f.progress}: coverage $coverage expected $expected"
            }
            prev = f
        }
        return bad
    }

    private val timelines = linkedMapOf(
        "open then close" to openThenClose(),
        "interrupted open" to interruptedOpen(),
        "interrupted close" to interruptedClose(),
        "reduceMotion snap" to snapped(),
        "rack focus under open and close" to rackUnderOpenAndClose(),
        "art leaves Success mid-dissolve" to artLeavesMidDissolve(),
    )

    @Test
    fun `every frame holds exactly one cover at its share on the art-covers route`() {
        for ((name, tl) in timelines) {
            val bad = failures(tl, Read.LIVE)
            assertTrue("$name: $bad", bad.isEmpty())
        }
    }

    @Test
    fun `every frame holds one cover on the legacy and artless routes`() {
        for (route in listOf(Route.LEGACY, Route.ARTLESS)) {
            for ((name, tl) in timelines) {
                val bad = failures(tl, Read.LIVE, route)
                assertTrue("$route $name: $bad", bad.isEmpty())
            }
        }
    }

    @Test
    fun `art loading mid-dissolve keeps one cover on every frame because the route is latched at the open edge`() {
        val tl = artLoadsMidDissolve()
        val bad = failures(tl, Read.LIVE)
        assertTrue(bad.toString(), bad.isEmpty())
        // The open edge latched the card route (art not yet loaded), so no bottom art was ever assumed.
        assertTrue(tl.first { it.target }.artLoaded.not())
    }

    @Test
    fun `the first open frame and the last close frame are covered`() {
        for ((name, tl) in timelines) {
            val firstOpen = tl.indexOfFirst { it.target }
            val lastClose = (tl.indexOfLast { it.target } + 1 until tl.size).first { tl[it].progress == 0f }
            assertEquals(name, 0f, tl[lastClose].progress, 0f)
            assertTrue(name, !tl[lastClose].target)
            val bad = failures(tl, Read.LIVE).filter { it.startsWith("frame $firstOpen:") || it.startsWith("frame $lastClose:") }
            assertTrue("$name: $bad", bad.isEmpty())
        }
    }

    @Test
    fun `a card that reads last frame's progress loses its cover and the model catches it`() {
        for ((name, tl) in timelines) {
            val bad = failures(tl, Read.LAGGED)
            assertTrue("$name should fail under the lag", bad.isNotEmpty())
        }
        val bad = failures(timelines.getValue("open then close"), Read.LAGGED)
        assertTrue(bad.toString(), bad.any { it.contains("target=false p=0.0") })
    }
}
