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

import android.util.Log
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.voxmachinaaudio.player.audio.luminous.LuminousRingFormat
import com.voxmachinaaudio.player.audio.luminous.LuminousRingReader
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.min

/**
 * The points the stage may draw, keyed by content stamp (the trails read the reader's own history of points).
 *
 * A preallocated circular buffer of one entry per drawn point: its end stamp, its true min and max (the envelope of
 * both channels; a mono tap's left), and the additive fields the look needs beside them: the side energy and frame count (the stereo ribbon), the zero crossings (the tone), the
 * full-scale flag bits and whether the point is PCM. ONE head and ONE size serve every array, so [append], [trimToWindow]
 * and [clear] cannot leave the fields out of step: the lockstep is the structure's, not a rule to remember.
 * It holds the points the ring has published AHEAD of the heard position too (the route's latency: the ring leads the
 * heard sound by up to the output latency), so its capacity is sized for that lead plus the window, and it never
 * allocates after construction. Cleared on an epoch (a reader never draws across one).
 */
internal class LuminousPointHistory(private val capacity: Int = DEFAULT_CAPACITY) {
    private val ends = LongArray(capacity)
    private val mins = FloatArray(capacity)
    private val maxs = FloatArray(capacity)
    private val sideSqs = FloatArray(capacity)
    private val frameCounts = IntArray(capacity)
    private val zeroCrossings = IntArray(capacity)
    private val fullScaleBits = IntArray(capacity)
    private val pcms = BooleanArray(capacity)
    private var head = 0

    /** Points held, oldest first (index 0). */
    var size = 0
        private set

    /**
     * The held cursor of [trimToWindow]: the number of LEADING points known to be heard at [heardStamp] (their end stamps
     * are at or before it), so the next call, at a stamp no earlier, resumes the scan there instead of from the oldest
     * point. A point's end stamp never changes while it is held, so the prefix stays valid until points leave the front
     * ([append] at capacity, [trimToWindow]'s drop) or the buffer is cleared; each of those adjusts it.
     */
    private var heardCursor = 0
    private var heardStamp = Double.NaN

    /**
     * Counts [clear]s. The trails read it as the stream's identity: a trail stamped under another value belongs to a
     * stream that is gone (a seek, a new track, a lap) and fades out, derived each tick, never latched at the seek.
     */
    var clears = 0
        private set

    /**
     * The points that left the front (trimmed, or overwritten at capacity) since the last clear. With the heard
     * points still held it counts every point heard since then, the audio clock of the trails (125 microseconds a point).
     */
    var evicted = 0L
        private set

    fun clear() {
        head = 0
        size = 0
        heardCursor = 0
        evicted = 0L
        clears++
    }

    /** Append a point with no additive fields (zero side energy, no frames, no crossings, no flags, not PCM). */
    fun append(endStamp: Long, min: Float, max: Float) = append(endStamp, min, max, 0f, 0, 0, 0, false)

    /**
     * Append a point; at capacity the OLDEST is overwritten (it is the furthest behind the heard position).
     *
     * @param sideSq the point's side energy (the sum of squares of the half difference of the channels) over [frames].
     * @param fsBits bit 0: a positive full-scale code on either channel; bit 1: a negative one. Taken from the ring's
     *   FLAGS, never from a float threshold.
     * @param isPcm false for DSD: its [zeroCross] counts the crossings of the weighted density series (they drive the colour like PCM's), it is drawn at the DSD display gain, and it never carries a full-scale flag.
     */
    @Suppress("LongParameterList")
    fun append(endStamp: Long, min: Float, max: Float, sideSq: Float, frames: Int, zeroCross: Int, fsBits: Int, isPcm: Boolean) {
        if (size == capacity) {
            head = (head + 1) % capacity
            size--
            evicted++
            if (heardCursor > 0) heardCursor--
        }
        val i = (head + size) % capacity
        ends[i] = endStamp
        mins[i] = min
        maxs[i] = max
        sideSqs[i] = sideSq
        frameCounts[i] = frames
        zeroCrossings[i] = zeroCross
        fullScaleBits[i] = fsBits
        pcms[i] = isPcm
        size++
    }

    fun endAt(k: Int): Long = ends[(head + k) % capacity]
    fun minAt(k: Int): Float = mins[(head + k) % capacity]
    fun maxAt(k: Int): Float = maxs[(head + k) % capacity]
    fun sideSqAt(k: Int): Float = sideSqs[(head + k) % capacity]
    fun framesAt(k: Int): Int = frameCounts[(head + k) % capacity]
    fun zeroCrossAt(k: Int): Int = zeroCrossings[(head + k) % capacity]
    fun fullScaleAt(k: Int): Int = fullScaleBits[(head + k) % capacity]
    fun isPcmAt(k: Int): Boolean = pcms[(head + k) % capacity]

    /**
     * Keep the window ending at [contentStamp]: forget points older than the [windowPoints] most recent HEARD points
     * (end stamp at or before the content clock), and return how many heard points the window now holds. Points still
     * ahead of the clock are kept and untouched. Cost is the window plus whatever was heard since the last call: the scan
     * resumes from the held cursor (the leading points already known heard) whenever the clock has not moved back, and
     * starts from the oldest point otherwise (a moved-back or unplaced clock), so the answer is always exactly the full
     * scan's: the longest leading run of points whose end stamp is at or before [contentStamp].
     */
    fun trimToWindow(contentStamp: Double, windowPoints: Int): Int {
        var heard = if (contentStamp >= heardStamp) minOf(heardCursor, size) else 0
        while (heard < size && endAt(heard) <= contentStamp) heard++
        val drop = heard - windowPoints
        if (drop > 0) {
            head = (head + drop) % capacity
            size -= drop
            evicted += drop
            heard -= drop
        }
        heardCursor = heard
        heardStamp = contentStamp
        return heard
    }

