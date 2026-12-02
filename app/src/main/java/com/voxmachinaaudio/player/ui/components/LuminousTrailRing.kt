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

import android.graphics.Bitmap
import android.util.Log
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

/*
 * The thread's trails as a ring of STAMPS: the bar is a visualizer for meditation, correlative to the music, pretty and smooth,
 * not a measuring instrument. Re-tracing about 22 past
 * strands a frame as anti-aliased paths cost some 1.7 ms of RenderThread each; so every [LuminousStrands.AGE_STEP_S] of
 * AUDIO time the present strand is snapshotted and rasterised ONCE, on a worker lane, into sprites, and each frame
 * only draws the live sprites as scaled and faded quads. The present line itself is a worker sprite too, drawn one frame
 * late. The geometry rasterised is the strand's own (LuminousTrailRaster).
 */

/** Which layer a trail draw feeds: the crisp light, or one of the light fields drawn as tinted quads (the three blooms, the Cog's wrap). */
internal enum class TrailLayer { CRISP, BLOOM_FINE, BLOOM_MID, BLOOM_WIDE, WRAP }

/** A rasterised picture: [bitmap] covers the stage's pixels from ([left], [top]) at scale 1, [reduction] stage pixels to a sprite pixel. */
internal class Sprite(
    @JvmField val bitmap: Bitmap,
    @JvmField val left: Float,
    @JvmField val top: Float,
    @JvmField val reduction: Int,
)

/**
 * The light FIELDS of the present line for one tick, coverage the field thread has built from the present strand and
 * the live stamps and blurred with the stack kernel: the three blooms (2 dp, 5 dp and 12 dp) and the
 * lit mask. Each is at its own reduction (raised while the box would exceed [LuminousTrailRaster.FIELD_MAX_PX]). The
 * mask is null when nothing draws it. The Cog's wrap is the wide bloom's sprite again at [wrapGain] of its gain
 * (the glow taken at the snapshot).
 */
internal class LightFields(
    @JvmField val bloomFine: Sprite,
    @JvmField val bloomMid: Sprite,
    @JvmField val bloomWide: Sprite,
    @JvmField val wrapGain: Float,
    @JvmField val mask: Sprite?,
) {
    fun bitmaps(out: (Bitmap) -> Unit) {
        out(bloomFine.bitmap)
        out(bloomMid.bitmap)
        out(bloomWide.bitmap)
        mask?.let { out(it.bitmap) }
    }
}

/**
 * The present line's sprites: the crisp light (ARGB, keylines and all) and the [fields]. The two come from two
 * threads and are replaced independently, so either is null until its first arrives and one may lag the other a frame.
 */
internal class PresentSprites(
    @JvmField val crisp: Sprite?,
    @JvmField val fields: LightFields?,
) {
    val mask: Sprite? get() = fields?.mask

    fun of(layer: TrailLayer): Sprite? = when (layer) {
        TrailLayer.CRISP -> crisp
        TrailLayer.BLOOM_FINE -> fields?.bloomFine
        TrailLayer.BLOOM_MID -> fields?.bloomMid
        TrailLayer.BLOOM_WIDE -> fields?.bloomWide
        TrailLayer.WRAP -> fields?.bloomWide
    }

    /** The alpha a [layer]'s sprite is drawn at: 1, but the wrap's share of the wide bloom. */
    fun gainOf(layer: TrailLayer): Float = if (layer == TrailLayer.WRAP) fields?.wrapGain ?: 0f else 1f
}

/**
 * One trail: the present strand as it was at [birth] (audio seconds). The crisp [stroke] and [ribbon] are ALPHA_8 coverage
 * rasterised once and tinted at draw time. The strand itself ([x], [y], [t]) is kept, immutable, for the worker's light
 * fields: they draw the stamp again each tick, at its age, on every [BLOOM_EVERY]th ([MASK_EVERY]th for the mask)
 * by [seq]. Bitmaps are never rewritten in place.
 */
