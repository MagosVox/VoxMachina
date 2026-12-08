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

import android.content.Context
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaPlayer
import android.util.Log
import android.view.Choreographer
import android.view.Surface
import android.view.TextureView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import kotlin.math.PI
import kotlin.math.floor
import kotlin.math.sin

/**
 * Glass Vigil — Rainy-Window Ambient.
 *
 * Second video-hybrid ambient (sibling to [SingularityAmbient]). 3840x2160 HEVC
 * rainy-night cityscape clip carried by `MediaPlayer` on a `TextureView`, layered
 * beneath an upper-graduated-to-solid-MatteBlack vignette. Aesthetic register:
 * watching a city through a rainy window while music plays.
 *
 * Reuses the Singularity scaffolding (lifecycle discipline, Choreographer-driven
 * Matrix transform, asset-fd MediaPlayer setup, defensive bind/release). Three
 * documented deviations from Singularity:
 *
 * 1. **X-only single-sine drift** (I9) — landscape source under RESIZE_MODE_ZOOM on
 *    phone portrait has zero vertical headroom; drift collapses to a single axis.
 *    Single-sine is sufficient over `Tx = 240s` because the long period + 0.85
 *    safety factor make the extremum-reversal sub-perceptible (no need for the
 *    a multi-frequency anti-bounce layer).
 *
 * 2. **Upper graduated vignette (top-crush only)** — a Compose
 *    `Brush.verticalGradient` overlay, NOT an AGSL `RuntimeShader` and NOT a
 *    `RenderEffect`. Crushes the bright streetlight bokeh in the upper band
 *    (α=0.35 → transparent by y=0.40), then transparent through to the bottom.
 *    The film fills its own frame (`fillMaxSize`) and cannot paint past it. With
 *    the controls collapsed the host scrim's upper stops open over it and its last
 *    stop stays black (`ambientScrimFloor`), so the rain dissolves at the bottom edge.
 *
 * 3. **Local `remember` for drift `t`** (I10a) — NOT ViewModel-hoisted. `t` resets
 *    on config change (rotation) and ambient-style-away-and-back. Acceptable for
 *    single-axis 240s drift: `sin(0) = 0` is the path's natural midpoint, so the
 *    position discontinuity at reset is minimal.
 *
 *  - I1  silent playback at THREE layers: `setVolume(0f, 0f)` (attenuation), no
 *        audio-focus request (policy), `setPreferredDevice(BUILTIN_SPEAKER)`
 *        (routing — mirroring `BoundMaledictionDaemon.kt:255`).
 *        The route-pin is load-bearing on USB DAC sessions where the engine claims
 *        the device via usbfs and a framework `AudioTrack` registered to
 *        `USB_HEADSET` would summon PAL onto the same hardware.
 *        See `charter.PE2`.
 *  - I2  `isLooping = true` before `prepare`; loop seam discharged upstream in
 *        DaVinci Resolve.
 *  - I3  audio coupling not provided (silent video; no audio-reactive path).
 *  - I4  no Glass-Vigil-local album-art overlay; NowPlayingScreen's central art is
 *        the artifact-being-watched-through-the-glass.
 *  - I5  RESIZE_MODE_ZOOM equivalent — TextureView fills the surface; the drift
 *        Matrix crops excess source via translation only.
 *  - I6  lifecycle: `pause()` on STOPPED, `release()` on DESTROYED. Choreographer
 *        callback removed in same handlers.
 *  - I7  enum entry appended at end of [AmbientStyle].
 *  - I8  NO `RenderEffect`, NO `RuntimeShader`, NO GLES / Vulkan / SurfaceTexture
 *        low-level seam wiring beyond the MediaPlayer->TextureView default path.
 *  - I9  X-only Lissajous drift (see [glassVigilDriftOffsetAt]).
 *  - I10 Drift safety: at no t does an edge enter the rendered frame
 *        (0.85 safety factor).
 *  - I10a Drift `t` is locally `remember`-d; resets on config change.
 *  - I11 Drift lifecycle: `postFrameCallback` registered exactly once per active
 *        span. Amplitudes recomputed on rotation.
 *  - I12 Drift floor: `Ax < 80` source-pixels -> drift implicitly disabled.
 *  - I-V Top-crush-only graduated vignette; no plinth, no solid stops.
 *  - I-L Loop seam discharged upstream in DaVinci Resolve (no in-tree blend).
 *  - I15 Shipped asset path is [GLASS_VIGIL_ASSET_PATH]; SHA-256 recorded in
 *        `attributions/glass_vigil/PROVENANCE.txt`. Its 1920 x 1080 copy
 *        ([fallbackFilmPath]) sits in the same folder, recorded in the same file;
 *        it is opened only after the player bound to the 4K film reports an error.
 */