    companion object {
        /**
         * The ring's own capacity (16384 points = 2.048 s): the most the native ring can ever hold ahead of the heard
         * position, so the history can never be the narrower vessel (a ring that laps clears it through `lapped`).
         * 528 KiB, allocated once (33 bytes a point: 16384 x (8 + 6 x 4 + 1)). The worst write-ahead per route, hand-figured:
         *  - USB: the tap leads the wire by the in-flight depth, at most 100 ms for every sync type
         *    (TransportBudget.MAX_INFLIGHT_MS): 0.10 s.
         *  - AAudio: ring of max(4 x burst, 150 ms), burst clamped to 16384 frames (aaudio_sink.cpp:460), plus the
         *    device buffer: at most 4 x 16384 frames = 1.49 s at 44.1 kHz (realistic bursts of 96 to 1024 frames: under
         *    0.1 s).
         *  - AudioTrack PCM: buffer = getMinBufferSize x 2, x 4 at 96 kHz and above (HereticalAudioTrackSink). The
         *    platform minimum is a latency figure (about the output's own latency, 20 to 250 ms, rate-invariant), so
         *    0.04 to 0.5 s below 96 kHz and 0.08 to 1.0 s at 96 kHz to 768 kHz. The sink sets NO upper clamp.
         *  - ENCODING_DSD: max(probedMin x 4, 65,536 B); the floor is 93 ms at DSD64 stereo and 12 ms at DSD512; the
         *    probed minimum is the platform's, likewise unclamped.
         */
        const val DEFAULT_CAPACITY = LuminousRingFormat.RING_CAPACITY
    }
}

/**
 * The stage's per-frame state and callback, built once; its frame callback is a stored lambda (no allocation per tick).
 * The feed (the reader's poll, the history, the heard window and the flat line) is a [LuminousFeed]; the ticker keeps
 * the stage's looks and its own picture state.
 */
private class StageTicker(
    reader: LuminousRingReader,
    history: LuminousPointHistory,
    private val enginePlaying: State<() -> Boolean>,
    private val light: LuminousLight,
    private val signals: LuminousStageSignals,
    look: StageLook<*>,
) {
    /** The reader, the history and the engine's truth alone: the look's state is then private to it. */
    constructor(
        reader: LuminousRingReader,
        history: LuminousPointHistory,
        enginePlaying: State<() -> Boolean>,
    ) : this(
        reader, history, enginePlaying, LuminousLight(), LuminousStageSignals(),
        StageLook(EmblemGeometry(), EmblemSparkThrower(), LuminousTrailRing()),
    )

    private val feed = LuminousFeed(reader, history, enginePlaying)

    val windowCount: Int get() = feed.windowCount
    val drawLine: Boolean get() = feed.drawLine

    val frameCallback: (Long) -> Unit = { frameNs -> onFrame(frameNs) }

    /**
     * The active renderer's geometry, sparks and trails. The ticker starts on the one it is given (the displayed
     * renderer's); the stage installs the other renderer's through [useLook] and never rebuilds the ticker, so a swap
     * keeps the history, the markers and the reader as they are.
     */
    private var look: StageLook<*> = look
    private val markers = SurgeMarkers()
    private val gestures = LuminousGestures()
    private var lastPlaying = false
    private var lastFrameNs = 0L
    private var everPlayed = false

    /**
     * Install the renderer [next] of [variant] as the displayed one. The stage calls it in the SAME step in which it
     * flips the renderer it draws, and only once [next]'s bitmaps have landed, so the new layers never draw
     * before their geometry and sparks are installed. The light takes the variant's turning and ceiling; the incoming
     * thrower is reset, so a swap back throws no burst of embers from its stale speed record; any gesture in flight
     * is the old renderer's and goes. Nothing else is touched: not the history, the reader, the surge markers or the
     * colours, so the thread's own course carries on across the swap. The incoming ring is armed (a ring the swap
     * released earlier is latched) and starts empty; the outgoing ring's sprites are not handed over, since the two
     * geometries differ ([LuminousLight.selectVariant]).
     */
    fun useLook(next: StageLook<*>, variant: LuminousVariant) {
        light.selectVariant(variant)
        next.resetSparks()
        next.trails.arm()
        look = next
        gestures.reset()
    }

    fun resetPicture() {
        feed.reset()
        lastFrameNs = 0L
        markers.reset()
        gestures.reset()
        look.resetSparks()
        light.kin.resetToRest()
        light.surge.reset()
        val playingNow = enginePlaying.value()
        lastPlaying = playingNow
        light.resetPicture(hushed = !playingNow && (everPlayed || signals.displayIndex >= 0))
    }

    private fun onFrame(frameNs: Long) {
        feed.poll(frameNs)
        stepLook(frameNs, feed.frame, feed.playing, feed.live)
    }

    private var seekAge = SEEK_HOLD_S
    private var lastTapCount = 0

    /** A scrub is in progress or a tap-seek landed within [SEEK_HOLD_S]: a seek may re-open the prewarm window. */
    private fun seeking(dt: Float): Boolean {
        if (signals.tapSeekCount != lastTapCount) {
            lastTapCount = signals.tapSeekCount
            seekAge = 0f
        } else {
            seekAge += dt
        }
        return signals.scrubbing || seekAge < SEEK_HOLD_S
    }

    /**
     * One frame of the stage's own values, on the frame clock only: the surge (kicked by the markers, derived
     * per tick from the engine's published transition truth and the display index), the rings' wind-up or brake, the
     * sparks, and the light (ballistics, colour, strands, trails, full scale, exposure).
     */
    private fun stepLook(frameNs: Long, frame: LuminousRingReader.Frame, playing: Boolean, live: Boolean) {
        val dt = if (lastFrameNs == 0L) 0f else min(MAX_FRAME_DT, (frameNs - lastFrameNs) / 1_000_000_000f)
        lastFrameNs = frameNs
        if (playing) everPlayed = true
        val kick = markers.onTick(
            dt, signals.prewarmActive, signals.crossfading, signals.sessionStarting, signals.sessionActive,
            seeking(dt), signals.entryId, signals.displayIndex, signals.queueSize,
            signals.skipDispatchCount, signals.skipDispatchDir, signals.restartCount,
        )
        // A kick on a not-live tick is held (about 1 s) until the first live tick, never erased by the brakes.
        if (kick != 0) light.surge.kick(kick, playing)
        light.surge.step(dt, playing, signals.sessionStarting)
        if (playing) light.kin.stepPlaying(dt) else light.kin.stepBraking(dt)
        // A seek moves the rings with the cog's own gestures, on this frame clock; a restart is a whip backward.
        look.stepGestures(
            gestures, dt, signals.tapSeekCount, signals.tapSeekDir, markers.restart, signals.scrubbing, signals.scrubDir,
            light.kin,
        )
        look.stepSparks(dt, light.kin.speedNow(playing), light.kin.sparks, rebase = playing != lastPlaying)
        lastPlaying = playing
        look.physics(dt, light.kin.sparks)
        light.update(
            dt = dt,
            live = live,
            playing = playing,
            hasStarted = everPlayed || signals.displayIndex >= 0,
            history = feed.history,
            heard = feed.heard,
            stampsPerSecond = feed.frame.stampsPerSecond,
            shape = look.shape,
            boreArea = look.shape.boreArea,
            trails = look.trails,
        )
    }
}

