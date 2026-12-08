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
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.PI
import kotlin.math.floor
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Singularity ambient — video-hybrid: a looped pre-rendered 4K Kerr black-hole HEVC clip
 * carried on a `TextureView` driven by `android.media.MediaPlayer`.
 *
 * ## Invariants
 *
 * - I1 — silent playback at THREE layers: `setVolume(0f, 0f)` (attenuation), no
 *   audio-focus request (policy), `setPreferredDevice(BUILTIN_SPEAKER)` (routing —
 *   mirroring `BoundMaledictionDaemon.kt:255`). The route-pin is
 *   load-bearing on USB DAC sessions where the engine claims the device via usbfs
 *   and a framework `AudioTrack` registered to `USB_HEADSET` would summon PAL onto
 *   the same hardware. See `charter.PE2`.
 * - I2 — `setLooping(true)` before `prepare()`. Clip is blend-looped upstream.
 * - I3 — no audio coupling.
 * - This ambient draws no album-art overlay; NowPlayingScreen renders the art.
 * - I6 — lifecycle: `pause()` on STOPPED, `release()` on DESTROYED; Choreographer
 *   `FrameCallback` removed in the same handlers.
 * - I7 — `RESIZE_MODE_ZOOM` equivalent: TextureView fills the surface and the
 *   Lissajous Drift Matrix crops excess source via translation only.
 * - I8 — `AmbientStyle.SINGULARITY` is *appended at end* of the enum.
 * - I9 — NO `RenderEffect`, NO `RuntimeShader`, NO GLES / Vulkan / SurfaceTexture
 *   low-level seam wiring beyond the MediaPlayer→TextureView default path.
 * - I10 — Lissajous Drift on each axis is a weighted sum of two sines on irrational
 *   period ratio (multi-frequency; pure-sine motion would show a
 *   perceptible "abrupt edge bounce"):
 *     `tx(t) = Ax · (0.70·sin(2π·t/Tx) + 0.30·sin(2π·t/Tx_secondary + φ))`
 *   with primary `Tx = 300s`, secondary `Tx_secondary = 83s`; analogous on Y with
 *   `Ty = 253s`, `Ty_secondary = 71s`; `φ = π/√3`. Weights sum to 1.0 so the
 *   amplitude bound `|tx| ≤ Ax` is preserved. Amplitudes `Ax = floor((srcW − srcVisibleW)/2)·0.85`,
 *   `Ay = floor((srcH − srcVisibleH)/2)·0.85` (integer source-pixels). Time anchor
 *   `t` is ViewModel-hosted (see `singularityTimeFlow` parameter) — survives config
 *   change + track change; resets only on style-change-TOWARD-SINGULARITY (i.e. on
 *   each fresh activation). The reset is wired in `PlaybackViewModel.setAmbientStyle()`
 *   on the toward branch (not the away branch) to avoid a sub-frame race
 *   where an in-flight Choreographer FrameCallback could stomp a 0L written on the
 *   away branch before the composable's DisposableEffect had a chance to dispose.
 * - I11 — drift safety: edges never enter rendered frame (0.85 safety factor).
 * - I12 — drift lifecycle: `postFrameCallback` registered exactly once per active
 *   span; removed on STOPPED + DESTROYED. Amplitudes recomputed on rotation
 *   (`screenWidthDp`/`screenHeightDp` change).
 * - I16 — drift amplitude floor: if `max(Ax, Ay) < 80` source-pixels, drift is
 *   implicitly disabled (Matrix is identity each frame, no callback registered).
 *
 * Convention #11 (AGSL MATERIAL family) does NOT apply. SINGULARITY is categorised
 * `AmbientCategory.CINEMATIC` (the video-baked category, alongside GLASS_VIGIL).
 * SINGULARITY is exempt from the sub-doctrine binding the
 * five AGSL MATERIAL siblings: no `Paint.shader + nativeCanvas.drawRect` discipline,
 * no `minSdk = 33` seal — `android.media.MediaPlayer` + `TextureView.setTransform`
 * are core-API since pre-21, and the 3D illusion is pre-rendered into the source
 * clip rather than synthesised at runtime via AGSL `RuntimeShader`.
 */

/** Drift periods, seconds. Irrational ratio (~ golden-ratio-adjacent) keeps the path
 *  aperiodic over any practical listening session. Used by the *primary* sine
 *  component of the multi-frequency motion. */