/** Drift primary period, seconds. 240s = 4 minutes — shorter than the Singularity
 *  primary 300s, lawfully: Singularity's 2-axis Lissajous compounds reversals at
 *  extrema (motivating its multi-frequency anti-bounce). Glass Vigil's
 *  single-axis sin() at 240s renders the extremum reversal sub-perceptible without
 *  any anti-bounce layer — one axis does at 240s what two axes need 300s + a
 *  secondary frequency for. */
internal const val GLASS_VIGIL_DRIFT_TX_SEC: Double = 240.0

/** Drift amplitude safety factor: amplitude never exceeds 0.85 x half-headroom so
 *  the clip edge never enters the rendered frame at any t. */
internal const val GLASS_VIGIL_DRIFT_SAFETY: Double = 0.85

/** Drift amplitude floor in source-pixels. Below this (e.g. landscape posture with
 *  near-zero X headroom), drift is sub-perceptual and the Choreographer callback
 *  is not registered. */
internal const val GLASS_VIGIL_DRIFT_FLOOR_SRC_PX: Int = 80

/** Source clip dimensions (Pexels 4K landscape by Phil Desforges). */
internal const val GLASS_VIGIL_SRC_WIDTH: Int = 3840
internal const val GLASS_VIGIL_SRC_HEIGHT: Int = 2160

/** Asset path inside `app/src/main/assets/`. The Pexels master, seamlessly looped, with the audio
 *  elementary stream removed, re-encoded to HEVC. `MediaPlayer.setVolume(0f, 0f)`
 *  and the route-pin (charter.PE2) remain as ceremonial defense-in-depth on
 *  this source but are load-bearing on Vox's transitive NuPlayer AudioTrack allocation
 *  (fires on prepareAsync regardless of source content). */
internal const val GLASS_VIGIL_ASSET_PATH: String = "ambient/glass_vigil/glass_vigil_compound.mp4"

/** Logcat tag for route-pin diagnostics (charter.PE2). */
private const val TAG = "GlassVigilPlaybackHolder"

/** The 1920 x 1080 copy of a film: `ambient/<film>/<film>_compound.mp4` becomes
 *  `ambient/<film>/<film>_1080.mp4`. Shared by the two film holders. The fallback
 *  depends on the films carrying no audio track: with an audio track the platform
 *  player reports a video decoder failure as an info event, not an error, and the
 *  copy would never be selected. */
internal fun fallbackFilmPath(assetPath: String): String =
    assetPath.removeSuffix("_compound.mp4") + "_1080.mp4"

// ── Vignette knobs (top-crush-only) ───────
// Gradient is top crush → transparent → held transparent; it adds no darkening
// below the top band. The film fills only its own frame; with the controls collapsed
// the host scrim's last stop stays black (`ambientScrimFloor`), so the rain dissolves
// at the bottom edge. System scrim in AmbientBackground.kt provides controls
// readability when controls are expanded; Glass Vigil does not duplicate that work.
internal const val GLASS_VIGIL_VIGNETTE_TOP_ALPHA: Float = 0.35f
internal const val GLASS_VIGIL_VIGNETTE_MID_STOP: Float = 0.40f