internal class TrailStamp(
    @JvmField val seq: Int,
    @JvmField val streamEpoch: Int,
    @JvmField val birth: Double,
    @JvmField val lv: Float,
    @JvmField val ribbonArea: Float,
    @JvmField val pathLength: Float,
    @JvmField val vx: Float,
    @JvmField val vy: Float,
    @JvmField val x: FloatArray,
    @JvmField val y: FloatArray,
    @JvmField val t: FloatArray,
    /** The strand's box (the ribbon included) at scale 1. */
    @JvmField val minX: Float,
    @JvmField val maxX: Float,
    @JvmField val minY: Float,
    @JvmField val maxY: Float,
    @JvmField val stroke: Sprite,
    @JvmField var ribbon: Sprite?,
) {
    /** The audio second the ring took the stamp in: the 25 ms ramp-in counts from it, so a stamp is born under the present line. */
    @JvmField var bornAt = 0.0

    /** 1 while the stamp's stream is the current one; eases to 0 in 150 ms once it is not (derived each tick). */
    @JvmField var fade = 1f

    /** This tick's alpha of the stamp: its age's fall, the ramp-in, the fade and the taper at the tail. */
    @JvmField var level = 0f

    /** The ribbon's share of [level]: 1 for the youngest [LuminousTrailRing.FILL_SLOTS] ages, then a smooth fall to 0. */
    @JvmField var fill = 0f

    /** The shrink about ([vx], [vy]) of the stamp's age. */
    @JvmField var scale = 1f

    fun bitmaps(out: (Bitmap) -> Unit) {
        out(stroke.bitmap)
        ribbon?.let { out(it.bitmap) }
    }
}

/**
 * What a worker hands back for one snapshot: thread A's [crisp] sprite, thread B's [fields] or thread C's
 * [stamp]; the other parts are null. [epoch] is the ring's at the snapshot.
 */
internal class TrailFrame(
    @JvmField val epoch: Int,
    @JvmField val crisp: Sprite?,
    @JvmField val fields: LightFields?,
    @JvmField val stamp: TrailStamp?,
) {
    fun free() {
        crisp?.bitmap?.recycle()
        fields?.bitmaps { it.recycle() }
        stamp?.bitmaps { it.recycle() }
    }
}

/**
 * A copy of the present strand (slot 0) and what its drawing needs, taken on the main thread for the worker: the worker
 * reads nothing live. Pooled by each worker lane (the three lanes never share one), so a tick allocates none.
 */
internal class StrandSnapshot(@JvmField val points: Int) {
    @JvmField val x = FloatArray(points)
    @JvmField val y = FloatArray(points)
    @JvmField val t = FloatArray(points)
    @JvmField val hi = FloatArray(points)
    @JvmField val lo = FloatArray(points)
    @JvmField var lv = 0f
    @JvmField var bandArea = 0f
    @JvmField var ribbonArea = 0f
    @JvmField var pathLength = 0f

    /** The exposure at the snapshot, and the thread colour at it (RGB, opaque); the crisp sprite bakes both, the others are tinted at draw. */
    @JvmField var exposure = 1f
    @JvmField var rgb = 0
    @JvmField var density = 1f
    @JvmField var vx = 0f
    @JvmField var vy = 0f

    /** What the light fields bake, taken at the snapshot: the trails' gain, the glow, the hush, the mask's blur and the renderer's edge fade. */
    @JvmField var trailGain = 0f
    @JvmField var glow = 0f
    @JvmField var hush = 0f
    @JvmField var maskSigmaPx = 0f
    @JvmField var edgeFadePx = 0f
    @JvmField var stageWidthPx = 0f

    /** The live stamps of this tick, with the weights the ring gave them: the worker draws them into the fields. */
    @JvmField val views = arrayOfNulls<TrailStamp>(LuminousTrailRing.RING_MAX)
    @JvmField val viewLevel = FloatArray(LuminousTrailRing.RING_MAX)
    @JvmField val viewFill = FloatArray(LuminousTrailRing.RING_MAX)
    @JvmField val viewScale = FloatArray(LuminousTrailRing.RING_MAX)
    @JvmField var viewCount = 0