/**
 * One renderer's geometry and the thrower of its sparks, as the ticker steps them: the ticker
 * never learns which renderer it serves. The generics keep each thrower paired with the geometry it throws on.
 */
internal class StageLook<G : StageGeometry>(
    val geometry: G,
    val thrower: StageSparkThrower<G>,
    /** This renderer's ring of trail stamps, stepped by the light each tick and drawn by the renderer's layers. Always the renderer's own, never a default. */
    val trails: LuminousTrailRing,
) {
    /** The strand shape and the exposure's metered area the shared light reads. */
    val shape: StageGeometry get() = geometry

    fun stepSparks(dt: Float, v: Float, field: SparkField, rebase: Boolean) = thrower.step(dt, v, geometry, field, rebase)

    fun physics(dt: Float, field: SparkField) = thrower.physics(dt, geometry, field)

    fun resetSparks() = thrower.reset()

    @Suppress("LongParameterList")
    fun stepGestures(
        gestures: LuminousGestures,
        dt: Float,
        tapSeekCount: Int,
        tapSeekDir: Float,
        restart: Boolean,
        scrubbing: Boolean,
        scrubDir: Float,
        kin: TurningKinematics,
    ) = gestures.step(dt, tapSeekCount, tapSeekDir, restart, scrubbing, scrubDir, kin, thrower, geometry)
}

/**
 * A renderer on the stage's shared stack: the geometry it lends the light,
 * its own sparks, its prerendered bitmaps and the drawing of its own parts. What is NOT here is shared and lives once:
 * the reader and history, [LuminousLight] (ballistics, exposure, strands, palette, full scale, the surge, the gestures),
 * the bloom layers, the lit background with its `DstIn` mask, the hush and the grain.
 */
internal interface StageRenderer {
    /** The geometry and sparks the ticker steps while this renderer is the stage's. */
    val look: StageLook<*>

    /** The metal is installed right now (a snapshot state: the rings' arrival fade derives from it). */
    val hasMetal: Boolean

    /** Bumped by [release]; a caller that re-issues a failed render re-issues it only while this is unchanged. */
    val epoch: Int

    /**
     * Fit to the stage's size. [floorPx] is the control/lyrics area's top (at full LUMINOUS descent) in the stage's pixels, infinite until known (the
     * Emblem fits above it; the great cog ignores it). @return true when the prerendered bitmaps must be rendered again.
     */
    fun layout(w: Float, h: Float, density: Float, marginPx: Float, floorPx: Float = Float.POSITIVE_INFINITY): Boolean

    /**
     * Render the size-dependent bitmaps once, off the main thread, and swap them in; the replaced set is recycled. A set
     * superseded by a cancellation or by [release] while it rendered is freed, never installed; an out-of-memory
     * render is caught and leaves the metal as it was. Renders are serialized process-wide (one at a time).
     * @return true only when a fresh set was installed.
     */
    suspend fun prerender(): Boolean

    /**
     * Free every bitmap this renderer holds (it was swapped out, the stage was disposed, or the app went to the
     * background) AND supersede any render still in flight: its set will be freed, never installed. The same
     * epoch stops the trail worker and frees the ring of stamps, which regrows when the stage returns.
     */
    fun release()

    /**
     * Free the installed bitmaps WITHOUT touching a render in flight (no epoch bump): the cleanup of a swap that did not
     * land. [release] here would kill the successor's render.
     */
    fun discard()

    /** The thread's light for one [layer]: the ring's stamps, or a light field as a tinted quad ([LuminousThreadPainter.drawTrails]). */
    fun drawTrails(canvas: android.graphics.Canvas, light: LuminousLight, layer: TrailLayer)

    /** The lit mask's field, the worker's newest (null before the first, or when nothing lights a cover). */
    fun maskField(): Sprite?
}

/** One prerender at a time, across both renderers (the Emblem's metal is about 18 MB a set on a 1080 px wide phone, the cog's about 2 MB). */
private val RenderGate = Mutex()

private const val PRERENDER_TAG = "LuminousPrerender"

/** The prerender's fault is logged once (the retry may meet it again). */
@Volatile
private var prerenderFaultLogged = false