/** Single-axis drift amplitude in source-pixels per I9.
 *
 *  Form is `floor((SRC_WIDTH - srcVisibleW) / 2 * 0.85)` — headroom-from-full-source
 *  divided in half (the drift is symmetric around the centered crop) and scaled by
 *  the safety factor. DO NOT use the `(srcVisibleW - dstW)` form: under
 *  RESIZE_MODE_ZOOM `srcVisibleW == dstW` so it evaluates to zero. (Singularity source
 *  carries the same bug at AmbientStyleSingularity.kt:284-287, masked there by the
 *  explicit `headroomW = (SRC_WIDTH - srcVisibleW)` rewrite in `computeSingularityAmplitudes`.)
 *
 *  @param srcVisibleW source-pixel width actually visible under ZOOM-fill (the
 *    height-fitted crop window in source-pixel space).
 */
internal fun computeGlassVigilAmplitude(srcVisibleW: Int): Int {
    val headroom = (GLASS_VIGIL_SRC_WIDTH - srcVisibleW).coerceAtLeast(0)
    return floor(headroom / 2.0 * GLASS_VIGIL_DRIFT_SAFETY).toInt()
}

/**
 * The factor (0 to 1) a drift translation is scaled by so it never pans the picture past its own edge.
 * [amplitudePx] is the drift's full extent in view pixels and [slackPx] the picture's overhang past the view on that
 * axis (zero when the picture only just fills it). Returns 1.0 when the slack covers the amplitude, or when there is no
 * amplitude, so a view with room to spare moves exactly as unscaled; otherwise `slackPx / amplitudePx`, so the motion
 * stays smooth and only shrinks.
 */
internal fun driftFitFactor(amplitudePx: Double, slackPx: Double): Double =
    if (amplitudePx <= 0.0) 1.0 else minOf(1.0, maxOf(0.0, slackPx) / amplitudePx)

/** Lissajous offset at time `tSeconds` for a given X-amplitude. Y is always zero
 *  (geometry compels single-axis). Honors the ±A bound and the
 *  I12 amplitude floor.
 *
 *  @return `(tx, ty)` in source-pixel units. `ty` is always `0.0`. When
 *    `ax < GLASS_VIGIL_DRIFT_FLOOR_SRC_PX`, returns `(0.0, 0.0)`. */
internal fun glassVigilDriftOffsetAt(tSeconds: Double, ax: Int): Pair<Double, Double> {
    if (ax < GLASS_VIGIL_DRIFT_FLOOR_SRC_PX) return 0.0 to 0.0
    val tx = ax * sin(2.0 * PI * tSeconds / GLASS_VIGIL_DRIFT_TX_SEC)
    return tx to 0.0
}

/**
 * Glass Vigil ambient composable. See KDoc at top of file for full invariant list.
 * [assetPath] and [logTag] default to the Glass Vigil film and tag; [VesperSmokeAmbient]
 * passes its own to reuse this video layer. [driftOffsetAt] maps elapsed seconds and the
 * X amplitude to the `(tx, ty)` drift offset in source pixels; it defaults to
 * [glassVigilDriftOffsetAt], and [VesperSmokeAmbient] passes its own path.
 *
 * Drift `t` is locally `remember`-d (I10a) — resets on config change and on
 * ambient-style-away-and-back. NOT ViewModel-hoisted (deviation from Singularity
 * I10).
 */
