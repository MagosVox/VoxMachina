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

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import androidx.lifecycle.LifecycleEventObserver
import com.voxmachinaaudio.player.audio.luminous.LuminousRingReader
import kotlin.math.exp
import kotlin.math.min

/**
 * The band's height, in dp: the stage's thread, drawn in a strip of this height across the whole screen width, centred on the
 * seekbar's scrubber line. The swing, the blooms and the trails live inside it (the thread's swing is 0.3 of it each way).
 * A bucket-invariant ornament-extent sentinel (as the H12 scrim's 80 dp).
 */
private const val SOUNDING_LINE_BAND_HEIGHT_DP = 160f

/** Under this the band's fade is taken as complete: the scalar is 0 and nothing is drawn. */
private const val SOUNDING_LINE_FADE_EPSILON = 0.004f

/**
 * The Player Visualizer: the stage's own light, thread and trails, drawn small, behind the player's content.
 * The content host's first child (after the stage's slot, before the content), full width and
 * [SOUNDING_LINE_BAND_HEIGHT_DP] tall, its centre at [centreYPx] (the scrubber line, in its parent's pixels, read in the layout
 * phase, so it follows the collapse glide without recomposing). It carries no pointer node, no semantics and no render effect; the header, the art, the bar and the
 * buttons draw over it.
 *
 * It is the stage's thread, reused and not copied: its own [LuminousFeed] (the reader's poll, the history), its own
 * [LuminousLight] of the Great Wheel's look ([LuminousVariant.FILAMENT_COG]: its exposure), stepped once a frame by
 * [LuminousLight.update] against a [FilamentGeometry] sized to the band, and drawn through the same [FilamentThread] and
 * [LuminousBloomLayers], in the stage's layer order (the three blooms, then the crisp thread). The colours are the cover's,
 * as the stage takes them ([LuminousThreadPaletteEffect]). The cog, its metal and sparks, the surge, the gestures, the lit
 * background and the hush and grain are not composed or stepped.
 *
 * The loop is the stage's own (reset the reader, then poll every frame, paused included, while the host is STARTED). The
 * ring of trail stamps follows the stage holder's lifecycle, synchronously: a lifecycle observer releases it on ON_STOP and
 * arms it on ON_START, and it is released when the band leaves composition. The band's rest also releases it (at the rest
 * edge) and the lift arms it again (the first live frame out of rest, while STARTED).
 *
 * At rest it fades to nothing: a scalar eased each frame toward 1 while the feed is live and toward 0 otherwise, on the
 * stage's settle ([LuminousLight.SETTLE_TAU_S]), is the band's alpha; once it is under [SOUNDING_LINE_FADE_EPSILON] it is 0 and the band draws
 * nothing, so the player at rest is the player without the setting.
 *
 * The rest is the entry state, and it costs nothing it does not draw. While the band is faded to nothing and the feed is not
 * live, the light is not stepped and no work is posted to the trail workers (only the feed's poll, the fade and the cover's
 * colours go on); on the frame the fade reaches 0 the ring is released, and stays latched until the lift, and the picture forgotten, so the ring
 * is empty and unseen at rest and, when play lifts the band, the trails regrow from nothing as on a first entry.
 */