/**
 * Renders a renderer's bitmaps off the main thread and returns them, or null when they are no longer wanted. `withContext`
 * throws on resume when the caller was cancelled while the block ran, even if the block had already produced its value;
 * so the result is captured inside the block, and a cancellation that lands after the render finished frees that set
 * through [free] before it is rethrown. A set whose renderer was released meanwhile (its epoch moved: [stale]) is freed
 * and null returned. A superseded render therefore leaks nothing.
 *
 * Renders run one at a time ([RenderGate]): a render that follows a cancelled one waits for it to unwind (and free the
 * set it had finished) before it begins, so churn never has two renders at once. A render that runs out of memory
 * holds no set to free: the [OutOfMemoryError] is caught here, [render]'s own partial work is its own to drop, and null
 * is returned; the caller leaves its metal as it was, and does not render again until the next trigger (a resize, a
 * pick, a return from the background). A [RuntimeException] from the render takes the same path (as the lanes
 * have it): `out` is freed if one was built, a line is logged once per process, and null is returned. Cancellation is
 * a [RuntimeException] too and is rethrown first, so its catch comes before this one.
 */
internal suspend fun <T : Any> prerenderOffThread(
    stale: () -> Boolean,
    free: (T) -> Unit,
    render: suspend CoroutineScope.() -> T,
): T? {
    var out: T? = null
    try {
        RenderGate.withLock { withContext(Dispatchers.Default) { out = render() } }
    } catch (e: CancellationException) {
        out?.let(free)
        throw e
    } catch (e: OutOfMemoryError) {
        out?.let(free)
        return null
    } catch (e: RuntimeException) {
        // A fault in a render must not leave the effect and end the process (the lanes do the same): free what it
        // held, log once, return null; the caller leaves its metal as it was and the single retry applies. Cancellation is
        // rethrown above (it is a RuntimeException too, and its catch comes first).
        out?.let(free)
        if (!prerenderFaultLogged) {
            prerenderFaultLogged = true
            Log.w(PRERENDER_TAG, "a prerender was dropped: ${e.javaClass.simpleName}")
        }
        return null
    }
    val fresh = out ?: return null
    if (stale()) {
        free(fresh)
        return null
    }
    return fresh
}

/**
 * The stage's one holder of its renderers (the stage owns them): both renderers, which one is displayed, the
 * lifecycle flags and the size the metal is fitted to. Created by [rememberLuminousMetalHolder] INSIDE [LuminousStage], so
 * the metal and the trails are rendered on entering LUMINOUS and released when the stage leaves composition, as well as on
 * ON_STOP. NORMAL and COLLAPSED hold none of it. The one exception is the Player Visualizer's band
 * ([SoundingLineBand], toggle on): it holds a [FilamentThread] of its own, a ring of trail stamps and no metal, released on
 * ON_STOP and on leaving composition as this holder's are.
 *
 * Memory: one set is held while the stage is shown (the Emblem's about 18 MB, or the cog's about 2 MB); two exist only inside
 * a swap, and none while the app is backgrounded or the stage has left composition.
 */
@Stable
internal class LuminousMetalHolder(variant: LuminousVariant, startedNow: Boolean) {
    val emblem = EmblemRenderer()
    val cog = FilamentCogRenderer()

    /** The renderer on show: it follows the pick only once the incoming one's bitmaps have landed. */
    var displayed by mutableStateOf(variant)
        internal set

    /** The app is at least STARTED. The metal is not built while it is false. */
    var started by mutableStateOf(startedNow)
        internal set

    /**
     * Counts an ON_START that follows a stop (or the holder's first start when it was made before the lifecycle started), never
     * a replayed one: the render effects are keyed on it, so each return from the background restarts them.
     */
    var startCount by mutableIntStateOf(0)
        internal set

    /** Bumped when the METAL's inputs change (the layout's "changed"): re-keys the render effects. */
    var layoutStamp by mutableIntStateOf(0)
        internal set

    /**
     * Bumped by [onFloor] when the floor moves while the cog is displayed: the swap effect (which lays the incoming Emblem out
     * once) re-keys on it, so a pending swap is fitted to the new floor, without re-rendering the displayed cog.
     */
    var floorStamp by mutableIntStateOf(0)
        internal set

    /** The root size the metal is fitted to (width, height), written by [onRootSize]. Plain, read by the render effects. */
    internal val size = FloatArray(2)
    internal var density = 1f
    internal var marginPx = 0f

    /**
     * Called, on the main thread, in the same step that the displayed renderer flips (`useLook` on the stage's ticker).
     * Set by the stage while it is composed; null before then.
     */
    internal var landing: ((StageRenderer, LuminousVariant) -> Unit)? = null

    val current: StageRenderer get() = rendererOf(displayed)

    fun rendererOf(v: LuminousVariant): StageRenderer = if (v == LuminousVariant.FILAMENT_COG) cog else emblem

    /** The controls' top in the stage's pixels (infinite until measured), the Emblem's floor. */
    internal var floorPx = Float.POSITIVE_INFINITY

    /** Fit the displayed renderer to the root size; the metal is re-rendered only when its own inputs changed. */
    fun onRootSize(w: Float, h: Float) {
        size[0] = w
        size[1] = h
        if (current.layout(w, h, density, marginPx, floorPx)) layoutStamp++
    }

