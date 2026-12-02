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

package com.voxmachinaaudio.player.ui.screens

import android.graphics.Rect
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.voxmachinaaudio.player.data.PlaylistRepository
import com.voxmachinaaudio.player.data.ShelfOrderResult
import com.voxmachinaaudio.player.data.rediscovery.copy.RediscoveryAuguryCopy
import com.voxmachinaaudio.player.data.rooted.RootedScroll
import com.voxmachinaaudio.player.data.rooted.RootedScrollView
import com.voxmachinaaudio.player.data.rooted.RootedScrolls
import com.voxmachinaaudio.player.ui.augury.AuguryCardRenderState
import com.voxmachinaaudio.player.ui.augury.AuguryShelfState
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import com.voxmachinaaudio.player.ui.layout.TwoPaneHost
import com.voxmachinaaudio.player.ui.layout.TwoPaneSpecs
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxOrientation
import com.voxmachinaaudio.player.ui.viewmodel.RootedScrollTexts
import kotlin.math.abs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Real root-screen rendered-path proof. Uses the Arrayed Shelf real-time screenshot oracle, never a test-only gate. */
@RunWith(AndroidJUnit4::class)
class PlaylistMarqueeRealTimeTest {
    private var scenario: ActivityScenario<ComponentActivity>? = null
    private lateinit var hostedActivity: ComponentActivity
    private val automation get() = InstrumentationRegistry.getInstrumentation().uiAutomation
    private val density get() = InstrumentationRegistry.getInstrumentation().targetContext.resources.displayMetrics.density
    private val longTitle = "The Unbroken Procession Through Every Hall of the Great Forge and Beyond Its Furthest Gate"
    private val folderTitle = "$longTitle of the Rooted Vault"
    private val longSubtitle = "Selections gathered from every chamber of your collection beneath the watchful stars of the distant forge"
    private var reordered: List<String>? = null
    private var motionRatios: List<Double> = emptyList()
    private val opened = java.util.Collections.synchronizedList(mutableListOf<String>())

    @After
    fun close() { scenario?.close() }

    private fun show(folder: Boolean = false, augury: Boolean = false, tablet: Boolean = false): List<String> {
        val cards = if (augury) listOf(AuguryCardRenderState(
            slug = "chunk_vibe", dayKey = "2026-11-01", firstRenderDayKey = null,
            title = longTitle, subtitle = longSubtitle, explanation = "", closingLine = "",
            trackCount = 0, songIds = emptyList(), continuousAffordance = false, isStale = false,
            wagerModeBySongId = null,
        )) else emptyList()
        val manuals = if (folder) emptyList() else (0..12).map { index ->
            PlaylistRepository.Playlist(
                id = "m$index", name = if (index == 0 && !augury) longTitle else "Manual $index",
                entries = emptyList(),
            )
        }
        val folders = if (folder) (0..12).map { index ->
            RootedScroll("f$index", if (index == 0) folderTitle else "Folder $index", "/music/$index", true)
        } else emptyList()
        var order by mutableStateOf(manuals)
        scenario = ActivityScenario.launch(ComponentActivity::class.java).also { active ->
            active.onActivity { activity ->
                hostedActivity = activity
                activity.setContent {
                    VoxMachinaSecundusTheme {
                        val dimensions = if (tablet) VoxDimensions.from(1280, 800, VoxOrientation.Landscape)
                            else VoxDimensions.from(320, 600)
                        CompositionLocalProvider(LocalVoxDimensions provides dimensions) {
                            val content: @androidx.compose.runtime.Composable () -> Unit = {
                            PlaylistListScreen(
                                hasDac = false, deviceName = null, bitPerfectTracks = emptyList(), scanProgress = null,
                                manualPlaylists = order, allSongs = emptyList(), onPopulateBitPerfect = {},
                                onClearBitPerfect = {}, onBitPerfectTap = {}, onManualPlaylistTap = { opened += it.id },
                                onCreatePlaylist = {}, rootedRules = folders,
                                rootedScrolls = RootedScrolls.Ready(folders.map { RootedScrollView(it, emptyList(), settled = true) }, true),
                                onReorderManual = { ids ->
                                    reordered = ids
                                    order = ids.map { id -> order.first { it.id == id } }
                                    ShelfOrderResult.Applied(ids)
                                },
                                auguryShelfState = if (augury) AuguryShelfState.Shelves(cards) else AuguryShelfState.Loading,
                                disclosureExpanded = true,
                                modifier = if (tablet) Modifier else Modifier.width(320.dp).height(600.dp),
                            )
                            }
                            if (tablet) TwoPaneHost(
                                spec = TwoPaneSpecs.Playlists, orientation = VoxOrientation.Landscape,
                                left = content,
                                right = { Text("Tablet context pane", modifier = Modifier.width(320.dp)) },
                            ) else content()
                        }
                    }
                }
            }
        }
        Thread.sleep(3500)
        return if (augury) {
            listOf(RediscoveryAuguryCopy.Ceremonial.AUGURIES_DISCLOSURE_SUBTITLE, longTitle, longSubtitle) +
                (if (folder) listOf(folderTitle) else emptyList())
        } else listOf(if (folder) folderTitle else longTitle)
    }