    /** The ring's epoch at the snapshot (a stale result is freed), the stream it belongs to, and its audio second. */
    @JvmField var epoch = 0
    @JvmField var streamEpoch = 0
    @JvmField var audio = 0.0

    /** 0 or more: this tick is also stamped, with this sequence number; -1: only the present line is drawn. */
    @JvmField var stampSeq = -1

    fun copy(light: LuminousLight, shape: StageGeometry, epoch: Int, streamEpoch: Int, audio: Double, stampSeq: Int, stamps: List<TrailStamp>) {
        val st = light.strands
        st.x.copyInto(x)
        st.y.copyInto(y)
        st.t.copyInto(t)
        st.hi.copyInto(hi)
        st.lo.copyInto(lo)
        lv = st.lv
        bandArea = st.bandArea
        ribbonArea = st.ribbonArea
        pathLength = st.pathLength
        exposure = light.exposure.value
        rgb = light.colours.mix(light.ballistics.warmth, 1f) and 0xFFFFFF
        density = shape.density
        vx = shape.vanishX
        vy = shape.vanishY
        trailGain = light.trailGain
        glow = light.ballistics.glow
        hush = light.hush
        maskSigmaPx = light.maskSigmaPx
        edgeFadePx = shape.edgeFadePx
        stageWidthPx = shape.stageWidthPx
        views.fill(null)
        viewCount = stamps.size
        for (i in stamps.indices) {
            val s = stamps[i]
            views[i] = s
            viewLevel[i] = s.level
            viewFill[i] = s.fill
            viewScale[i] = s.scale
        }
        this.epoch = epoch
        this.streamEpoch = streamEpoch
        this.audio = audio
        this.stampSeq = stampSeq
    }
}

/**
 * The ring of trail stamps and its three lanes. One per renderer, stepped by [LuminousLight.update] each tick and drawn
 * by [LuminousThreadPainter].
 *
 * The lanes. Every tick the main thread copies the present strand into a [StrandSnapshot] for each of three
 * named single-thread executors (the idiom of the studio's haptic dispatch), a [Lane] apiece, with no buffer shared.
 * Lane A rasterises the crisp present sprite, lane B the light FIELDS (the blooms and the lit mask, baked from
 * the live stamps' weights the snapshot carries); every [LuminousStrands.AGE_STEP_S] of audio time lane C rasterises a
 * STAMP, which joins the ring. Each rasterises into fresh bitmaps ([LuminousTrailRaster]) and queues the
 * result, and the next tick takes it in. Each lane publishes alone, so the fields may lag the sprite a frame. A result
 * replaces its half of the present (a missed frame holds the previous). Lanes A and B keep only their newest snapshot;
 * lane C keeps every one in turn, but skips a snapshot that is already older than the trail's own window when its
 * turn comes ([STALE_STAMP_S]), since it would be aged out the moment it joined. One ring slot, one epoch.
 *
 * Epochs. A result of a stale epoch (the renderer was released meanwhile) is dropped and freed, as a prerendered metal
 * set is ([prerenderOffThread]'s contract); a failed render (out of memory, or a runtime fault) is caught, its
 * frame dropped, and the lane goes on. A stamp of another STREAM (the history was cleared: a seek, a track change, or the
 * stage's layout changed), or one whose age is below 0 (the audio clock went back), fades out over [FADE_S],
 * derived each tick from `stamp.streamEpoch != current || ageS < 0`, never latched at the seek.
 *
 * The released latch. [release] sets it; while it is set [post] starts nothing, so a frame tick that lands after
 * the release cannot rebuild an executor, and a lane's publish rechecks it after the add (the check, write and re-check of
 * the resampler's staging, `HotSwappableResamplerSource.stage`) and drains what it added. The owner re-arms the ring
 * explicitly ([arm]): on ON_START, when the ring becomes the stage's displayed one, and at the Player Visualizer band's lift out of rest.
 *
 * Memory. A bitmap is never rewritten. One that leaves the draw (an aged stamp, a replaced present sprite) is recycled at
 * once: on minSdk 29 a frame already recorded on the RenderThread holds its own reference to the pixels (as the metal's
 * replaced sets are recycled, `EmblemRenderer.prerender`), so no quarantine is needed. The ring is bounded to [RING_MAX]
 * stamps. [release] (the stage's ON_STOP, a swap, the stage's leaving composition, the Player Visualizer band's rest edge) stops the three lanes and frees
 * everything; the trails regrow when the stage returns.
 */