    /**
     * The control/lyrics area's top became known or changed: fit again at the same size. @return true only when the
     * Emblem's own geometry (its [EmblemGeometry.ro], [EmblemGeometry.cy] or [EmblemGeometry.cx]) actually moved while it is the
     * displayed renderer: a floor that does not bind changes nothing, so the caller starts a new layout generation (the
     * trails' fade) only on a real move. The metal is re-rendered through [layoutStamp] only if the ring's size changed.
     */
    fun onFloor(floor: Float): Boolean {
        if (floor == floorPx) return false
        floorPx = floor
        if (size[0] <= 0f) return false
        val g = emblem.geometry
        val ro = g.ro
        val cy = g.cy
        val cx = g.cx
        val metalChanged = current.layout(size[0], size[1], density, marginPx, floorPx)
        if (metalChanged) layoutStamp++
        if (current !== emblem) floorStamp++
        return current === emblem && (g.ro != ro || g.cy != cy || g.cx != cx)
    }

    fun release() {
        emblem.release()
        cog.release()
    }
}

/** The air between the Emblem's ears' outer edge and the content gutter. */
internal val EARS_GUTTER_CLEARANCE = 4.dp

/** A floor change is applied once it has held this long (the Vigil row's 180 ms fade moves it every frame). */
private const val FLOOR_SETTLE_MS = 250L

/**
 * Remembers the [LuminousMetalHolder] and runs its effects: the ON_STOP release and
 * ON_START restart, the pre-warm-then-swap of a variant pick, the prerender of the displayed renderer with its
 * one retry, and the release when the stage leaves composition.
 *
 * The lifecycle observer: ON_STOP / ON_START, the pattern of the Glass Vigil ambient (AmbientStyleGlassVigil.kt). The
 * prerendered metal is not held while backgrounded: ON_STOP releases both renderers' sets and rings through the same
 * `release` as the swap and the disposal (it also supersedes a render in flight); ON_START re-arms the displayed
 * renderer's ring and re-renders by the effects, which are keyed on `startCount`.
 *
 * Pre-warm, then swap: the pick's renderer is fitted and prerendered at the current size while the displayed one
 * stays displayed; when it has landed, the stage's ticker follows in the same step the flip happens ([landing]), and only
 * then is the outgoing renderer's metal released. A reversed or changed pick cancels the render in flight, a resize
 * starts it again (as does a move of the Emblem's floor while the cog is displayed, `floorStamp`: the incoming Emblem is
 * fitted to the new floor), a return from the background resumes a swap the stop interrupted. The flip happens ONLY when the
 * render reports that it installed a set, so the displayed renderer is never replaced by one without metal; a cleanup of
 * a swap that did not land frees only an installed set and never supersedes the successor's render (`discard`).
 */
@Composable
internal fun rememberLuminousMetalHolder(variant: LuminousVariant): LuminousMetalHolder {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val holder = remember { LuminousMetalHolder(variant, lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) }
    val density = LocalDensity.current
    val voxDims = LocalVoxDimensions.current
    // The ears' outer edge stays clear of the page's CONTENT
    // gutter (the inset the seekbar and the content use, `horizontalPadding`) by [EARS_GUTTER_CLEARANCE], not the spacer
    // gutter of the screen class (the mock's 10 px). The thread may still run past it.
    holder.density = density.density
    holder.marginPx = with(density) { (voxDims.horizontalPadding + EARS_GUTTER_CLEARANCE).toPx() }

    DisposableEffect(lifecycle, holder) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> {
                    holder.current.look.trails.arm()
                    // `addObserver` replays ON_START to an observer added while the lifecycle is already started; the holder
                    // is then already `started` (it was made from the lifecycle's state), and counting the replay would key the
                    // render effects a second time and queue one wasted pass ahead of the real one. Only a start that follows a
                    // stop (or a holder made before the lifecycle started) is a new start.
                    val wasStarted = holder.started
                    holder.started = true
                    if (!wasStarted) holder.startCount++
                }
                Lifecycle.Event.ON_STOP -> {
                    holder.started = false
                    holder.release()
                }
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    // Every renderer's bitmaps and trails are freed when the stage leaves composition.
    DisposableEffect(holder) { onDispose { holder.release() } }

    LaunchedEffect(variant, holder.layoutStamp, holder.startCount, holder.floorStamp) {
        if (variant == holder.displayed) return@LaunchedEffect
        val incoming = holder.rendererOf(variant)
        if (holder.size[0] <= 0f) {
            holder.landing?.invoke(incoming, variant)
            holder.displayed = variant
            return@LaunchedEffect
        }
        if (!holder.started) return@LaunchedEffect   // no metal is built while backgrounded; ON_START re-keys this effect
        try {
            incoming.layout(holder.size[0], holder.size[1], holder.density, holder.marginPx, holder.floorPx)
            // The incoming renderer's render that does not land (an out-of-memory, a stale set) is re-issued ONCE, as the
            // displayed renderer's is: only while the pick is unchanged (this effect is keyed on it) and the renderer's epoch
            // has not moved. A cancellation is not a failure.
            val began = incoming.epoch
            if (incoming.prerender() || (holder.started && incoming.epoch == began && incoming.prerender())) {
                val outgoing = holder.current
                holder.landing?.invoke(incoming, variant)
                holder.displayed = variant
                outgoing.release()
            }
        } finally {
            if (holder.displayed != variant) incoming.discard()
        }
    }
    // The displayed renderer's bitmaps are prerendered ONCE per size, off the main thread, and turned or tinted per frame.
    // Keyed on `startCount` too: re-rendered on ON_START after the background released it, and not while stopped.
    // It renders the renderer displayed WHEN IT RUNS, so a swap that landed meanwhile cannot have the outgoing renderer's
    // metal installed again. A render that does not land (an out-of-memory, or a stale set) is re-issued ONCE, and
    // only while the same renderer is still the displayed one and its epoch has not moved (a released or swapped-out
    // renderer is never retried). A cancellation is not a failure.
    LaunchedEffect(holder.layoutStamp, holder.startCount) {
        if (!holder.started) return@LaunchedEffect
        val r = holder.current
        val began = r.epoch
        if (!r.prerender() && holder.size[0] > 0f && holder.started && holder.current === r && r.epoch == began) {
            r.prerender()
        }
    }
    return holder
}