@Composable
internal fun SoundingLineBand(
    reader: LuminousRingReader,
    enginePlaying: () -> Boolean,
    artworkUri: String?,
    fallbackArtist: String,
    centreYPx: () -> Int,
    modifier: Modifier = Modifier,
) {
    val started = LocalLifecycleOwner.current.lifecycle.currentStateAsState().value.isAtLeast(Lifecycle.State.STARTED)
    val density = LocalDensity.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val enginePlayingNow = rememberUpdatedState(enginePlaying)
    val feed = remember(reader) { LuminousFeed(reader, LuminousPointHistory(), enginePlayingNow) }
    val light = remember { LuminousLight().also { it.selectVariant(LuminousVariant.FILAMENT_COG) } }
    val thread = remember { FilamentThread() }
    val fade = remember { mutableFloatStateOf(0f) }

    LuminousThreadPaletteEffect(artworkUri, fallbackArtist, light)
    // The ring's lifecycle is the stage holder's: released at ON_STOP and armed at ON_START, in the event itself, and released when the band leaves; the band's own rest edge releases it and its lift arms it (in the frame loop).
    DisposableEffect(lifecycle, thread) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> thread.arm()
                Lifecycle.Event.ON_STOP -> thread.release()
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            thread.release()
        }
    }

    LaunchedEffect(feed, started) {
        feed.reset()
        light.resetPicture(hushed = false)
        fade.floatValue = 0f
        if (!started) return@LaunchedEffect
        reader.reset()
        var lastFrameNs = 0L
        // Hoisted out of the loop, as the stage's frame callback is: one lambda, not one per frame.
        val onFrame: (Long) -> Unit = { frameNs ->
            feed.poll(frameNs)
            val dt = if (lastFrameNs == 0L) 0f else min(MAX_FRAME_DT, (frameNs - lastFrameNs) / 1_000_000_000f)
            lastFrameNs = frameNs
            // At rest (faded to nothing, feed not live) nothing is drawn, so nothing is stepped and no trail work is posted;
            // the cover's colours still ease, that a cover changed at rest is settled on the lift.
            if (fade.floatValue == 0f && !feed.live) {
                light.colours.step(dt)
            } else {
                // The lift: the ring was released at the rest edge and stays latched through the whole rest; it is armed on the
                // first frame out of rest, and only while the host is STARTED (an ON_STOP release is never undone by a stale frame).
                if (fade.floatValue == 0f && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) thread.arm()
                light.update(
                    dt = dt,
                    live = feed.live,
                    playing = feed.playing,
                    hasStarted = false,   // the hush is the stage's picture, never drawn here
                    history = feed.history,
                    heard = feed.heard,
                    stampsPerSecond = feed.frame.stampsPerSecond,
                    shape = thread.geometry,
                    boreArea = thread.geometry.boreArea,
                    trails = thread.trails,
                )
            }
            val target = if (feed.live) 1f else 0f
            val before = fade.floatValue
            val next = before + (target - before) * (1f - exp(-dt / LuminousLight.SETTLE_TAU_S))
            // Both ends snap, so the fade reaches 0 and 1 exactly: at 1 the layer is opaque and needs no offscreen buffer.
            val after = when {
                target == 0f && next < SOUNDING_LINE_FADE_EPSILON -> 0f
                target == 1f && next > 1f - SOUNDING_LINE_FADE_EPSILON -> 1f
                else -> next
            }
            fade.floatValue = after
            if (before > 0f && after == 0f) {
                // The rest edge: the ring is released (its worker stopped, its stamps freed) and left latched until the lift,
                // and the picture is forgotten, so the rest is the entry state and the next lift regrows from nothing.
                thread.release()
                light.resetPicture(hushed = false)
            }
        }
        while (true) withFrameNanos(onFrame)
    }

    val drawTrails: (android.graphics.Canvas, LuminousLight, TrailLayer) -> Unit = remember(thread) {
        { nc, l, layer -> if (fade.floatValue > 0f) thread.drawTrails(nc, l, layer) }
    }
    val bandHeightPx = with(density) { SOUNDING_LINE_BAND_HEIGHT_DP.dp.roundToPx() }
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(SOUNDING_LINE_BAND_HEIGHT_DP.dp)
            .offset { IntOffset(0, centreYPx() - bandHeightPx / 2) }
            .graphicsLayer {
                alpha = fade.floatValue
                clip = true
            }
            .onSizeChanged {
                light.strokeUnit = density.density
                light.layoutGeneration++
                thread.geometry.layout(it.width.toFloat(), it.height.toFloat(), density.density)
            },
    ) {
        LuminousBloomLayers(drawTrails, light)
        Canvas(modifier = Modifier.fillMaxSize()) {
            light.tick.intValue   // observe: redraw on each frame tick, never recompose
            drawIntoCanvas { c -> if (fade.floatValue > 0f) thread.drawThread(c.nativeCanvas, light) }
        }
    }
}