internal const val SINGULARITY_DRIFT_TX_SEC: Double = 300.0
internal const val SINGULARITY_DRIFT_TY_SEC: Double = 253.0

/** Multi-frequency drift (pure-sine motion reads as
 *  repetitive with an abrupt edge bounce). The Lissajous offset on each axis is a
 *  weighted sum of two sines on irrational period ratio:
 *
 *    tx(t) = Ax · ( PRIMARY_WEIGHT · sin(2π·t/Tx)
 *                  + SECONDARY_WEIGHT · sin(2π·t/Tx_secondary + φ) )
 *
 *  PRIMARY_WEIGHT + SECONDARY_WEIGHT = 1.0 so the amplitude bound `|tx| ≤ Ax` is
 *  preserved (the 0.85 safety factor in `Ax` continues to guarantee no clip-edge
 *  ingress). Because the two components have irrational period ratio, the primary
 *  reaches its extremum while the secondary is mid-cycle — there is no moment of
 *  true zero velocity. Eye perceives "wandering" rather than "metronoming." */
internal const val SINGULARITY_DRIFT_TX_SECONDARY_SEC: Double = 83.0
internal const val SINGULARITY_DRIFT_TY_SECONDARY_SEC: Double = 71.0
internal const val SINGULARITY_DRIFT_PRIMARY_WEIGHT: Double = 0.70
internal const val SINGULARITY_DRIFT_SECONDARY_WEIGHT: Double = 0.30

/** Phase offset for the Y axis. Small irrational, avoids origin-crossing at t=0. */
internal val SINGULARITY_DRIFT_PHI: Double = PI / sqrt(3.0)

/** Drift amplitude safety factor: amplitudes never exceed 0.85 × half-headroom so
 *  clip edges never enter the rendered frame at any t. */
internal const val SINGULARITY_DRIFT_SAFETY: Double = 0.85

/** Drift amplitude floor in source-pixels. Below this, drift is sub-perceptual and
 *  the Choreographer callback is not registered (I16). */
internal const val SINGULARITY_DRIFT_FLOOR_SRC_PX: Int = 80

/** Source clip dimensions (Pixabay landscape 4K). */
internal const val SINGULARITY_SRC_WIDTH: Int = 3840
internal const val SINGULARITY_SRC_HEIGHT: Int = 2160

/** Asset path inside `app/src/main/assets/`. */
internal const val SINGULARITY_ASSET_PATH: String = "ambient/singularity/singularity_compound.mp4"

/** Logcat tag for route-pin diagnostics (charter.PE2). */
private const val TAG = "SingularityPlaybackHolder"

// ─── Silent Transit ───

/** Probability (per fresh activation) that a Silent Transit will be scheduled. */
internal const val SINGULARITY_TRANSIT_PROBABILITY: Float = 0.03f
/** Lower bound for the transit-start offset within an activation, in ms. */
internal const val SINGULARITY_TRANSIT_DELAY_MIN_MS: Long = 30_000L
/** Upper bound (inclusive) for the transit-start offset within an activation, in ms. */
internal const val SINGULARITY_TRANSIT_DELAY_MAX_MS: Long = 120_000L
/** Duration of the silhouette's screen crossing, in ms. */
internal const val SINGULARITY_TRANSIT_DURATION_MS: Long = 30_000L
/** Ship vertical center as a fraction of screen height. 0.55 aligns roughly with the
 *  accretion disk's visible position in the Pixabay 238264 source under phone-portrait
 *  ZOOM. */
internal const val SINGULARITY_TRANSIT_Y_FRACTION: Float = 0.55f
/** Ship target width as a fraction of screen *width*. Icon-scale — small enough that
 *  the silhouette reads as a tiny far-off ship rather than a screen-dominating
 *  cathedral. On a 411dp phone this works out to ~33dp wide. Final width clamps to
 *  whichever is smaller between this and a height-derived width — see
 *  [SingularityTransitGeometry]. */
internal const val SINGULARITY_TRANSIT_WIDTH_FRACTION: Float = 0.08f

/** Transit-render state machine. Lifecycle parallels [singularityTimeMs]: lives in the
 *  ViewModel; survives config change + track change; resets only on style-change-TOWARD-
 *  SINGULARITY (each fresh activation). */