@Composable
fun GlassVigilAmbient(
    modifier: Modifier = Modifier,
    assetPath: String = GLASS_VIGIL_ASSET_PATH,
    logTag: String = TAG,
    driftOffsetAt: (tSec: Double, ax: Int) -> Pair<Double, Double> = ::glassVigilDriftOffsetAt,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val configuration = LocalConfiguration.current

    val screenWidthDp = configuration.screenWidthDp.toFloat()
    val screenHeightDp = configuration.screenHeightDp.toFloat()

    // I11: amplitude keyed on screenWidth/Height (rotation invalidates).
    // ZOOM-fill: scale-factor = max(screenW/srcW, screenH/srcH); visible source
    // window width in source-pixel space = screenW / scale.
    val ax = remember(screenWidthDp, screenHeightDp) {
        val density = context.resources.displayMetrics.density
        val screenWPx = (screenWidthDp * density).toInt().coerceAtLeast(1)
        val screenHPx = (screenHeightDp * density).toInt().coerceAtLeast(1)
        val scale = maxOf(
            screenWPx.toDouble() / GLASS_VIGIL_SRC_WIDTH,
            screenHPx.toDouble() / GLASS_VIGIL_SRC_HEIGHT,
        )
        val srcVisibleW = (screenWPx / scale).toInt().coerceAtMost(GLASS_VIGIL_SRC_WIDTH)
        computeGlassVigilAmplitude(srcVisibleW = srcVisibleW)
    }
    val driftActive = ax >= GLASS_VIGIL_DRIFT_FLOOR_SRC_PX

    // Holder for the live MediaPlayer + TextureView. Survives recomposition where
    // possible; bounced on TextureView re-creation.
    val holder = remember(assetPath, logTag) {
        GlassVigilPlaybackHolder(assetPath, logTag, driftOffsetAt)
    }

    // I10a — drift `t` is LOCAL `remember`. ViewModel does NOT host this anchor;
    // rotation / style-away-and-back resets `t` to 0. Acceptable for single-axis
    // 240s drift because sin(0)=0 is the path's natural midpoint.
    val tMillisState = remember { mutableLongStateOf(0L) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> holder.pause()
                Lifecycle.Event.ON_DESTROY -> holder.release()
                Lifecycle.Event.ON_START -> holder.resume()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            holder.release()
        }
    }

    // Hoist the vignette Brush into `remember` so it is constructed once per
    // composition instance rather than rebuilt on every Choreographer-driven
    // recomposition (the per-frame tMillisState write triggers recomposition of
    // GlassVigilAmbient; without this hoist, ~120 Brush + 480 Pair allocs/sec on a
    // 120Hz device from the gradient construction alone). All dependencies are
    // compile-time constants so no key is required.
    //
    // Two-color top-crush-only gradient — three stops, two unique colors
    // (MatteBlack-with-alpha at top; Color.Transparent at mid and bottom). Bottom of
    // the gradient stays transparent; it leaves the bottom darkening to the host scrim
    // (last stop black via `ambientScrimFloor`).
    val vignetteBrush = remember {
        Brush.verticalGradient(
            colorStops = arrayOf(
                0.00f to MatteBlack.copy(alpha = GLASS_VIGIL_VIGNETTE_TOP_ALPHA),
                GLASS_VIGIL_VIGNETTE_MID_STOP to Color.Transparent,
                1.00f to Color.Transparent,
            ),
        )
    }

    Box(modifier = modifier.fillMaxSize()) {
        // Layer 1 — rainy-window video. ZOOM-fill via Matrix scale; Lissajous
        // single-axis X-drift translates inside the cropped window.
        AndroidView(
            modifier = Modifier.fillMaxSize().clipToBounds(),
            factory = { ctx ->
                TextureView(ctx).apply {
                    surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                        override fun onSurfaceTextureAvailable(
                            surface: SurfaceTexture, width: Int, height: Int,
                        ) {
                            holder.bind(
                                context = ctx,
                                textureView = this@apply,
                                surface = surface,
                                viewWidthPx = width,
                                viewHeightPx = height,
                                ax = ax,
                            )
                        }

                        override fun onSurfaceTextureSizeChanged(
                            surface: SurfaceTexture, width: Int, height: Int,
                        ) {
                            holder.onSizeChanged(width, height, ax)
                        }

                        override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                            holder.release()
                            return false
                        }

                        override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
                    }
                }
            },
            update = { _ ->
                holder.updateAmplitude(ax)
                holder.driftOffsetAt = driftOffsetAt
            },
        )

        // Bridge the local `t` value into the TextureView transform on each
        // recomposition tick (Choreographer driver below feeds tMillisState).
        DisposableEffect(driftActive, tMillisState.longValue) {
            holder.applyTransform(tSeconds = tMillisState.longValue / 1000.0, ax = ax)
            onDispose { }
        }

        // I11 — Choreographer-driven time tick. Registered exactly once per active
        // span; removed in onDispose. When drift is disabled (I12), no callback is
        // registered — the holder still applies the identity transform via the
        // DisposableEffect above with t=0.
        DisposableEffect(driftActive) {
            if (!driftActive) {
                return@DisposableEffect onDispose { }
            }
            val startNs = System.nanoTime()
            val callback = object : Choreographer.FrameCallback {
                override fun doFrame(frameTimeNanos: Long) {
                    val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                    tMillisState.longValue = elapsedMs
                    Choreographer.getInstance().postFrameCallback(this)
                }
            }
            Choreographer.getInstance().postFrameCallback(callback)
            holder.activeFrameCallback = callback
            onDispose {
                Choreographer.getInstance().removeFrameCallback(callback)
                if (holder.activeFrameCallback === callback) {
                    holder.activeFrameCallback = null
                }
            }
        }

        // Layer 2 — upper graduated vignette, top-crush only. Three stops, two
        // unique colors: MatteBlack (top, alpha = GLASS_VIGIL_VIGNETTE_TOP_ALPHA)
        // fades to Color.Transparent at mid-point and stays transparent through
        // the bottom, adding no darkening there (the host scrim's last stop stays
        // black via `ambientScrimFloor`). Plain Compose `background`, NO `RenderEffect`, NO `RuntimeShader`.
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(brush = vignetteBrush),
        )
    }
}