/**
 * What the stage reads of the engine's published truth to derive the surge, written by the screen
 * each composition and read by the frame callback. Plain fields, no state: the ticker reads them every frame, so a
 * change needs no invalidation.
 */
internal class LuminousStageSignals {
    /** The transition activity is anything but INACTIVE (the prewarm window is open). */
    @JvmField var prewarmActive = false

    /** The queue snapshot's policy is CROSSFADE (the Engine reports it only while a Passage really mixes). */
    @JvmField var crossfading = false

    /** A session start is in flight (the cold start; USB only: HERETICAL never raises it). */
    @JvmField var sessionStarting = false

    /** A playback session exists (paused counts): it rising from false is a start from STOPPED on either route. */
    @JvmField var sessionActive = false

    /** Increments on every KNOWN restart of the track (a forward skip under repeat-one), the screen's own event. */
    @JvmField var restartCount = 0

    /** The current entry's identity (`displayOrder[currentDisplayIndex].entryId`), -1 with none: a change of it is a track change. */
    @JvmField var entryId = -1L

    /** The queue's current display index, -1 with no queue; used for DIRECTION only (a queue edit never surges). */
    @JvmField var displayIndex = -1

    /** Increments on every pager skip dispatch (the screen's event), and the direction of the last one, +1 or -1. */
    @JvmField var skipDispatchCount = 0
    @JvmField var skipDispatchDir = 1

    /** Increments on every tap-seek, and its direction (the same signal `TransportControls` receives). */
    @JvmField var tapSeekCount = 0
    @JvmField var tapSeekDir = 0f

    /** A seekbar drag is in progress, and its direction -1, 0 or +1 (the same signals `TransportControls` receives). */
    @JvmField var scrubbing = false
    @JvmField var scrubDir = 0f

    /** The number of tracks in the display order (a wrap is read as the skip it is). */
    @JvmField var queueSize = 0
}

/**
 * The Luminous stage: the waveform on the photographic background, lit by the music, drawn by one of two
 * renderers on ONE stack. [variant] picks the Emblem (the waveform inside three turning rings and two ears) or the
 * Filament and Cog (the thread running free across the stage, a great out-of-focus cog before it).
 * It fills the WHOLE Now Playing screen, as the mock's window does (the waveform is the hero): the Emblem
 * centres at 46% of the screen's height with its ears near the
 * screen's edges, and the cog spans the screen's long axis, its teeth cropped by the edge. The stage is a root sibling
 * below the screen's content, so the header, the picker, the chevron, the seekbar and the transport draw over it, and
 * it carries no pointer node: its gestures live on a layer over the pager container (NowPlayingScreen).
 *
 * Timing. The frame loop (`withFrameNanos`) runs ONLY while [running] and the host lifecycle is STARTED, so a screen
 * that is off or an app in the background draws and polls nothing; with no poll the ring's 500 ms lease lapses and the
 * producers disarm themselves (section 5.1). Each frame polls the reader once.
 *
 * Truth. Nothing is latched: every tick derives its picture from the frame. A stage with nothing owned (or no content
 * placed yet), or with the engine paused or stopped, settles flat (the thread over a fifth of a second, the picture to
 * a hush); an engine that is playing while the frame is not (a USB stall, section 5.2 U10) keeps the stalled window.
 * A refused or faulted read arrives as an empty, not-ok frame and the stage simply settles. A point whose full-scale
 * FLAG is set flashes the inner ring (the Emblem's; the free thread draws no ring); DSD carries no flag and has no
 * full-scale ring, only the density.
 *
 * The renderer seam. A [StageRenderer] lends the shared stack its geometry, its sparks, its prerendered bitmaps and the
 * drawing of its own parts; the reader, history, light, ticker, bloom layers, lit background, hush and grain are the
 * stage's and exist once. The stage owns its renderers: both are created with it and released when it leaves
 * composition or the app stops; only the displayed one keeps bitmaps and a ring.
 *
 * A swap of [variant] is pre-warmed, then swapped. The incoming renderer is fitted and prerendered at the current
 * size, off the main thread, while the OUTGOING renderer stays the displayed one (its look, its turning, its layers).
 * Only when the incoming bitmaps have landed does the stage, in one step, install the incoming look on the SAME ticker
 * (`useLook`) and flip the renderer it draws; the outgoing bitmaps are released after that. A pick that reverses or
 * changes before the landing cancels the pending render and frees what it built; a resize restarts it at the new size.
 * With nothing displayed yet (the first entry) the pick is shown at once and renders as the stage is sized; the entry
 * fade covers it. The swap never clears the history or resets the reader, so the thread carries on.
 *
 * Layers (back to front), the Emblem: the echo rings, the metal and axis, the thread's pool on the rings and the
 * still-water reflection (all in the metal layer); three bloom layers at fixed radii; the crisp sparks, trails,
 * thread, full scale. The Filament and Cog's are in [FilamentCogLayers]. The hush and the grain are the screen's own
 * overlay sibling ([LuminousHushAndGrain]), above the stage and as far-reaching as the ambient; the lit background
 * is the screen's own sibling too ([LuminousLitBackground]), reading [light].
 *
 * Allocation. The history (with its additive fields), the strands, the paths, the paints, the prerendered bitmaps and the
 * frame callback are built once (the bitmaps are prerendered off the main thread once per size). A tick allocates a
 * little: the reader's small Presentation per poll, a result's sprites from a lane, and
 * the two shader objects that pair each new light field with the ring or the cover (`EmblemPainter.drawPool`,
 * [LuminousLitBackground]).
 *
 * @param reader the facade the view model exposes; one surface at a time polls it (this stage in LUMINOUS; outside LUMINOUS
 *   and the embedded pane, the Player Visualizer, only when its toggle is on).
 * @param running the level is LUMINOUS (the caller composes the stage while it fades out; on a chevron exit it stops
 *   polling at once, but on a player close the level is kept, so it polls through the closing crossfade's fade-out).
 * @param enginePlaying the engine's own playing truth (session active and not paused), read per tick.
 * @param light the shared light, also read by the lit background.
 * @param signals the engine's published transition truth for the surge.
 * @param artworkUri the displayed track's cover, for the thread's colours.
 * @param variant the pick: the renderer to show. The stage holds its own [LuminousMetalHolder], whose pre-warm-then-swap
 *   follows this value.
 */