sealed interface SingularityTransitState {
    /** Initial; pre-first-tick. The roll has not been performed yet. */
    data object NotRolled : SingularityTransitState
    /** Dice hit; the transit will begin at [startMs] (elapsed-ms since activation). */
    data class Scheduled(val startMs: Long) : SingularityTransitState
    /** Dice missed for this activation. No transit will render until the user
     *  re-activates SINGULARITY (style-change-TOWARD), which resets state to NotRolled
     *  for a fresh roll. */
    data object Skipped : SingularityTransitState
}

/** Roll the Silent Transit dice. One-shot per activation. Returns [SingularityTransitState.Scheduled]
 *  on hit (with a uniformly-random offset in `[DELAY_MIN_MS, DELAY_MAX_MS]`) or
 *  [SingularityTransitState.Skipped] on miss. Caller responsible for not re-rolling.
 *
 *  Seeded-RNG injection for testability — production path uses [kotlin.random.Random.Default]. */
internal fun rollSilentTransit(rng: kotlin.random.Random): SingularityTransitState {
    return if (rng.nextFloat() < SINGULARITY_TRANSIT_PROBABILITY) {
        val offset = rng.nextLong(SINGULARITY_TRANSIT_DELAY_MIN_MS, SINGULARITY_TRANSIT_DELAY_MAX_MS + 1L)
        SingularityTransitState.Scheduled(startMs = offset)
    } else {
        SingularityTransitState.Skipped
    }
}

/** Realized transit geometry at a given `t`. `null` when no transit should render. */
internal data class SingularityTransitGeometry(
    /** Ship's center X in dp (may be negative or > screen — off-screen endpoints are
     *  valid). */
    val xCenterDp: Float,
    /** Ship's center Y in dp. */
    val yCenterDp: Float,
    /** Ship width in dp. */
    val widthDp: Float,
    /** Ship height in dp. */
    val heightDp: Float,
)

/** Compute the transit geometry at elapsed-ms `t` for a given activation. Returns `null`
 *  if the transit isn't currently rendering (`state` is `NotRolled` / `Skipped`, or
 *  `Scheduled` but `t` outside the transit window).
 *
 *  @param shipAspectRatio width/height of the silhouette asset. ≤0 → no transit (asset
 *    missing or invalid). Caller (composable) reads the painter's intrinsic size.
 *  @param driftXDp / driftYDp drift offsets in dp at the current frame. The ship's
 *    screen position adds these on top of its base screen-relative path so the ship
 *    moves *with* the cosmos rather than independently of it. The cosmos's Lissajous
 *    drift carries the ship — they share the cosmos's reference frame, not the user's
 *    (the ship transits through the video, not the screen). */
internal fun computeTransitGeometry(
    state: SingularityTransitState,
    tMs: Long,
    screenWidthDp: Float,
    screenHeightDp: Float,
    shipAspectRatio: Float,
    driftXDp: Float = 0f,
    driftYDp: Float = 0f,
): SingularityTransitGeometry? {
    if (shipAspectRatio <= 0f) return null
    val scheduled = state as? SingularityTransitState.Scheduled ?: return null
    val elapsed = tMs - scheduled.startMs
    if (elapsed < 0L || elapsed >= SINGULARITY_TRANSIT_DURATION_MS) return null

    val progress = elapsed.toFloat() / SINGULARITY_TRANSIT_DURATION_MS.toFloat()
    val targetWidth = screenWidthDp * SINGULARITY_TRANSIT_WIDTH_FRACTION
    val heightFromWidth = targetWidth / shipAspectRatio
    val heightCap = screenHeightDp * 0.6f
    val (widthDp, heightDp) = if (heightFromWidth > heightCap) {
        // Tall ships — height-capped, derive width.
        heightCap * shipAspectRatio to heightCap
    } else {
        targetWidth to heightFromWidth
    }
    // Boundary: pad the excursion by 1dp so that at progress=0 the ship's right
    // edge sits at x=-1dp (fully off-screen left), not at x=0dp (on the leftmost
    // screen column). Same at progress=1 — ship's left edge at screenWidthDp+1dp.
    val excursion = widthDp / 2f + 1f
    val xCenter = -excursion + (screenWidthDp + 2f * excursion) * progress + driftXDp
    val yCenter = screenHeightDp * SINGULARITY_TRANSIT_Y_FRACTION + driftYDp
    return SingularityTransitGeometry(
        xCenterDp = xCenter,
        yCenterDp = yCenter,
        widthDp = widthDp,
        heightDp = heightDp,
    )
}