internal class LuminousTrailRing {
    @Volatile
    private var liveEpoch = 0

    /** Set by [release], cleared by [arm]; while set, [post] starts nothing and a lane publishes nothing. */
    @Volatile
    private var released = false

    /** The newest audio second [step] saw, read by the stamp lane to skip a snapshot that has aged out while it waited. */
    @Volatile
    private var nowAudio = 0.0

    /** A lane's fault is logged once per ring, not per frame. */
    @Volatile
    private var failureLogged = false
    private val results = ConcurrentLinkedQueue<TrailFrame>()
    private val crispLane = Lane("LuminousTrails-raster", LuminousTrailRaster::crispFrame)
    private val fieldLane = Lane("LuminousTrails-fields", LuminousTrailRaster::fieldFrame)
    private val stampLane = Lane("LuminousTrails-stamps", LuminousTrailRaster::stampFrame, newestOnly = false)

    private val stamps = ArrayList<TrailStamp>(RING_MAX)
    private val retireSink: (Bitmap) -> Unit = { it.recycle() }
    private var nextSeq = 0
    private var lastStampAudio = 0.0
    private var lastStampStream = -1

    /** The present line's sprites, the newest the worker finished; null before the first. */
    var present: PresentSprites? = null
        private set

    val stampCount: Int get() = stamps.size

    fun stampAt(i: Int): TrailStamp = stamps[i]

    /**
     * One tick: take in what the worker finished, age the stamps by the audio clock, hand the worker this tick's snapshot.
     * @param live the strand is live (a stamp is due only then).
     * @return the stamps' light for the exposure meter, in the units of [LuminousLight.update]'s own: each stamp by its age's alpha and scale and its stamp-time level.
     */
    fun step(light: LuminousLight, shape: StageGeometry, dt: Float, live: Boolean): Float {
        val audio = light.audioSeconds
        val stream = light.streamEpoch
        nowAudio = audio
        drain(audio, stream)
        val mean = age(light, dt, audio, stream)
        post(light, shape, audio, stream, live && stampDue(audio, stream))
        return mean
    }

    /**
     * Latch the ring, stop the three lanes, drop the queue and free every bitmap the ring holds; [epoch] is the renderer's,
     * bumped by its own release. The queue is drained again after the ring is cleared: a lane that was mid-publish finds the
     * latch after its add and drains too.
     */
    fun release(epoch: Int) {
        released = true
        liveEpoch = epoch
        crispLane.stop()
        fieldLane.stop()
        stampLane.stop()
        drainResults()
        for (s in stamps) s.bitmaps { it.recycle() }
        stamps.clear()
        present?.crisp?.bitmap?.recycle()
        present?.fields?.bitmaps { it.recycle() }
        present = null
        drainResults()
        lastStampStream = -1
    }

    /** Lift the latch of [release]: the owner calls it when the ring is stepped again (ON_START; the ring becoming the stage's displayed one; the Player Visualizer band's lift out of rest). */
    fun arm() {
        released = false
    }

    private fun drainResults() {
        while (true) (results.poll() ?: break).free()
    }

    private fun retire(bitmap: Bitmap) = bitmap.recycle()