    @OptIn(InternalComposeUiApi::class)
    private fun bounds(text: String, merged: Boolean = false, description: Boolean = false): Rect {
        var result: Rect? = null
        // ActivityScenario.onActivity waits for global idle off-main; a held scroll must be sampled before idle.
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val root = hostedActivity.window.decorView.findViewById<android.view.ViewGroup>(android.R.id.content)
                .getChildAt(0) as android.view.ViewGroup
            val owner = root.getChildAt(0) as RootForTest
            val node = owner.semanticsOwner.getAllSemanticsNodes(mergingEnabled = merged).first {
                if (description) it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(text) == true
                else it.config.getOrNull(SemanticsProperties.Text)?.any { value -> value.text == text } == true
            }
            result = Rect(node.positionOnScreen.x.toInt(), node.positionOnScreen.y.toInt(),
                (node.positionOnScreen.x + node.size.width).toInt(), (node.positionOnScreen.y + node.size.height).toInt())
        }
        return checkNotNull(result)
    }

    private fun shot(text: String): IntArray {
        val started = SystemClock.uptimeMillis()
        val r = bounds(text)
        val bitmap = automation.takeScreenshot()
        val width = minOf(r.width(), (150 * density).toInt(), bitmap.width - r.left)
        assertTrue("text must be fully visible: $text ($r)", width > 0 && r.top >= 0 && r.bottom <= bitmap.height)
        return IntArray(width * r.height()).also {
            bitmap.getPixels(it, 0, width, r.left, r.top, width, r.height())
            android.util.Log.i("SettledShelf", "shot elapsed=${SystemClock.uptimeMillis() - started}ms bounds=$r")
        }
    }

    private fun luma(color: Int) = (android.graphics.Color.red(color) * 299 +
        android.graphics.Color.green(color) * 587 + android.graphics.Color.blue(color) * 114) / 1000

    private fun motion(texts: List<String>, gap: Long = 300): List<Boolean> {
        val before = texts.map(::shot)
        Thread.sleep(gap)
        motionRatios = texts.mapIndexed { index, text ->
            val after = shot(text)
            assertEquals("title bounds stayed stable", before[index].size, after.size)
            before[index].indices.count { abs(luma(before[index][it]) - luma(after[it])) > 40 }.toDouble() / after.size
        }
        android.util.Log.i("SettledShelf", "motion ratios=$motionRatios")
        return motionRatios.map { it > 0.02 }
    }

    private fun inject(action: Int, down: Long, x: Float, y: Float) {
        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
        event.source = InputDevice.SOURCE_TOUCHSCREEN
        automation.injectInputEvent(event, true)
        event.recycle()
    }

    /** Scroll into the content and hold, avoiding stretch-overscroll distortion in the screenshot-motion oracle. */
    private fun holdScroll(check: () -> Unit) {
        val down = SystemClock.uptimeMillis()
        val area = scrollBounds()
        val positionBefore = scrollPosition()
        val x = area.exactCenterX()
        val y = area.top + area.height() * 0.65f
        inject(MotionEvent.ACTION_DOWN, down, x, y)
        try {
            repeat(8) { step ->
                inject(MotionEvent.ACTION_MOVE, down, x, y - (step + 1) * 7 * density)
                Thread.sleep(16)
            }
            Thread.sleep(500)
            val positionAfter = scrollPosition()
            android.util.Log.i("SettledShelf", "scroll bounds=$area input=($x,$y) position=$positionBefore->$positionAfter")
            assertTrue("input must actually scroll the real root list: $positionBefore -> $positionAfter ($area)",
                positionAfter > positionBefore)
            check()
        } finally {
            inject(MotionEvent.ACTION_UP, down, x, y - 56 * density)
        }
    }

    private fun allocation(texts: List<String>, warning: Boolean): List<Rect> {
        val values = texts.flatMap { text -> listOf(bounds(text), bounds(text, merged = true)) }
            .map { Rect(0, 0, it.width(), it.height()) }.toMutableList()
        if (warning) {
            val card = bounds(folderTitle, merged = true)
            val glyph = bounds(RootedScrollTexts.NO_TRACKS_CARD, description = true)
            values += Rect(glyph.left - card.left, glyph.top - card.top, glyph.right - card.left, glyph.bottom - card.top)
        }
        return values
    }

    private fun verifyPauseAndResume(texts: List<String>, warning: Boolean = false, movingTexts: List<String> = texts) {
        assertTrue("every overflowing label must move at rest", motion(movingTexts).all { it })
        val before = allocation(texts, warning)
        holdScroll {
            assertTrue("every overflowing label must stop while list drag held; ratios=$motionRatios", motion(movingTexts).none { it })
            assertEquals("gate-off preserves text/card/glyph allocation", before, allocation(texts, warning))
        }
        Thread.sleep(550)
        assertTrue("settling labels must remain still", motion(movingTexts, gap = 100).none { it })
        // Restart before the first rearmed marquee can begin its own 1.2 s initial delay.
        holdScroll { assertTrue("restarted scroll must keep every label stopped", motion(movingTexts).none { it }) }
        Thread.sleep(2400)
        assertTrue("every overflowing label must resume after settle + marquee initial delay", motion(movingTexts).all { it })
        assertEquals("gating must preserve text/card/glyph allocation", before, allocation(texts, warning))
    }

    /**
     * TA1: On the real root Playlists screen, samples a long manual title's rendered pixels at rest, during held scrolling,
     *   after release and a restarted scroll, then after settling; compares text and card allocation with the gate on AND off.
     * TA2: Playlist titles stop competing with scrolling and become readable by marquee again when the list rests.
     * TA3: Settled Shelf I1/I2 and registry.T2b; motion-time phase reset is permitted by the Regent's §3 amendment.
     */
    @Test
    fun manual_title_pauses_and_resumes_through_the_real_root_list() = verifyPauseAndResume(show())

    /**
     * TA1: Repeats the real-root rendered-motion and gate-on/off allocation check with a folder playlist title through its
     *   wrapper, a NoTracks warning glyph, and Compact-Short 320x600 constraints.
     * TA2: Folder playlist names receive the same smooth-scroll cure and remain fully readable at rest.
     * TA3: Settled Shelf I1/I2, including RootedPlaylistItem propagation; registry.T2b's shared debounce.
     */
    @Test
    fun folder_title_pauses_and_resumes_through_the_real_root_list() = verifyPauseAndResume(show(folder = true), warning = true)

    /**
     * TA1: With the real root disclosure expanded, samples its subtitle and the child card's title/subtitle across scroll,
     *   restart and settled rest; requires all three rendered labels to pause/resume and retain their allocation.
     * TA2: The expanded Augury shelf stops animating while browsing and restores every long label's reading affordance.
     * TA3: Settled Shelf I1/I2, including both levels of Augury propagation; registry.T2b.
     */
    @Test
    fun disclosure_and_expanded_augury_labels_share_the_root_scroll_gate() = verifyPauseAndResume(show(augury = true))

    /**
     * TA1: On a tablet-sized emulator window, uses the production Playlists TwoPaneHost; verifies the right pane is actually
     *   present and the left pane's expanded Augury and warning-bearing folder card keep their gate-on/off allocation.
     *   The disclosure subtitle fits at this width; the three overflowing labels must pause and resume as rendered pixels.
     * TA2: Tablet listeners retain a stable two-pane shelf, warning glyph and readable long titles through list scrolling.
     * TA3: Settled Shelf I1/I2 and Twin Naves' production pane-scoped dimensions; no fake tablet classification of a phone pane.
     */
    @Test
    fun tablet_two_pane_expanded_shelf_and_warning_preserve_gate_on_off_geometry() {
        assertTrue("run this witness in a tablet window", automation.takeScreenshot().width / density >= 1000)
        val texts = show(folder = true, augury = true, tablet = true)
        assertTrue("production host must actually split into two panes", bounds("Tablet context pane").left / density >= 500)
        verifyPauseAndResume(texts, warning = true, movingTexts = texts.drop(1))
    }

    @OptIn(InternalComposeUiApi::class)
    private fun scrollPosition(): Float {
        var position = 0f
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val root = (hostedActivity.findViewById<android.view.ViewGroup>(android.R.id.content).getChildAt(0) as android.view.ViewGroup)
                .getChildAt(0) as RootForTest
            position = root.semanticsOwner.getAllSemanticsNodes(mergingEnabled = false).firstNotNullOf {
                it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange)
            }.value()
        }
        return position
    }

    @OptIn(InternalComposeUiApi::class)
    private fun scrollBounds(): Rect {
        var result: Rect? = null
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val root = (hostedActivity.findViewById<android.view.ViewGroup>(android.R.id.content).getChildAt(0) as android.view.ViewGroup)
                .getChildAt(0) as RootForTest
            val node = root.semanticsOwner.getAllSemanticsNodes(mergingEnabled = false).first {
                it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) != null
            }
            result = Rect(node.positionOnScreen.x.toInt(), node.positionOnScreen.y.toInt(),
                (node.positionOnScreen.x + node.size.width).toInt(), (node.positionOnScreen.y + node.size.height).toInt())
        }
        return checkNotNull(result)
    }

    /**
     * TA1: Long-presses the actual long title, drags it to the Compact-Short list's bottom edge, and holds for auto-scroll.
     *   Requires the real LazyColumn's semantic scroll position to advance, release to deliver an applied changed order,
     *   and the carried title's rendered marquee to resume after settling.
     * TA2: A title-originated reorder survives edge scrolling and leaves the long playlist name readable after drop.
     * TA3: Settled Shelf I3 and its §3 amendment: reorder auto-scroll may restart phase, never interrupt the drag.
     */
    @Test
    fun title_originated_reorder_survives_edge_auto_scroll_and_resumes_marquee() {
        show()
        val title = bounds(longTitle)
        val initial = scrollPosition()
        val down = SystemClock.uptimeMillis()
        // Marquee Text semantics expose intrinsic unbounded width; press inside its clipped visible viewport.
        val x = title.left + 20 * density
        val startY = title.exactCenterY()
        // Derive the real viewport edge: the constrained list can be centred/inset within the activity window.
        val area = scrollBounds()
        val endY = area.bottom - 10 * density
        inject(MotionEvent.ACTION_DOWN, down, x, startY)
        try {
            Thread.sleep(650)
            repeat(20) { step ->
                inject(MotionEvent.ACTION_MOVE, down, x, startY + (endY - startY) * (step + 1) / 20f)
                Thread.sleep(20)
            }
            // Continue delivering stationary moves like a real held finger while the reorder library auto-scrolls.
            repeat(40) {
                inject(MotionEvent.ACTION_MOVE, down, x, endY)
                Thread.sleep(30)
            }
            assertTrue("edge drag really scrolled the list", scrollPosition() > initial + 0.25f)
        } finally {
            inject(MotionEvent.ACTION_UP, down, x, endY)
        }
        Thread.sleep(2600)
        val applied = checkNotNull(reordered) { "drag must reach the reorder callback" }
        assertTrue("carried playlist changed position", applied.indexOf("m0") > 0)
        assertTrue("carried long title resumes marquee after dropping", motion(listOf(longTitle)).single())
    }

    /**
     * TA1: Pulls downward at the real root list's top edge, releases the stretch overscroll, waits one second for recede
     *   and the shared settle window, then taps the visible long manual title and asserts the real tap callback reports m0.
     * TA2: A playlist remains tappable at its drawn position after edge overscroll settles; the listener need not scroll
     *   again to repair a displaced hit target.
     * TA3: registry.T2b's overscroll-recede/tap-decouple protection and Settled Shelf I1/I3, through the actual root list.
     */
    @Test
    fun manual_title_tap_reaches_its_callback_after_edge_overscroll_recedes() {
        show()
        assertEquals("fixture begins at the top edge", 0f, scrollPosition(), 0.001f)
        val area = scrollBounds()
        val down = SystemClock.uptimeMillis()
        val x = area.exactCenterX()
        val startY = area.top + 40 * density
        val endY = startY + 90 * density
        inject(MotionEvent.ACTION_DOWN, down, x, startY)
        try {
            repeat(12) { step ->
                inject(MotionEvent.ACTION_MOVE, down, x, startY + (endY - startY) * (step + 1) / 12f)
                Thread.sleep(16)
            }
            Thread.sleep(100)
        } finally {
            inject(MotionEvent.ACTION_UP, down, x, endY)
        }
        Thread.sleep(1000)
        assertEquals("downward edge pull did not scroll away from the top", 0f, scrollPosition(), 0.001f)
        assertTrue("the pull did not open a playlist", opened.isEmpty())
        val title = bounds(longTitle)
        val tapDown = SystemClock.uptimeMillis()
        val tapX = title.left + 20 * density
        val tapY = title.exactCenterY()
        inject(MotionEvent.ACTION_DOWN, tapDown, tapX, tapY)
        Thread.sleep(60)
        inject(MotionEvent.ACTION_UP, tapDown, tapX, tapY)
        Thread.sleep(300)
        assertEquals("tap reaches the drawn playlist after recede", listOf("m0"), opened.toList())
    }
}