@Composable
internal fun LuminousStage(
    reader: LuminousRingReader,
    running: Boolean,
    enginePlaying: () -> Boolean,
    light: LuminousLight,
    signals: LuminousStageSignals,
    artworkUri: String?,
    fallbackArtist: String,
    variant: LuminousVariant,
    modifier: Modifier = Modifier,
) {
    // The stage owns its renderers. The metal and the trails come into being with it and are freed when it leaves.
    val metal = rememberLuminousMetalHolder(variant)
    val emblem = metal.emblem
    val cog = metal.cog
    val started = metal.started
    val history = remember { LuminousPointHistory() }
    // What is drawn follows the pick only once the incoming renderer's bitmaps have landed (the holder's swap).
    val displayed = metal.displayed
    val renderer: StageRenderer = metal.current
    val activeRenderer = rememberUpdatedState(renderer)
    val enginePlayingNow = rememberUpdatedState(enginePlaying)
    // The ticker starts on the displayed renderer's look; the holder's renderers live as long as the stage.
    val ticker = remember { StageTicker(reader, history, enginePlayingNow, light, signals, metal.current.look) }
    val density = LocalDensity.current
    // The Emblem fits above the top of the control/lyrics area at full descent ([LuminousLight.controlsRestTop], written
    // from the transport wrapper's placement), in the stage's own pixels: that top less the stage's root top, observed as ONE
    // figure (both are snapshot values, so a change of either, a rotation, the system inset, the Vigil countdown row, a taller
    // verse band, arrives the same way). It is constant through the controls' glide and fade. It is read through a snapshot flow
    // (no recomposition per frame): the first measurement is applied at once, so the entry does not wait; later changes are
    // applied once the value has SETTLED for [FLOOR_SETTLE_MS] (an animating row moves it every frame; `collectLatest` drops the
    // superseded wait), so the metal is re-rendered once per settled change. A new layout generation (the trails' fade, so
    // those rasterised under the old geometry do not draw misplaced) starts only when the Emblem's geometry actually moved.
    LaunchedEffect(metal, light) {
        snapshotFlow { light.controlsRestTop - light.stageRootY }.collectLatest { floor ->
            if (!metal.floorPx.isInfinite()) delay(FLOOR_SETTLE_MS)
            if (metal.onFloor(floor)) light.layoutGeneration++
        }
    }
    // Each renderer's metal fades in over 300 ms from the moment it exists. The target is derived from
    // the metal's presence (never latched: an ON_STOP release returns it to 0). It scales the METAL's draw alpha only;
    // the thread is untouched. It is read in the draw lambdas, so a frame never recomposes. The stage owns the metal,
    // so it starts at 0 on entry and the arrival fades the rings in as their prerender lands.
    val emblemArrival = animateFloatAsState(
        targetValue = if (emblem.hasMetal) 1f else 0f,
        animationSpec = tween(300),
        label = "luminousEmblemArrival",
    )
    val cogArrival = animateFloatAsState(
        targetValue = if (cog.hasMetal) 1f else 0f,
        animationSpec = tween(300),
        label = "luminousCogArrival",
    )

    // The thread's colours from the cover, drifting over about a second.
    LuminousThreadPaletteEffect(artworkUri, fallbackArtist, light)

    // The lit background reads the displayed renderer's mask field; `activeRenderer` is a state, so a swap follows.
    DisposableEffect(light) {
        light.maskField = { activeRenderer.value.maskField() }
        onDispose { light.maskField = null }
    }

    // A swap that lands (the holder's pre-warm-then-swap) installs the incoming look on THIS ticker in the same step it
    // flips the displayed renderer. The first composition's renderer gives the light its variant.
    DisposableEffect(metal, ticker) {
        metal.landing = { r, v -> ticker.useLook(r.look, v) }
        onDispose { metal.landing = null }
    }
    LaunchedEffect(Unit) { ticker.useLook(metal.current.look, metal.displayed) }

    LaunchedEffect(running, started) {
        ticker.resetPicture()
        if (!running || !started) return@LaunchedEffect
        reader.reset()
        while (true) withFrameNanos(ticker.frameCallback)
    }

    Box(
        modifier = modifier
            .then(if (displayed == LuminousVariant.FILAMENT_COG) Modifier.clipToBounds() else Modifier)   // the great cog is cropped by the stage's own edge
            .onSizeChanged {
                // The stage fills the screen's root box, so its size is the root's: the holder fits the metal to it,
                // and the stage keeps the stroke unit. A new geometry is a new layout generation, so the trails
                // rasterised in the old one fade out by the stream's identity instead of drawing misplaced.
                light.strokeUnit = density.density
                light.layoutGeneration++
                metal.onRootSize(it.width.toFloat(), it.height.toFloat())
            }
            .onGloballyPositioned {
                val p = it.positionInRoot()
                light.stageRootX = p.x
                light.stageRootY = p.y   // a snapshot value: the floor flow above sees a change of it as it sees the controls' top
            },
    ) {
        if (displayed == LuminousVariant.FILAMENT_COG) {
            FilamentCogLayers(cog, light, arrival = { cogArrival.value })
        } else {
            // Layer 0: the metal at rest, the wear turning under the fixed light, the metal catching the thread, the axis.
            Canvas(modifier = Modifier.fillMaxSize()) {
                light.tick.intValue   // observe: redraw on each frame tick, never recompose
                drawIntoCanvas { c -> emblem.drawMetal(c.nativeCanvas, light, emblemArrival.value) }
            }
            // Bloom at three widths: pre-blurred stroke layers at FIXED radii (no animated blur, no per-frame renderEffect).
            LuminousBloomLayers(emblem::drawTrails, light)
            // The crisp light: sparks, the trails, the present thread, full scale, then the hush and the grain.
            Canvas(modifier = Modifier.fillMaxSize()) {
                light.tick.intValue
                drawIntoCanvas { c ->
                    val nc = c.nativeCanvas
                    if (emblem.geometry.width > 0f) emblem.drawLights(nc, light)
                }
            }
        }
    }
}

