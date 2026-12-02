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

package com.voxmachinaaudio.player.share

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.math.abs

/**
 * Regression for a device-witnessed defect of the Shared Witness card: a Heretical share image came out about 40,000 px tall.
 *
 * CAUSE. `SanctumShareRenderer.composeOffscreen` first lays the ComposeView out inside the Activity's decorView, where its
 * height is bounded by the screen. There the Pipeline Card's `verticalScroll` overflows (`scrollState.maxValue > 0`), so the
 * card composes its scroll bar, a `BoxWithConstraints(fillMaxHeight)`. The capture then re-measures with UNSPECIFIED height;
 * under the card's `heightIn(max = 20_000.dp)` the scroll bar fills 20,000 dp (40,000 px at density 2). The earlier layout
 * test never saw it because its host was never height-bounded first.
 *
 * HARNESS. The REAL `composeOffscreen` (the production renderer's own entry, internal) is driven under Robolectric in a SHORT
 * window ("w540dp-h400dp-xhdpi": the decorView is 800 px tall, far below any card), with the production host
 * (`ShareWitnessHost`) and the renderer's own constants (`SHARE_CARD_WIDTH_PX`, density, font scale), exactly as
 * `ShareWitnessRenderer.captureCard` calls it; the capture returns the measured height. The suspend render runs on a worker
 * thread while this thread pumps the main looper (the harness the Sanctum oracle test proves). The REFERENCE is a single-pass
 * unbounded measure of the same card (`wrapContentHeight(unbounded = true)`, no prior bounded pass), taken with the compose rule
 * in the same Activity afterwards. A precondition asserts the card is taller than the short window, so the first pass really
 * overflows.
 *
 * Needs Robolectric NATIVE graphics. Unproven until run: the pump alongside the compose rule's Activity.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [33], qualifiers = "w540dp-h400dp-xhdpi")
class ShareWitnessTwoPassHeightTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    /** What `composeOffscreen` returns for [request]: the card's height in px after the bounded pass and the re-measure. */
    private fun offscreenHeight(request: ShareRenderRequest): Int {
        val activity = rule.activity
        val result = AtomicReference<Int>()
        val error = AtomicReference<Throwable>()
        val worker = thread {
            try {
                result.set(
                    runBlocking {
                        SanctumShareRenderer.composeOffscreen(
                            context = activity,
                            widthPx = SHARE_CARD_WIDTH_PX,
                            density = Density(density = SHARE_CARD_DENSITY, fontScale = SHARE_CARD_FONT_SCALE),
                            content = { ShareWitnessHost(request) },
                        ) { _, _, height -> height }
                    },
                )
            } catch (t: Throwable) {
                error.set(t)
            }
        }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(25)
        while (worker.isAlive && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS)
            Thread.sleep(2)
        }
        error.get()?.let { throw it }
        return result.get() ?: throw AssertionError("composeOffscreen did not finish within 25 s")
    }

    /** The single-pass height of the same card: unbounded from the first measure, no bounded pass before it. */
    private fun singlePassHeight(request: ShareRenderRequest): Int {
        val height = AtomicInteger(0)
        rule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(SHARE_CARD_DENSITY, SHARE_CARD_FONT_SCALE)) {
                Box(
                    Modifier
                        .width((SHARE_CARD_WIDTH_PX / SHARE_CARD_DENSITY).dp)
                        .wrapContentHeight(Alignment.Top, unbounded = true),
                ) {
                    Box(Modifier.onSizeChanged { height.set(it.height) }) { ShareWitnessHost(request) }
                }
            }
        }
        rule.waitForIdle()
        return height.get()
    }

    private fun check(request: ShareRenderRequest) {
        // The single pass is taken FIRST: the compose rule's setContent must be the Activity's first content (it also gives the
        // window its lifecycle and saved-state owners, which composeOffscreen's ComposeView needs).
        val onePass = singlePassHeight(request)
        val twoPass = offscreenHeight(request)
        val windowPx = rule.activity.resources.displayMetrics.heightPixels

        assertTrue("precondition: the card ($onePass px) must overflow the short window ($windowPx px)", onePass > windowPx)
        assertTrue("height after the bounded pass and the re-measure is $twoPass px: nothing near 20,000 dp (40,000 px)", twoPass < 20_000)
        assertTrue(
            "the re-measured height ($twoPass px) must equal the single-pass content height ($onePass px)",
            abs(twoPass - onePass) <= 8,
        )
    }

    /**
     * TA1 (what tested): the Heretical card through the real `composeOffscreen` in a short window (first pass bounded, scroll
     *   overflowing; second pass UNSPECIFIED); asserts the height is under 20,000 px, within 8 px of the single-pass unbounded
     *   height of the same card, and that the card really overflowed the window.
     * TA2 (user-observable): a Heretical share image is as tall as its content, never a 40,000 px strip of empty ground.
     * TA3 (semantics): lock I2 and G1.3 ("as tall as its content"; the Pipeline Card's finite `heightIn(max = 20 000.dp)` so its
     *   scroll wraps to content); the defect witnessed on the G8. BITE: on the defective build (the scroll bar composed in
     *   share mode) the scroll bar's `fillMaxHeight` expands to the 20,000 dp bound and the re-measured height is about 40,000 px,
     *   failing both the 20,000 px ceiling and the equality with the single pass.
     */
    @Test
    fun hereticalCardIsContentHeightAfterABoundedFirstPass() = check(ShareFixtures.request(ShareFixtures.Kind.HERETICAL))

    /**
     * TA1: the same for the USB all-DSP card.
     * TA2: a USB share image with every DSP stage is as tall as its chain, never inflated by the scroll bar.
     * TA3: as above; the defect applies to both Pipeline Cards (`RenderPipelineCard` and `HereticalPipelineCard`). BITE: as above.
     */
    @Test
    fun usbAllDspCardIsContentHeightAfterABoundedFirstPass() = check(ShareFixtures.request(ShareFixtures.Kind.USB_ALL_DSP))
}