/** Computed amplitude pair (integer source-pixels) per I10. */
internal data class SingularityAmplitudes(val ax: Int, val ay: Int) {
    val driftActive: Boolean
        get() = maxOf(ax, ay) >= SINGULARITY_DRIFT_FLOOR_SRC_PX
}

/**
 * Compute Lissajous drift amplitudes per I10. Inputs in source-pixel space.
 *
 * @param srcVisibleW source-pixel width actually visible within the rendered frame
 *   under ZOOM-fill. For portrait phones (3840×2160 → 1080×2400), the height fills
 *   first, scale-factor = 2400/2160; visible source width = 1080/scale = 972 px.
 * @param srcVisibleH source-pixel height actually visible within the rendered frame.
 * @param dstW rendered destination width in source-pixel-equivalents (== `srcVisibleW`
 *   in the ZOOM-fill scheme — both are the visible-window-in-source-pixels).
 * @param dstH rendered destination height in source-pixel-equivalents.
 *
 * NOTE: the headroom is `(SRC_WIDTH − srcVisibleW)` (and analogously height) — the *full*
 * source vs the *cropped visible window*. The form `floor((srcVisibleW − dstW)/2 · 0.85)`
 * would always be zero because in ZOOM-fill `srcVisibleW == dstW`. Amplitude is
 * floor(headroom/2 · 0.85) (e.g. ±1218 horizontal on Compact-portrait).
 */
internal fun computeSingularityAmplitudes(
    srcVisibleW: Int,
    srcVisibleH: Int,
): SingularityAmplitudes {
    val headroomW = (SINGULARITY_SRC_WIDTH - srcVisibleW).coerceAtLeast(0)
    val headroomH = (SINGULARITY_SRC_HEIGHT - srcVisibleH).coerceAtLeast(0)
    val ax = floor(headroomW / 2.0 * SINGULARITY_DRIFT_SAFETY).toInt()
    val ay = floor(headroomH / 2.0 * SINGULARITY_DRIFT_SAFETY).toInt()
    return SingularityAmplitudes(ax = ax, ay = ay)
}

/**
 * Lissajous offset at time `t` (seconds since ambient activation) given an
 * amplitude pair. Honors I11 (within ±A) and I16 (amplitudes below floor produce
 * identity output).
 *
 * The offset is a weighted sum of two sines per axis on
 * irrational period ratio — primary slow drift + secondary perturbation. Removes
 * the perceptible "abrupt edge bounce" of pure-sine motion (which has zero velocity
 * at the extremum) by ensuring no moment of true zero velocity. Weights sum to 1.0
 * so the ±A amplitude bound is preserved.
 *
 * Vesper Smoke also calls this function for its horizontal pan (with zero vertical
 * amplitude), so a change to the periods, weights or phase changes that style's pan too.
 */
internal fun lissajousOffsetAt(
    tSeconds: Double,
    amps: SingularityAmplitudes,
): Pair<Double, Double> {
    if (!amps.driftActive) return 0.0 to 0.0
    val txPrimary = sin(2.0 * PI * tSeconds / SINGULARITY_DRIFT_TX_SEC)
    val txSecondary = sin(2.0 * PI * tSeconds / SINGULARITY_DRIFT_TX_SECONDARY_SEC + SINGULARITY_DRIFT_PHI)
    val tx = amps.ax * (SINGULARITY_DRIFT_PRIMARY_WEIGHT * txPrimary +
                        SINGULARITY_DRIFT_SECONDARY_WEIGHT * txSecondary)
    val tyPrimary = sin(2.0 * PI * tSeconds / SINGULARITY_DRIFT_TY_SEC + SINGULARITY_DRIFT_PHI)
    val tySecondary = sin(2.0 * PI * tSeconds / SINGULARITY_DRIFT_TY_SECONDARY_SEC)
    val ty = amps.ay * (SINGULARITY_DRIFT_PRIMARY_WEIGHT * tyPrimary +
                        SINGULARITY_DRIFT_SECONDARY_WEIGHT * tySecondary)
    return tx to ty
}