/**
 * The three blooms both renderers share (the mock's three bloom widths), the worker's blurred light fields at 2, 5
 * and 12 dp, each a tinted bilinear quad of its owner's own trails ([drawTrails]: a renderer's, or the Player Visualizer
 * band's thread). No blur runs per frame.
 */
@Composable
internal fun LuminousBloomLayers(drawTrails: (android.graphics.Canvas, LuminousLight, TrailLayer) -> Unit, light: LuminousLight) {
    Canvas(modifier = Modifier.fillMaxSize()) {
        light.tick.intValue   // observe: redraw on each frame tick, never recompose
        drawIntoCanvas { c ->
            val nc = c.nativeCanvas
            drawTrails(nc, light, TrailLayer.BLOOM_FINE)
            drawTrails(nc, light, TrailLayer.BLOOM_MID)
            drawTrails(nc, light, TrailLayer.BLOOM_WIDE)
        }
    }
}

/**
 * The tail of the picture: the hush ("paused: the whole picture sinks to a hush", half dark at full hush), then the
 * grain, which is drawn only once the stage has fully arrived. [h] is the REACH, not the stage's height: the overlay
 * draws down to the ambient's own reach, so the hush and the grain end where the ambient does. The hush is a `drawColor`
 * inside a clip of that rect (unclipped it would fill the whole window, above the box too, where the ambient is fenced),
 * and it carries the stage's arrival [progress] itself, since no layer fades it.
 */
internal fun drawHushAndGrain(nc: android.graphics.Canvas, light: LuminousLight, progress: Float, grain: android.graphics.Paint, w: Float, h: Float) {
    if (light.hush > 0.004f) {
        nc.save()
        nc.clipRect(0f, 0f, w, h)
        nc.drawColor(EmblemPainter.argbF(HUSH_ALPHA * light.hush * progress, 3, 4, 6))
        nc.restore()
    }
    if (progress >= 1f) nc.drawRect(0f, 0f, w, h, grain)
}

/**
 * The hush and the grain, over the stage and as far as the ambient reaches.
 * The screen's root box ends at the Scaffold's inner padding while the ambient paints
 * on, over the vacated bottom bar, to [AMBIENT_BOTTOM_REACH] times its height; hush and grain drawn inside the stage's
 * canvas ended at the box and made the edge. This is a plain draw with no layer (as the veil is), so nothing bounds it
 * to the box, and it is composed immediately after the stage so it stays below the content column. The stage's arrival
 * [progress] is read in the draw phase.
 *
 * The grain's OVERLAY blends against what is already on the window's canvas there, the opaque ambient, as inside the
 * stage at full arrival; its shader is in this canvas's coordinates, which are the stage's (both fill the box), so the
 * texture's phase is unchanged.
 */
@Composable
internal fun LuminousHushAndGrain(light: LuminousLight, progress: () -> Float, modifier: Modifier = Modifier) {
    val grainPaint = remember { LuminousGrain.paint(LuminousGrain.tile()) }
    // Its own graphics layer (no alpha, no offscreen), so the per-frame tick read invalidates this layer only.
    Canvas(modifier = modifier.fillMaxSize().graphicsLayer()) {
        light.tick.intValue   // observe: redraw on each frame tick, never recompose
        drawIntoCanvas { c ->
            if (size.width > 0f) drawHushAndGrain(c.nativeCanvas, light, progress(), grainPaint, size.width, size.height * AMBIENT_BOTTOM_REACH)
        }
    }
}

/** A frame longer than this (a hitch, a resume) steps the look by this much, never a jump. */
internal const val MAX_FRAME_DT = 0.05f

/** A tap-seek holds the prewarm-edge gate this long. */
private const val SEEK_HOLD_S = 1.5f

/** Each bloom layer's alpha (the mock: 0.32 for the narrowest, 0.42 for the middle; the widest is `0.35 + 0.25 glow`). */
internal val BLOOM_GAIN = floatArrayOf(0.32f, 0.42f, 0.35f)

/** The bloom layers draw every third age, so they carry three times the light each (blurred, so the gaps do not show). */
internal const val BLOOM_ENERGY = 3f

/** The bloom fields' strokes are widened to feed their blur. */
internal const val BLOOM_FATTEN = 2.5f

/** The crisp trails' own alpha (the mock draws the trail canvas at 0.85). */
internal const val TRAIL_GAIN = 0.85f

/** The mask draws every sixth stamp, fat, so the blurred glow it makes is wide and even. */
internal const val MASK_EVERY = 6

/** The blooms and the Cog's wrap keep every third stamp. */
internal const val BLOOM_EVERY = 3
internal const val MASK_GAIN = 2.2f
internal const val MASK_FATTEN = 9f

/** The hush darkens the picture to half at full hush (the mock). */
internal const val HUSH_ALPHA = 0.5f