    private fun drain(audio: Double, stream: Int) {
        while (true) {
            val frame = results.poll() ?: return
            if (frame.epoch != liveEpoch) {
                frame.free()
                continue
            }
            if (frame.crisp != null || frame.fields != null) {
                val old = present
                if (frame.crisp != null) old?.crisp?.let { retire(it.bitmap) }
                if (frame.fields != null) old?.fields?.bitmaps(retireSink)
                present = PresentSprites(frame.crisp ?: old?.crisp, frame.fields ?: old?.fields)
            }
            val stamp = frame.stamp ?: continue
            if (stamp.streamEpoch != stream) {
                stamp.bitmaps { it.recycle() }
                continue
            }
            stamp.bornAt = audio
            if (stamps.size >= RING_MAX) stamps.removeAt(0).bitmaps(retireSink)
            stamps.add(stamp)
        }
    }

    private fun age(light: LuminousLight, dt: Float, audio: Double, stream: Int): Float {
        val strands = light.strands
        val gain = light.trailGain
        val unit = light.strokeUnit
        val ease = dt / FADE_S
        var mean = 0f
        var i = 0
        while (i < stamps.size) {
            val s = stamps[i]
            val ageS = (audio - s.birth).toFloat()
            val own = s.streamEpoch == stream && ageS >= 0f
            val prevFade = s.fade
            s.fade += ((if (own) 1f else 0f) - s.fade).coerceIn(-ease, ease)
            val slots = ageS / LuminousStrands.AGE_STEP_S
            if (slots >= LAST_SLOT + 1 || (!own && s.fade <= 0f)) {
                s.bitmaps(retireSink)
                stamps.removeAt(i)
                continue
            }
            val shown: Float
            if (ageS < 0f) {
                // The audio clock went back (a seek, a new track): this stamp's age is on the old clock and would clamp to slot 0,
                // the brightest, so it must not be re-aged: it only fades. Its last level, fill and scale (already held per tick)
                // are kept and the level follows the fade down by the fade's own step (derived from the two values, no new latch):
                // a foreign stamp never brightens, and takes the 150 ms fade.
                s.level *= if (prevFade > 0f) s.fade / prevFade else 0f
                shown = s.level
            } else {
                // bornAt is on the stamp's own clock; a foreign stamp (another stream, a non-negative age) is carried by s.fade alone.
                val ramp = if (own) ((audio - s.bornAt) / RAMP_S).toFloat().coerceIn(0f, 1f) else 1f
                shown = strands.alphaAt(ageS) * ramp * s.fade
                s.level = shown * taper(slots)
                s.fill = fillFall(slots)
                s.scale = strands.scaleAt(ageS)
            }
            if (s.fill <= 0f) s.ribbon?.let {
                retire(it.bitmap)
                s.ribbon = null
            }
            val l = s.lv
            mean += shown * gain * s.scale * s.scale *
                ((0.035f + 0.13f * l) * s.ribbonArea + (0.11f + 0.24f * l) * (1.0f + 1.2f * l) * unit * s.pathLength)
            i++
        }
        return mean
    }

    /** True once per [LuminousStrands.AGE_STEP_S] of audio time, and at once for a new stream or a clock that went back. */
    private fun stampDue(audio: Double, stream: Int): Boolean {
        if (stream != lastStampStream || audio < lastStampAudio) {
            lastStampStream = stream
            lastStampAudio = audio
            return true
        }
        val since = audio - lastStampAudio
        if (since < LuminousStrands.AGE_STEP_S) return false
        lastStampAudio = if (since >= 2 * LuminousStrands.AGE_STEP_S) audio else lastStampAudio + LuminousStrands.AGE_STEP_S
        return true
    }

    private fun post(light: LuminousLight, shape: StageGeometry, audio: Double, stream: Int, stamp: Boolean) {
        if (released) return
        crispLane.post(light, shape, audio, stream, -1)
        fieldLane.post(light, shape, audio, stream, -1)
        if (stamp) stampLane.post(light, shape, audio, stream, nextSeq++)
    }

