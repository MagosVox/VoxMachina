package com.voxmachinaaudio.player.ui.components

import com.voxmachinaaudio.player.ui.screens.COVER_CARD_ALPHA
import kotlin.random.Random
import org.junit.Assert
import org.junit.Test

/**
 * [groupFadeAlphas] and [cantorModernLayerAlphas]: per-layer alphas whose source-over stack
 * equals the whole stack faded as one group. Coverage of a stack is `1 - prod(1 - a)`.
 */
class CantorGroupFadeAlphasTest {

    private val tol = 1e-5f

    private fun eq(expected: Float, actual: Float, delta: Float, msg: String = "") =
        Assert.assertEquals(msg, expected, actual, delta)

    private fun coverage(alphas: List<Float>): Float = 1f - alphas.fold(1f) { acc, a -> acc * (1f - a) }

    @Test
    fun `two layer stack equals the group fade of its own coverage`() {
        val rnd = Random(20261219)
        repeat(300) {
            val a = listOf(rnd.nextFloat(), rnd.nextFloat())
            val g = rnd.nextFloat() * 0.98f // g < 1
            val faded = groupFadeAlphas(g, a)
            eq(1f - g * coverage(a), 1f - coverage(faded), tol, "a=$a g=$g")
        }
    }

    @Test
    fun `three layer stack equals the group fade of its own coverage`() {
        val rnd = Random(20261220)
        repeat(300) {
            val a = listOf(rnd.nextFloat(), rnd.nextFloat(), rnd.nextFloat())
            val g = rnd.nextFloat() * 0.98f
            val faded = groupFadeAlphas(g, a)
            eq(1f - g * coverage(a), 1f - coverage(faded), tol, "a=$a g=$g")
        }
    }

    @Test
    fun `the top layer carries g times its own alpha and g of one is the identity`() {
        val rnd = Random(7)
        repeat(300) {
            val a = List(3) { rnd.nextFloat() }
            val g = rnd.nextFloat() * 0.98f
            eq(g * a.last(), groupFadeAlphas(g, a).last(), 0f)
            val same = groupFadeAlphas(1f, a)
            a.indices.forEach { i -> eq(a[i], same[i], 1e-6f, "a=$a i=$i") }
        }
    }

    @Test
    fun `modern stack coverage over card bottom and scrim is the group fade at every progress`() {
        var p = 0f
        while (p <= 1.0001f) {
            val q = p.coerceAtMost(1f)
            val m = cantorModernLayerAlphas(COVER_CARD_ALPHA, q)
            val cov = coverage(listOf(m.card, m.bottomArt, m.scrim))
            val expected = COVER_CARD_ALPHA + (1f - COVER_CARD_ALPHA) * q
            eq(expected, cov, tol, "p=$q")
            p += 0.05f
        }
    }

    @Test
    fun `at progress zero the card is clear and the bottom art alone covers 0point9`() {
        val m = cantorModernLayerAlphas(COVER_CARD_ALPHA, 0f)
        eq(0f, m.card, 1e-6f)
        eq(0.90f, coverage(listOf(m.card, m.bottomArt, m.scrim)), tol)
        eq(0f, m.scrim, 1e-6f)
        eq(0f, m.content, 1e-6f)
    }

    @Test
    fun `at progress one the layers are exactly the unfaded formulas`() {
        val m = cantorModernLayerAlphas(COVER_CARD_ALPHA, 1f)
        eq(1f, m.card, 0f)
        eq(rackFocusBottomAlpha(1f), m.bottomArt, 0f)
        eq(resolveVignetteAlphaFromScrim(rackFocusMiddleAlpha(1f)), m.tint, 0f)
        eq(rackFocusMiddleAlpha(1f), m.scrim, 0f)
        eq(rackFocusTopAlpha(1f), m.content, 0f)
    }

    @Test
    fun `cover alpha of one is the unfaded formulas at every progress`() {
        var p = 0f
        while (p <= 1.0001f) {
            val q = p.coerceAtMost(1f)
            val m = cantorModernLayerAlphas(1f, q)
            eq(1f, m.card, 0f, "p=$q")
            eq(rackFocusBottomAlpha(q), m.bottomArt, 0f, "p=$q")
            eq(resolveVignetteAlphaFromScrim(rackFocusMiddleAlpha(q)), m.tint, 0f, "p=$q")
            eq(rackFocusMiddleAlpha(q), m.scrim, 0f, "p=$q")
            eq(rackFocusTopAlpha(q), m.content, 0f, "p=$q")
            p += 0.05f
        }
    }

    @Test
    fun `rack focus art stack with an outgoing art leaves 1 minus 0point9 of the open coverage`() {
        // Stack, bottom first: outgoing plate 0.8, outgoing art 1 - p, incoming layer p.
        var p = 0f
        while (p <= 1.0001f) {
            val q = p.coerceAtMost(1f)
            val faded = groupFadeAlphas(COVER_CARD_ALPHA, listOf(0.8f, 1f - q, q))
            val expected = 1f - COVER_CARD_ALPHA * (1f - 0.2f * q * (1f - q))
            eq(expected, 1f - coverage(faded), tol, "p=$q")
            p += 0.05f
        }
    }

    @Test
    fun `rack focus art without an outgoing art is the incoming layer at card alpha times progress`() {
        var p = 0f
        while (p <= 1.0001f) {
            val q = p.coerceAtMost(1f)
            eq(COVER_CARD_ALPHA * q, groupFadeAlphas(COVER_CARD_ALPHA, listOf(q)).single(), 1e-6f)
            p += 0.05f
        }
        eq(COVER_CARD_ALPHA, groupFadeAlphas(COVER_CARD_ALPHA, listOf(1f)).single(), 1e-6f)
    }
}