/**
 * Live holder coordinating MediaPlayer + TextureView + drift transform across the
 * composable's lifecycle. Pattern-equivalent to [SingularityPlaybackHolder]; the
 * primary differences are (a) single-axis amplitude scalar instead of an
 * amplitude pair, and (b) no transit / overlay state. Single-threaded — all
 * access from the main thread.
 *
 * [bind] opens the current path: the 4K film at first. The first player error
 * while the 4K film is current switches the current path to its 1920 x 1080 copy
 * ([fallbackFilmPath]) and binds again, so every later bind of this holder opens
 * the copy. An error from the copy leaves a black surface beneath the vignette.
 */
internal class GlassVigilPlaybackHolder(
    private val assetPath: String = GLASS_VIGIL_ASSET_PATH,
    private val logTag: String = TAG,
    /** Drift path read by [applyTransform]; the composable refreshes it on each update. */
    var driftOffsetAt: (tSec: Double, ax: Int) -> Pair<Double, Double> = ::glassVigilDriftOffsetAt,
) {
    private var mediaPlayer: MediaPlayer? = null
    private var textureView: TextureView? = null
    private var surface: Surface? = null
    private var viewWidthPx: Int = 0
    private var viewHeightPx: Int = 0
    private var pendingAx: Int = 0

    /** The path [bind] opens: [assetPath] until the 4K film's player reports an error. */
    private var currentPath: String = assetPath

    /** Reused per-frame Matrix — avoids ~60 small-object allocs/sec on hot path
     *   Reset + scale + post-translate
     *  on each call. Single-threaded (main thread only). */
    private val frameMatrix: Matrix = Matrix()

    /** Exposed for the DisposableEffect cleanup path. */
    var activeFrameCallback: Choreographer.FrameCallback? = null

    fun bind(
        context: android.content.Context,
        textureView: TextureView,
        surface: SurfaceTexture,
        viewWidthPx: Int,
        viewHeightPx: Int,
        ax: Int,
    ) {
        // Crash-vector guard:
        // release any prior player + surface before re-binding. Some OEM builds
        // fire a second `onSurfaceTextureAvailable` without an intervening
        // `onSurfaceTextureDestroyed` during rapid config changes; without this
        // pre-release the prior native handles leak. `this.surface` qualifier
        // necessary — function-param `surface: SurfaceTexture` shadows the field.
        try { mediaPlayer?.release() } catch (_: Throwable) {}
        mediaPlayer = null
        try { this.surface?.release() } catch (_: Throwable) {}
        this.surface = null

        this.textureView = textureView
        this.viewWidthPx = viewWidthPx
        this.viewHeightPx = viewHeightPx
        this.pendingAx = ax
        this.surface = Surface(surface)

        val mp = MediaPlayer().apply {
            try {
                val afd = context.assets.openFd(currentPath)
                afd.use {
                    setDataSource(it.fileDescriptor, it.startOffset, it.length)
                }
                // Pin the MediaPlayer's internal AudioTrack to BUILTIN_SPEAKER.
                // Speaker-candidate resolution mirrors BoundMaledictionDaemon.kt:218-223 verbatim.
                // Return-value handling is stricter than the daemon at :253-255 (daemon discards
                // the boolean; ambient logs false — surfaces mis-routing in field captures). The
                // daemon's setPreferredDevice survival under restoreTrack_l is field-witnessed in
                // deathwatch captures; the ambient MediaPlayer follows the same discipline via the
                // AudioRouting contract (MediaPlayer.setPreferredDevice → AudioOutput::mSelectedDeviceId
                // → AudioTrack created with device pinned). See charter.PE2.
                val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                val speakerCandidate = outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                    ?: outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE }
                if (speakerCandidate != null) {
                    val pinned = setPreferredDevice(speakerCandidate)
                    if (!pinned) {
                        Log.w(logTag, "Ward II pin returned false — device may be unavailable; " +
                            "logcat will show mis-routing if it occurs")
                    }
                } else {
                    Log.w(logTag, "Ward II pin skipped: no BUILTIN_SPEAKER device on this Android target")
                }
                // I1: silent at three layers — attenuation here, no audio focus, route-pin above.
                setVolume(0f, 0f)
                // I2: loop. before prepare.
                isLooping = true
                setSurface(this@GlassVigilPlaybackHolder.surface)
                // Identity check, NOT
                // null check. Two distinct hazards:
                //  (a) release() runs while prepareAsync is in flight -> mediaPlayer
                //      field nulls; null-check catches this.
                //  (b) OEM fires double onSurfaceTextureAvailable without an
                //      intervening onSurfaceTextureDestroyed -> bind() releases the
                //      prior mp1 + assigns a new mp2 to the mediaPlayer field. When
                //      mp1's stale onPrepared callback fires, the field is non-null
                //      (mp2 lives) so a null-check passes - but preparedMp is mp1,
                //      already in End state. start() on End -> IllegalStateException.
                // Identity check `preparedMp === mediaPlayer` defeats both hazards.
                setOnPreparedListener { preparedMp ->
                    if (preparedMp === mediaPlayer) preparedMp.start()
                }
                // Same identity guard. The first error while the 4K film is current
                // selects its 1080p copy and binds again; `currentPath` is the
                // once-only guard. An error from the copy ends at the black surface.
                setOnErrorListener { erroredMp, what, extra ->
                    if (erroredMp === mediaPlayer && currentPath == assetPath) {
                        currentPath = fallbackFilmPath(assetPath)
                        Log.w(logTag, "Film refused: $assetPath (what=$what, extra=$extra); opening $currentPath")
                        textureView.surfaceTexture?.let { st ->
                            bind(textureView.context, textureView, st, this@GlassVigilPlaybackHolder.viewWidthPx, this@GlassVigilPlaybackHolder.viewHeightPx, pendingAx)
                        }
                        true
                    } else {
                        false
                    }
                }
                prepareAsync()
            } catch (t: Throwable) {
                // Defensive — asset missing or corrupt. Composable degrades to a
                // black surface beneath the vignette; no crash. A synchronous
                // failure here leaves a black surface, on either file; the 1080p
                // copy is selected only by the 4K player's error callback.
                release()
            }
        }
        mediaPlayer = mp
        applyTransform(tSeconds = 0.0, ax = ax)
    }

    fun onSizeChanged(widthPx: Int, heightPx: Int, ax: Int) {
        viewWidthPx = widthPx
        viewHeightPx = heightPx
        pendingAx = ax
        applyTransform(tSeconds = 0.0, ax = ax)
    }

    fun updateAmplitude(ax: Int) {
        pendingAx = ax
    }

    fun pause() {
        try { mediaPlayer?.pause() } catch (_: Throwable) {}
    }

    fun resume() {
        try {
            val mp = mediaPlayer ?: return
            if (!mp.isPlaying) mp.start()
        } catch (_: Throwable) {}
    }

    fun release() {
        try { mediaPlayer?.release() } catch (_: Throwable) {}
        mediaPlayer = null
        try { surface?.release() } catch (_: Throwable) {}
        surface = null
        activeFrameCallback?.let { Choreographer.getInstance().removeFrameCallback(it) }
        activeFrameCallback = null
        // Consumer-side symmetry with the producer-side teardown above: drop the
        // TextureView reference so `applyTransform`'s `textureView ?: return`
        // guard becomes load-bearing against any stale `applyTransform`
        // call from outside the FrameCallback path (e.g. `onSizeChanged` arriving
        // after release, or the DisposableEffect t-bridge in `GlassVigilAmbient`
        // firing post-release). Paired with the `return false` in
        // `onSurfaceTextureDestroyed`: that flip cedes SurfaceTexture ownership to TextureView, so a
        // stale `setTransform` → `invalidate()` → redraw would otherwise reach a
        // released SurfaceTexture (vendor-undefined). This null closes that
        // sequencing window. No known production race in the FrameCallback path.
        textureView = null
    }

    /**
     * Compose the ZOOM-fill base scale with the single-axis X-drift translation
     * and push the combined `Matrix` to the TextureView.
     */
    fun applyTransform(tSeconds: Double, ax: Int) {
        val tv = textureView ?: return
        if (viewWidthPx <= 0 || viewHeightPx <= 0) return
        // ZOOM-fill: source 3840x2160 fills view; cropped axis is the one whose
        // ratio is smaller relative to view.
        val viewAspect = viewWidthPx.toDouble() / viewHeightPx
        val srcAspect = GLASS_VIGIL_SRC_WIDTH.toDouble() / GLASS_VIGIL_SRC_HEIGHT
        val sx: Double
        val sy: Double
        if (srcAspect > viewAspect) {
            sx = srcAspect / viewAspect
            sy = 1.0
        } else {
            sx = 1.0
            sy = viewAspect / srcAspect
        }
        // Lissajous translation in source-pixel space -> translate as fraction of
        // view dimension. The layer pans on X only; the Y component is ignored.
        val (txSrc, _) = driftOffsetAt(tSeconds, ax)
        // Scaled down to the picture's real slack on X, so a view wider than the drift was sized for never pans off the film.
        val ampViewPx = (ax.toDouble() / GLASS_VIGIL_SRC_WIDTH) * viewWidthPx * sx
        val fit = driftFitFactor(ampViewPx, (sx - 1.0) * viewWidthPx / 2.0)
        val txViewPx = (txSrc / GLASS_VIGIL_SRC_WIDTH) * viewWidthPx * sx * fit

        frameMatrix.reset()
        frameMatrix.setScale(sx.toFloat(), sy.toFloat(), viewWidthPx / 2f, viewHeightPx / 2f)
        frameMatrix.postTranslate(txViewPx.toFloat(), 0f)
        tv.setTransform(frameMatrix)
    }
}