    /**
     * One worker: a named single-thread executor and its own snapshot pool, rendering with [render]. With [newestOnly]
     * it keeps only its newest pending snapshot; without (the stamp lane) every snapshot is queued on the executor
     * in turn, and one that has aged past the trail's window by its turn is skipped. A result of a stale epoch, or
     * of a released ring, is freed, never published.
     */
    private inner class Lane(
        private val name: String,
        private val render: (StrandSnapshot) -> TrailFrame,
        private val newestOnly: Boolean = true,
    ) {
        private var executor: ExecutorService? = null
        private val pending = AtomicReference<StrandSnapshot?>(null)
        private val snapshots = ConcurrentLinkedQueue<StrandSnapshot>()
        private val work = Runnable { pending.getAndSet(null)?.let(::process) }

        fun post(light: LuminousLight, shape: StageGeometry, audio: Double, stream: Int, stampSeq: Int) {
            val snap = snapshots.poll() ?: StrandSnapshot(light.strands.points)
            snap.copy(light, shape, liveEpoch, stream, audio, stampSeq, stamps)
            val exec = executor ?: Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, name).apply { isDaemon = true }
            }.also { executor = it }
            if (!newestOnly) {
                exec.execute { process(snap) }
                return
            }
            val old = pending.getAndSet(snap)
            if (old != null) {
                // The worker has not begun the older snapshot: only the newest is drawn.
                snapshots.offer(old)
                return
            }
            exec.execute(work)
        }

        fun stop() {
            executor?.shutdownNow()
            executor = null
            pending.getAndSet(null)?.let { snapshots.offer(it) }
        }

        private fun process(snap: StrandSnapshot) {
            var frame: TrailFrame? = null
            try {
                if (snap.epoch != liveEpoch || released) return
                if (!newestOnly && nowAudio - snap.audio > STALE_STAMP_S) return
                frame = render(snap)
                if (snap.epoch == liveEpoch && !released) {
                    results.add(frame)
                    frame = null
                    // Check, write, recheck: a release that landed between the check and the add finds the frame on its
                    // second drain, or this recheck drains it.
                    if (released) drainResults()
                }
            } catch (_: OutOfMemoryError) {
                // The result is dropped and the lane goes on; the present holds its previous sprite.
            } catch (e: RuntimeException) {
                // A fault in the raster must not reach the uncaught handler and end the process; the frame is dropped.
                if (!failureLogged) {
                    failureLogged = true
                    Log.w(TAG, "a trail lane dropped a frame: ${e.javaClass.simpleName}")
                }
            } finally {
                frame?.free()
                snapshots.offer(snap)
            }
        }
    }

    private fun taper(slots: Float): Float {
        if (slots < TAPER_FROM_SLOT) return 1f
        val t = ((slots - TAPER_FROM_SLOT) / (LAST_SLOT + 1 - TAPER_FROM_SLOT)).coerceAtMost(1f)
        return 1f - t * t * (3f - 2f * t)
    }

    private fun fillFall(slots: Float): Float {
        val t = (slots - FILL_SLOTS).coerceIn(0f, 1f)
        return 1f - t * t * (3f - 2f * t)
    }

    companion object {
        /** The ribbon (stereo width) is under the nearest ages only; beyond them it is under a few percent alpha. It falls away smoothly over the next slot. */
        const val FILL_SLOTS = 4

        /** The last age drawn; older strokes are under 1.5/255 of alpha. */
        const val LAST_SLOT = 22

        /** From this age the alpha tapers smoothly to 0 at the cut ([LAST_SLOT] + 1), so no trail pops out as it ages. */
        const val TAPER_FROM_SLOT = 18

        /** The ring's bound: the ages 0 to [LAST_SLOT] and one more. */
        const val RING_MAX = LAST_SLOT + 2

        /** A new stamp rises over this many audio seconds, so it is born silently under the present line. */
        const val RAMP_S = 0.025f

        /** A stamp of a gone stream fades out over this long. */
        const val FADE_S = 0.15f

        /** The stamp lane skips a snapshot older than the trail's window, the ages 0 to [LAST_SLOT] (about 1.15 s). */
        const val STALE_STAMP_S = (LAST_SLOT + 1) * LuminousStrands.AGE_STEP_S

        private const val TAG = "LuminousTrailRing"
    }
}