/**
 * Singularity ambient composable. See KDoc at top of file for full invariant list.
 *
 * @param singularityTimeFlow ViewModel-hosted monotonic timestamp (ms since activation)
 *   for the Lissajous Drift `t`. Survives config change + track change. See I10.
 * @param onSingularityTick callback invoked each frame with the elapsed ms. ViewModel
 *   should update its hosted `MutableStateFlow<Long>` from this callback.
 * @param transitStateFlow ViewModel-hosted [SingularityTransitState] for the Silent
 *   Transit rite. Defaults to a one-shot `MutableStateFlow(NotRolled)` for previews
 *   and call sites that don't wire the rite — the dice never roll without a real flow.
 * @param onTransitRoll callback invoked once per activation to publish the rolled
 *   state into the ViewModel. No-op default — same caveat as `transitStateFlow`.
 */
@Composable
fun SingularityAmbient(
    singularityTimeFlow: StateFlow<Long>,
    onSingularityTick: (Long) -> Unit,
    modifier: Modifier = Modifier,
    transitStateFlow: StateFlow<SingularityTransitState>? = null,
    onTransitRoll: (SingularityTransitState) -> Unit = {},
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val configuration = LocalConfiguration.current

    val screenWidthDp = configuration.screenWidthDp.toFloat()
    val screenHeightDp = configuration.screenHeightDp.toFloat()

    // I12: amplitudes keyed on screenWidth/Height (rotation invalidates).
    // ZOOM-fill: scale-factor = max(screenW/srcW, screenH/srcH); visible source
    // window = (screenW/scale, screenH/scale) in source-pixel space.
    val amps = remember(screenWidthDp, screenHeightDp) {
        val density = context.resources.displayMetrics.density
        val screenWPx = (screenWidthDp * density).toInt().coerceAtLeast(1)
        val screenHPx = (screenHeightDp * density).toInt().coerceAtLeast(1)
        val scale = maxOf(
            screenWPx.toDouble() / SINGULARITY_SRC_WIDTH,
            screenHPx.toDouble() / SINGULARITY_SRC_HEIGHT,
        )
        val srcVisibleW = (screenWPx / scale).toInt().coerceAtMost(SINGULARITY_SRC_WIDTH)
        val srcVisibleH = (screenHPx / scale).toInt().coerceAtMost(SINGULARITY_SRC_HEIGHT)
        computeSingularityAmplitudes(srcVisibleW = srcVisibleW, srcVisibleH = srcVisibleH)
    }

    // Holder for the live MediaPlayer + TextureView for lifecycle-driven mutation.
    val holder = remember { SingularityPlaybackHolder() }

    val tMillis by singularityTimeFlow.collectAsStateWithLifecycle()

    // Silent Transit — one-shot dice roll per activation. The roll fires
    // on the first non-zero t-tick we observe in a NotRolled state. tMillis resets to
    // 0 and transitState resets to NotRolled on style-change-TOWARD-SINGULARITY (each
    // fresh activation) — `PlaybackViewModel.setAmbientStyle()` zeros both flows in
    // lockstep (time anchor BEFORE transit state, per the ordering invariant; see VM
    // comment). We detect the activation by re-rolling whenever we see tMillis
    // transition to non-zero while transitState is NotRolled.
    val transitState by (transitStateFlow ?: remember {
        kotlinx.coroutines.flow.MutableStateFlow<SingularityTransitState>(SingularityTransitState.NotRolled)
    }).collectAsStateWithLifecycle()
    LaunchedEffect(tMillis > 0L, transitState is SingularityTransitState.NotRolled) {
        if (tMillis > 0L && transitState is SingularityTransitState.NotRolled) {
            onTransitRoll(rollSilentTransit(kotlin.random.Random.Default))
        }
    }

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

    Box(modifier = modifier.fillMaxSize()) {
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
                                amps = amps,
                            )
                        }

                        override fun onSurfaceTextureSizeChanged(
                            surface: SurfaceTexture, width: Int, height: Int,
                        ) {
                            holder.onSizeChanged(width, height, amps)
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
                // Re-bind amplitudes if rotation occurred between compositions.
                holder.updateAmplitudes(amps)
            },
        )

        // Choreographer-driven time-tick into ViewModel. ViewModel hosts the `t`
        // anchor so it survives rotation. We feed elapsed-since-activation ms.
        LaunchedEffect(amps.driftActive) {
            if (!amps.driftActive) return@LaunchedEffect
            // Initial activation tick — ensures non-zero t value seeds the drift on
            // a cold start of the ambient.
            onSingularityTick(tMillis)
        }
        DisposableEffect(amps.driftActive, tMillis) {
            // Bridge the ViewModel-hosted `t` value into the TextureView transform.
            // Recomposition tick will fire when ViewModel publishes a new `t`.
            holder.applyTransform(tSeconds = tMillis / 1000.0, amps = amps)
            onDispose { /* no callback to remove — driver lives on Choreographer below */ }
        }
        // Frame-rate driver — pumps the ViewModel tick on each Choreographer frame.
        DisposableEffect(amps.driftActive) {
            if (!amps.driftActive) {
                return@DisposableEffect onDispose { }
            }
            // Anchor against the VM-hosted `t` so elapsed continues from where the
            // ViewModel left off across config change / re-entry. A fresh
            // `System.nanoTime()` anchor would clobber the VM value back toward zero
            // on every DisposableEffect rebuild — visible as a position jump per I10.
            val startNs = System.nanoTime() - tMillis * 1_000_000L
            val callback = object : Choreographer.FrameCallback {
                override fun doFrame(frameTimeNanos: Long) {
                    val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                    onSingularityTick(elapsedMs)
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

        // No album-art overlay here: NowPlayingScreen already renders album art centrally,
        // and no overlay effects sit on top of the cosmos. The Silent Transit silhouette below
        // is distinct — it is a *scene element* (a transiting object
        // occluding the disc), not an *effect on top of* the scene.

        // Silent Transit silhouette — guarded resource lookup so the composable
        // degrades gracefully when the asset isn't present. Skip cleanly if:
        // (a) drawable resource ID doesn't resolve, or
        // (b) transit state isn't currently rendering a frame.
        val transitResId = remember {
            context.resources.getIdentifier(
                "singularity_silent_transit", "drawable", context.packageName,
            )
        }
        if (transitResId != 0 && transitState is SingularityTransitState.Scheduled) {
            // Hoist the painter + intrinsic-aspect ratio
            // out of the per-frame recomposition path. Both are stable across the
            // composable's lifetime (the resource ID is itself remember-cached).
            val painter = painterResource(transitResId)
            val shipAspect = remember(painter) {
                val intrinsic = painter.intrinsicSize
                if (intrinsic.width > 0f && intrinsic.height > 0f) {
                    intrinsic.width / intrinsic.height
                } else 0f
            }
            // Compute the cosmos's drift offset in dp at this frame — the same offsets
            // the TextureView Matrix applies to the video, including the holder's per-axis fit factors that
            // shrink the drift to the picture's slack. The ship inherits these so it travels in the cosmos's
            // reference frame.
            val density = context.resources.displayMetrics.density
            val viewAspect = screenWidthDp.toDouble() / screenHeightDp
            val srcAspect = SINGULARITY_SRC_WIDTH.toDouble() / SINGULARITY_SRC_HEIGHT
            val (sx, sy) = if (srcAspect > viewAspect) {
                srcAspect / viewAspect to 1.0
            } else {
                1.0 to viewAspect / srcAspect
            }
            val (txSrc, tySrc) = lissajousOffsetAt(tMillis / 1000.0, amps)
            val driftXDp = ((txSrc / SINGULARITY_SRC_WIDTH) * screenWidthDp * sx * holder.driftFitX).toFloat()
            val driftYDp = ((tySrc / SINGULARITY_SRC_HEIGHT) * screenHeightDp * sy * holder.driftFitY).toFloat()
            val geom = computeTransitGeometry(
                state = transitState,
                tMs = tMillis,
                screenWidthDp = screenWidthDp,
                screenHeightDp = screenHeightDp,
                shipAspectRatio = shipAspect,
                driftXDp = driftXDp,
                driftYDp = driftYDp,
            )
            if (geom != null) {
                Image(
                    painter = painter,
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    colorFilter = ColorFilter.tint(Color.Black),
                    modifier = Modifier
                        .offset(
                            x = (geom.xCenterDp - geom.widthDp / 2f).dp,
                            y = (geom.yCenterDp - geom.heightDp / 2f).dp,
                        )
                        .size(
                            width = geom.widthDp.dp,
                            height = geom.heightDp.dp,
                        ),
                )
            }
        }
    }
}

/**
 * Live holder coordinating MediaPlayer + TextureView + drift transform across the
 * composable's lifecycle. Held in a `remember` so config change preserves the
 * MediaPlayer where possible (TextureView re-creation will still bounce the
 * Surface). Single-threaded — all access from the main thread.
 *
 * [bind] opens the current path: the 4K film at first. The first player error
 * while the 4K film is current switches the current path to its 1920 x 1080 copy
 * ([fallbackFilmPath]) and binds again, so every later bind of this holder opens
 * the copy. An error from the copy leaves a black surface.
 */
internal class SingularityPlaybackHolder {
    private var mediaPlayer: MediaPlayer? = null
    private var textureView: TextureView? = null
    private var surface: Surface? = null
    private var viewWidthPx: Int = 0
    private var viewHeightPx: Int = 0
    private var pendingAmps: SingularityAmplitudes = SingularityAmplitudes(0, 0)

    /** The path [bind] opens: [SINGULARITY_ASSET_PATH] until its player reports an error. */
    private var currentPath: String = SINGULARITY_ASSET_PATH

    /** Reused per-frame Matrix. Allocating a
     *  fresh Matrix in `applyTransform` at 60 Hz was ~60 small-object allocs/sec
     *  on the hot path. Reused single-threaded (main thread only); reset + scale
     *  + post-translate on each call. */
    private val frameMatrix: Matrix = Matrix()

    /** The per-axis factors the latest [applyTransform] scaled the drift by (1.0 until one runs); the ship rides the same. */
    var driftFitX: Double = 1.0
        private set
    var driftFitY: Double = 1.0
        private set

    /** Exposed for the DisposableEffect cleanup path. */
    var activeFrameCallback: Choreographer.FrameCallback? = null

    fun bind(
        context: android.content.Context,
        textureView: TextureView,
        surface: SurfaceTexture,
        viewWidthPx: Int,
        viewHeightPx: Int,
        amps: SingularityAmplitudes,
    ) {
        // Crash-vector guard: release any prior player +
        // surface before re-binding. Some OEM builds (notably Samsung) fire a second
        // `onSurfaceTextureAvailable` without an intervening `onSurfaceTextureDestroyed`
        // during rapid configuration changes. Without this pre-release, the prior
        // `MediaPlayer` and `android.view.Surface` native handles leak — accumulating
        // to an ANR or media-subsystem crash under sustained memory pressure on
        // low-RAM devices. Defensive try/catch: a partially-initialised state from
        // a prior bind that crashed mid-setup must not block re-binding. Note the
        // `this.surface` qualifier — the function-param `surface: SurfaceTexture`
        // shadows the field `Surface? = null` otherwise.
        try { mediaPlayer?.release() } catch (_: Throwable) {}
        mediaPlayer = null
        try { this.surface?.release() } catch (_: Throwable) {}
        this.surface = null

        this.textureView = textureView
        this.viewWidthPx = viewWidthPx
        this.viewHeightPx = viewHeightPx
        this.pendingAmps = amps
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
                        Log.w(TAG, "Ward II pin returned false — device may be unavailable; " +
                            "logcat will show mis-routing if it occurs")
                    }
                } else {
                    Log.w(TAG, "Ward II pin skipped: no BUILTIN_SPEAKER device on this Android target")
                }
                // I1: silent at three layers — attenuation here, no audio focus, route-pin above.
                setVolume(0f, 0f)
                // I2: loop. before prepare.
                isLooping = true
                setSurface(this@SingularityPlaybackHolder.surface)
                // Identity check, NOT null check. Two distinct hazards:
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
                    if (erroredMp === mediaPlayer && currentPath == SINGULARITY_ASSET_PATH) {
                        currentPath = fallbackFilmPath(SINGULARITY_ASSET_PATH)
                        Log.w(TAG, "Film refused: $SINGULARITY_ASSET_PATH (what=$what, extra=$extra); opening $currentPath")
                        textureView.surfaceTexture?.let { st ->
                            bind(textureView.context, textureView, st, this@SingularityPlaybackHolder.viewWidthPx, this@SingularityPlaybackHolder.viewHeightPx, pendingAmps)
                        }
                        true
                    } else {
                        false
                    }
                }
                prepareAsync()
            } catch (t: Throwable) {
                // Defensive — asset missing or corrupt. Composable degrades to a
                // black surface; no crash. Caller's gradient scrim suffices. A
                // synchronous failure here leaves a black surface, on either file;
                // the 1080p copy is selected only by the 4K player's error callback.
                release()
            }
        }
        mediaPlayer = mp
        applyTransform(tSeconds = 0.0, amps = amps)
    }

    fun onSizeChanged(widthPx: Int, heightPx: Int, amps: SingularityAmplitudes) {
        viewWidthPx = widthPx
        viewHeightPx = heightPx
        pendingAmps = amps
        applyTransform(tSeconds = 0.0, amps = amps)
    }

    fun updateAmplitudes(amps: SingularityAmplitudes) {
        pendingAmps = amps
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
        // guard (L713) becomes load-bearing against any stale `applyTransform`
        // call from outside the FrameCallback path (e.g. `onSizeChanged` arriving
        // after release, or the DisposableEffect t-bridge at L456-462 firing
        // post-release). Paired with the destruction-callback `return false` at
        // L435: that flip cedes SurfaceTexture ownership to TextureView, so a
        // stale `setTransform` → `invalidate()` → redraw would otherwise reach a
        // released SurfaceTexture (vendor-undefined). This null closes that
        // sequencing window. No known production race in the FrameCallback path.
        textureView = null
    }

    /**
     * Compose the ZOOM-fill base scale with the Lissajous Drift translation and
     * push the combined `Matrix` to the TextureView.
     */
    fun applyTransform(tSeconds: Double, amps: SingularityAmplitudes) {
        val tv = textureView ?: return
        if (viewWidthPx <= 0 || viewHeightPx <= 0) return
        // Compute the ZOOM-fill scale: source 3840x2160 fills view; cropped side
        // is the one whose ratio is smaller relative to view.
        val viewAspect = viewWidthPx.toDouble() / viewHeightPx
        val srcAspect = SINGULARITY_SRC_WIDTH.toDouble() / SINGULARITY_SRC_HEIGHT
        // The base TextureView contract scales source-to-view as 1:1 fill (each
        // axis independently). To get ZOOM-fill we set scaleX, scaleY relative
        // to the implicit fill so the result is uniformly scaled, crops excess.
        val sx: Double
        val sy: Double
        if (srcAspect > viewAspect) {
            // source wider — letterbox would put bars on top+bottom under FIT;
            // for ZOOM we scale X to over-fill and keep Y at 1, then crop X.
            sx = srcAspect / viewAspect
            sy = 1.0
        } else {
            sx = 1.0
            sy = viewAspect / srcAspect
        }
        // Lissajous translation in source-pixel space → translate as fraction of
        // view dimension. Reuse `frameMatrix` instead of allocating per frame.
        val (txSrc, tySrc) = lissajousOffsetAt(tSeconds, amps)
        // Each axis is scaled down to the picture's real slack, so a view wider or taller than the drift was sized for
        // never pans off the film.
        val fitX = driftFitFactor(
            (amps.ax.toDouble() / SINGULARITY_SRC_WIDTH) * viewWidthPx * sx,
            (sx - 1.0) * viewWidthPx / 2.0,
        )
        val fitY = driftFitFactor(
            (amps.ay.toDouble() / SINGULARITY_SRC_HEIGHT) * viewHeightPx * sy,
            (sy - 1.0) * viewHeightPx / 2.0,
        )
        driftFitX = fitX
        driftFitY = fitY
        val txViewPx = (txSrc / SINGULARITY_SRC_WIDTH) * viewWidthPx * sx * fitX
        val tyViewPx = (tySrc / SINGULARITY_SRC_HEIGHT) * viewHeightPx * sy * fitY

        frameMatrix.reset()
        frameMatrix.setScale(sx.toFloat(), sy.toFloat(), viewWidthPx / 2f, viewHeightPx / 2f)
        frameMatrix.postTranslate(txViewPx.toFloat(), tyViewPx.toFloat())
        tv.setTransform(frameMatrix)
    }
}
