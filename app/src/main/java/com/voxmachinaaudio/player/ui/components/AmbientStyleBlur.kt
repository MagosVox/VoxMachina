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
import android.os.Build
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.util.lerp
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.allowHardware
import coil3.request.transformations
import coil3.size.Size
import com.voxmachinaaudio.player.ui.util.rememberReduceMotion
import kotlinx.coroutines.channels.Channel

/**
 * Image-based ambient styles. All share:
 * - Lissajous pan + breath motion
 * - Two-layer Coil crossfade with pendingLayer guard
 * - Ambient veil during transitions
 * - API < 31: bitmap pre-blurred via [StackBlurTransformation] at decode time + reduced 30% dark scrim
 *
 * Behaviour:
 * - API < 31 paths pre-blur bitmaps via [StackBlurTransformation] at Coil decode
 *   time. Decode targets derive from display metrics at half-resolution. Blur radii are
 *   expressed as a fraction of decoded width for density-independent apparent spread. (API >= 31
 *   decodes at a quarter of the box through [ambientBlurRequest], the one funnel Blur,
 *   Dual Parallax, Prismatic and the lit cover share.)
 * - API < 31 dark-scrim alpha is 0.30f (a visual-weight trim, not blur
 *   compensation — the gradient scrim in AmbientBackground carries readability).
 * - Prismatic's pending loader uses the same ImageRequest shape on API < 31 for cache parity
 *   with visible channels, preventing a blank-on-swap hitch.
 * - Blur, Dual Parallax and Prismatic do not call [blurredAlphaLayer]; they pre-blur at decode through
 *   [ambientBlurRequest]. Its callers are Cantor, Now Playing's rack-focus art and AlbumDetail.
 *   On API >= 31 [blurredAlphaLayer] collapses `.blur(r) + .graphicsLayer { alpha }` into a single
 *   `graphicsLayer` block.
 * - All [manageCoilTransition] state writes route through a single
 *   LaunchedEffect-owned coroutine via [Channel<TransitionEvent>]. Near-layer
 *   AsyncImage callbacks signal [TransitionEvent]; they do not mutate state directly.
 * - At every AsyncImage call site that owns a [TransitionEvent] signal,
 *   the URI (and for Prismatic, the pendingLayer index) is captured into a
 *   composable-scope `val` BEFORE the AsyncImage is constructed. Kotlin lambdas
 *   capture `val` locals by value at lambda-construction time — a stale callback
 *   fired after recompose sends the OLD captured URI, which the collector's
 *   generation-bracket guard (currentUriAtSlot == event.uri) correctly drops.
 */


/**
 * The shared pan and breath, as READS: `panX`, `panY` and `breath` read the animations' states when they are asked, so a
 * consumer that asks inside its `graphicsLayer` lambda observes them in the layer phase and the ambient's composition
 * never re-runs for the motion (it does not read all three in composition). A null
 * state is rest (pan 0, breath 1.0), the reduce-motion field.
 */
private class LissajousMotion(
    private val panXState: State<Float>?,
    private val panYState: State<Float>?,
    private val breathState: State<Float>?,
    private val gain: Float = 1f,
) {
    val panX: Float get() = if (panXState == null) 0f else panXState.value * gain
    val panY: Float get() = if (panYState == null) 0f else panYState.value * gain
    val breath: Float get() = breathState?.value ?: 1f

    /** The same path with its pan scaled by [gain]; breath untouched. Rest (pan 0) stays rest. */
    fun amplified(gain: Float): LissajousMotion = LissajousMotion(panXState, panYState, breathState, this.gain * gain)
}

/**
 * Per-style tuning: Dual Parallax and Prismatic carry a brightness and movement gain;
 * Blur keeps the shared motion as it is.
 *
 * Overscan check (translation <= (scale - 1) / 2, worst case at bottomExtension = 1):
 * - Dual Parallax near layer, now 1.5x (margin 0.25): panX 0.08 x gain, panY 0.06 x gain + 0.10.
 * - Dual Parallax deep layer, 1.6x (margin 0.30): 0.7 x the near pan, + 0.12.
 * - Prismatic, 1.8x (margin 0.40): panX 0.08 x gain + split; panY 0.06 x gain + 0.12 + split. The split is a
 *   fraction of the SHORTER side, so on either axis it is at most PRISMATIC_CHROMA_SPLIT of that axis:
 *   X 0.128 + 0.14 = 0.268, Y 0.096 + 0.12 + 0.14 = 0.356, both within 0.40.
 */
private const val DUAL_PARALLAX_MOTION_GAIN = 1.25f
private const val DUAL_PARALLAX_NEAR_SCALE = 1.5f
private const val DUAL_PARALLAX_DEEP_ALPHA = 0.75f
private const val DUAL_PARALLAX_NEAR_ALPHA = 0.40f
private const val PRISMATIC_MOTION_GAIN = 1.6f
private const val PRISMATIC_SCALE = 1.8f
/** Red and blue sit this far from green (fraction of the shorter side), orbiting it. */
private const val PRISMATIC_CHROMA_SPLIT = 0.14f
private const val PRISMATIC_CHROMA_ORBIT_MS = 8_000
/**
 * Prismatic's own blur, tighter than Blur's 80dp: a wide blur smooths the art into gradients,
 * and a shifted gradient shows little colour, so the fringes need edges to split. The API < 31
 * StackBlur fraction scales with it (0.046 at 80dp); the pending loader shares it for cache parity.
 */
/** The Blur ambient's own sigma on API < 31, as a fraction of the half width. */
private const val BLUR_STACK_FRACTION = 0.046f

/** A decode-time blur works on a decode this many times smaller per axis, with the sigma divided by the same. */
private const val BLUR_DECODE_REDUCTION = 4

private const val PRISMATIC_BLUR_DP = 36
private const val PRISMATIC_BLUR_FRACTION = 0.046f * PRISMATIC_BLUR_DP / 80f
/** Each channel copy is lifted by this gain before stacking (highlights clip, by design). */
private const val PRISMATIC_CHANNEL_GAIN = 2f

/** Dual Parallax's blurs (pre-blur sigmas, dp) and the API < 31 StackBlur fractions of the decoded width. */
private const val DUAL_PARALLAX_DEEP_BLUR_DP = 120
private const val DUAL_PARALLAX_NEAR_BLUR_DP = 40
private const val DUAL_PARALLAX_DEEP_STACK_FRACTION = 0.065f
private const val DUAL_PARALLAX_NEAR_STACK_FRACTION = 0.022f

/**
 * One channel copy for Prismatic: isolates [channel] (0 red, 1 green, 2 blue), lifts it by
 * [PRISMATIC_CHANNEL_GAIN], and scales its alpha by [weight]. The copies stack source-over in
 * the order red, green, blue with weights 1, 1/2, 1/3, so each contributes an equal third at
 * rest; during the 1 s track crossfade (layer alpha below 1) the field leans red.
 * Returned as a 4x5 colour matrix: [GaussianBlurTransformation] applies it before the blur (API >= 31), and
 * [PrismaticChannel.filter] draws with it (API < 31).
 */
private fun prismaticChannelMatrix(channel: Int, weight: Float): FloatArray {
    val m = FloatArray(20)
    m[channel * 5 + channel] = PRISMATIC_CHANNEL_GAIN
    m[18] = weight
    return m
}

/** One Prismatic channel copy: its [matrix], its [sign] on the orbit (red +1, green 0, blue -1), and the matrix as a draw-time [filter]. */
private class PrismaticChannel(val matrix: FloatArray, val sign: Float) {
    val filter: ColorFilter = ColorFilter.colorMatrix(ColorMatrix(matrix))
}

/**
 * Shared pan+breath motion source for all three image-based ambient styles
 * (BlurAmbient, DualParallaxAmbient, PrismaticAmbient). Amplitudes and periods are
 * magnitude-tuned: a wider, livelier drift at an unchanged
 * contemplative slowness. The three periods (10 / 13 / 7 s) are pairwise coprime so the
 * composite path does not visibly loop.
 *
 * **Reduce-motion (registry.L3 / registry.H4-rm).** Continuous, non-user-initiated
 * auto-motion must yield to a static treatment under the OS reduce-motion policy. When
 * [rememberReduceMotion] is active this returns rest (pan 0, breath 1.0) — the field is
 * still, and each consumer's 1.5–1.8× overscale still fully covers the viewport at rest.
 *
 * **Overscan-margin dependency.** Each consumer contains the viewport iff its composite
 * translation ≤ (scale − 1) / 2. Dual Parallax and Prismatic amplify the pan by their own
 * gains (see the per-style constants above). Worst cases: Prismatic 0.356 against 0.40 (the
 * tightest), Dual Parallax's near layer 0.175 against 0.25, Blur 0.18 against 0.25.
 * Containment holds by this arithmetic, not by a regression test: a future amplitude bump
 * must re-check Prismatic's margin first.
 */
@Composable
private fun rememberLissajousMotion(): LissajousMotion {
    val infinite = rememberInfiniteTransition(label = "ambient")
    // The three animations are held as States and NOT read here: reading them in composition recomposed the whole
    // ambient every frame. The consumers read them in their graphicsLayer lambdas (the layer phase).
    val panX = infinite.animateFloat(
        initialValue = -0.08f, targetValue = 0.08f,
        animationSpec = infiniteRepeatable(tween(10_000, easing = FastOutSlowInEasing), RepeatMode.Reverse),
        label = "panX",
    )
    val panY = infinite.animateFloat(
        initialValue = -0.06f, targetValue = 0.06f,
        animationSpec = infiniteRepeatable(tween(13_000, easing = FastOutSlowInEasing), RepeatMode.Reverse),
        label = "panY",
    )
    val breath = infinite.animateFloat(
        initialValue = 1.00f, targetValue = 1.04f,
        animationSpec = infiniteRepeatable(tween(7_000, easing = FastOutSlowInEasing), RepeatMode.Reverse),
        label = "breath",
    )
    // registry.L3 / registry.H4-rm — yield to a static field under the OS reduce-motion
    // policy. rememberReduceMotion() is evaluated on every pass (in the branch condition),
    // never conditionally skipped, so this is Rules-of-Hooks safe.
    if (rememberReduceMotion()) return LissajousMotion(null, null, null)
    return LissajousMotion(panX, panY, breath)
}


/**
 * Collapses `Modifier.blur(radius) + graphicsLayer { alpha }` into ONE `graphicsLayer` block,
 * halving the per-layer RenderNode count and eliminating the Adreno Vulkan RenderEffect-stacking
 * crash class.
 *
 * All four properties are co-located to match the full semantic contract of `Modifier.blur`:
 * - `renderEffect` — applies the BlurEffect (API ≥ 31 path).
 * - `alpha` — layer alpha, previously the second nested graphicsLayer.
 * - `clip = true` — matches `Modifier.blur`'s internal clip behavior (BlurredEdgeTreatment.Rectangle).
 * - `shape = RectangleShape` — matches `Modifier.blur`'s BlurredEdgeTreatment.Rectangle default.
 * - `TileMode.Clamp` — matches `Modifier.blur`'s default edge-sampling mode (pre-verified for
 *   Compose UI 1.10.5 / BOM 2026.03.00).
 *
 * §ui.U2: Any `graphicsLayer` non-default property OR
 * `Modifier.blur` on API ≥31 forces RenderNode materialization. Two stacked RenderNodes per
 * layer provoke the vkBeginCommandBuffer crash class under multi-layer crossfade. Collapse
 * into one.
 *
 * API <31 callers use a standalone `graphicsLayer { alpha = ... }` (no blur) inside the
 * dark-scrim fallback branches. No legacy wrapper composable; the fallback is inline. (The ambients' API <31 paths
 * are [PreBlurredLayer]'s Crop draw over a StackBlur decode, [ambientBlurRequest].)
 *
 * **Sub-pixel defensive guard.** `RenderEffect.createBlurEffect(0f, 0f, ...)` returns a
 * native pointer that fails the `NativeAllocationRegistry.registerNativeAllocation` check
 * on API 31 — `IllegalArgumentException: nativePtr is null`. Newer kernels (API 36+
 * verified) silently tolerate the zero radius. This modifier therefore skips the
 * `renderEffect` assignment when `blurRadiusPx < 0.5f`, falling through to a plain
 * `graphicsLayer { alpha; clip; shape }` chain. Callers that animate blur radius via
 * `lerp(0f, max, progress)` or `lerp(max, 0f, progress)` hit zero at the rest endpoints
 * and would otherwise crash on API 31 (Android 12).
 *
 * **Why `< 0.5f` not `<= 0f`.** Sub-pixel blur is visually indistinguishable from no blur
 * — coercing tiny positives to the no-effect path costs nothing perceptual and protects
 * against any kernel quirk where `createBlurEffect(epsilon, epsilon, …)` also returns a
 * null nativePtr (the documented failure is exact-zero, but the float-arithmetic surface
 * around `lerp` endpoints can produce micro-positives like `1e-7f` that some kernels
 * may treat the same way). Belt-and-suspenders hardening.
 *
 * **`remember`-stabilized identity.** The
 * `RenderEffect` is constructed inside a `remember(blurRadiusPx)` block in the composable
 * scope, not inside the `graphicsLayer { ... }` layer-update lambda. This stabilizes the
 * Kotlin-side identity of the native `SkImageFilter` across alpha-animation frames at fixed
 * radius, preventing GC reclamation while HWUI holds an in-flight command-buffer reference.
 */
@Composable
@androidx.annotation.RequiresApi(Build.VERSION_CODES.S)
internal fun Modifier.blurredAlphaLayer(blurRadiusPx: Float, alpha: Float): Modifier {
    // RenderEffect identity is stable across alpha-animation frames at fixed radius. Constructing it
    // per lambda invocation would discard the RenderEffect Kotlin object every frame, allowing GC to
    // reclaim the native SkImageFilter while HWUI's RenderNode still held an in-flight command-buffer
    // reference to it (an SkImageFilter use-after-free). `remember(blurRadiusPx)` stabilizes
    // Kotlin-side ownership (at fixed radius — animated-radius call sites narrow the hazard
    // window but do not fully close it) so the native filter's lifetime
    // brackets HWUI's reference.
    //
    // This is the filter-side of the lifetime-asymmetry class, orthogonal to allowHardware(false)
    // (bitmap-side) and the single-graphicsLayer collapse (RenderNode-count side).
    val renderEffect = remember(blurRadiusPx) {
        if (blurRadiusPx >= 0.5f) {
            android.graphics.RenderEffect
                .createBlurEffect(blurRadiusPx, blurRadiusPx, android.graphics.Shader.TileMode.CLAMP)
                .asComposeRenderEffect()
        } else null
    }
    return this.graphicsLayer {
        this.renderEffect = renderEffect
        this.alpha = alpha
        clip = true
        shape = RectangleShape
    }
}

/**
 * Lambda-param overload of [blurredAlphaLayer] — defers reading [blurRadiusPx] and [alpha] to
 * the `graphicsLayer` update lambda (draw/layer phase) instead of composition scope, so a
 * caller animating either value does NOT force composition-scope recomposition of the whole
 * subtree on every frame. Reuses this file's audited leaf rather than
 * hand-rolling a second blur primitive.
 *
 * `RackFocusArt` (`ui/screens/NowPlayingScreen.kt`) reading `progressAnim.value` at composition
 * scope would force the `BoxWithConstraints`/`SubcomposeAsyncImage` subtree to recompose every
 * frame for the ~500ms ramp. This overload lets that caller pass `{ progressAnim.value }`-derived
 * lambdas so only the `graphicsLayer` lambda re-executes per frame — the two art layers (and their
 * `remember`ed requests/painters, already stable) compose once.
 *
 * The zero-radius `NativeAllocationRegistry` guard (`blurRadiusPx() >= 0.5f`) and the
 * `remember`-stabilized `RenderEffect` identity do NOT apply
 * the same way here: the effective radius changes every frame by design (that is the point of
 * deferring the read), so identity is intentionally NOT `remember`-stabilized across frames —
 * this path trades the GC-reclamation hazard for the composition-scope recompose
 * storm, which is not a valid trade at fixed radius but IS the
 * correct trade for an animated radius already changing every frame regardless (a fresh
 * `RenderEffect` object per frame is unavoidable if the radius itself is not stable). Callers
 * with a FIXED radius should use the value-param overload above, not this one.
 */
@Composable
@androidx.annotation.RequiresApi(Build.VERSION_CODES.S)
internal fun Modifier.blurredAlphaLayer(blurRadiusPx: () -> Float, alpha: () -> Float): Modifier =
    this.graphicsLayer {
        val radius = blurRadiusPx()
        this.renderEffect = if (radius >= 0.5f) {
            android.graphics.RenderEffect
                .createBlurEffect(radius, radius, android.graphics.Shader.TileMode.CLAMP)
                .asComposeRenderEffect()
        } else {
            null
        }
        this.alpha = alpha()
        clip = true
        shape = RectangleShape
    }


internal class CoilLayerState {
    var layerAUri by mutableStateOf<String?>(null)
    var layerBUri by mutableStateOf<String?>(null)
    var activeLayer by mutableIntStateOf(0)
    var pendingLayer by mutableIntStateOf(-1)
    var veilActive by mutableStateOf(false)
}

@Composable
internal fun rememberCoilLayerState(): CoilLayerState = remember { CoilLayerState() }

// ---- V11: TransitionEvent — near-layer callback signals, LaunchedEffect owns all state writes ----

/**
 * Events produced exclusively by near-layer AsyncImage callbacks.
 *
 * DELIBERATE DESIGN: DualParallaxAmbient deep-layer callbacks (the two deep
 * [PreBlurredLayer]s in this file) remain empty stubs (`onSuccess = {}`, `onError = {}`). They are NOT promoted to
 * event producers here. Promoting them would change the existing activeLayer-flip timing — that
 * is a behavioral delta, not just an atomicity fix, and is explicitly out of scope.
 *
 * [uri] carries the URI the near-layer AsyncImage was loading at callback fire time. The
 * LaunchedEffect collector cross-checks this against the URI currently held in the matching
 * state slot — if they differ, the event is from a prior generation (stale same-slot scenario:
 * two consecutive skips targeting the same layer index) and is dropped silently. Closes the
 * generation-bracket gap.
 */
internal sealed interface TransitionEvent {
    /** Near-layer image loaded successfully. [uri] is the URI that was loading. */
    data class NearLayerSuccess(val pendingLayerIndex: Int, val uri: String) : TransitionEvent
    /** Near-layer image failed to load. [uri] is the URI that was loading. */
    data class NearLayerError(val pendingLayerIndex: Int, val uri: String) : TransitionEvent
}

@Composable
internal fun manageCoilTransition(
    artworkUri: String?,
    state: CoilLayerState,
    events: Channel<TransitionEvent>,
) {
    LaunchedEffect(artworkUri) {
        // Read state at effect-execution time, not at composable-scope capture time.
        // Capturing activeLayerHasArt outside this lambda would go stale on rapid track-change
        // paths where state.activeLayer flips mid-effect via a queued event from a prior generation.
        val activeLayerHasArt = when (state.activeLayer) {
            0 -> state.layerAUri != null
            else -> state.layerBUri != null
        }

        val targetLayer = if (state.activeLayer == 0) 1 else 0
        state.pendingLayer = targetLayer

        if (artworkUri != null) {
            if (targetLayer == 0) state.layerAUri = artworkUri
            else state.layerBUri = artworkUri
            if (activeLayerHasArt) state.veilActive = true

            // Collect near-layer events. The loop runs until this LaunchedEffect
            // is cancelled (artworkUri changed → new key → new effect starts).
            // All state mutations happen here — callbacks only signal; they never
            // write state directly (V11 atomicity invariant).
            for (event in events) {
                when (event) {
                    is TransitionEvent.NearLayerSuccess -> {
                        // Generation-bracket guard: reject stale same-slot
                        // events where two consecutive skips targeted the same layer index.
                        // The slot guard (pendingLayer == pendingLayerIndex) alone is insufficient
                        // when activeLayer doesn't flip between skips; URI cross-check closes it.
                        val currentUriAtSlot = if (event.pendingLayerIndex == 0) state.layerAUri else state.layerBUri
                        if (state.pendingLayer == event.pendingLayerIndex && currentUriAtSlot == event.uri) {
                            state.activeLayer = event.pendingLayerIndex
                            state.pendingLayer = -1
                            state.veilActive = false
                        }
                        // else: stale event from prior generation — drop silently
                    }
                    is TransitionEvent.NearLayerError -> {
                        val currentUriAtSlot = if (event.pendingLayerIndex == 0) state.layerAUri else state.layerBUri
                        if (state.pendingLayer == event.pendingLayerIndex && currentUriAtSlot == event.uri) {
                            state.layerAUri = null
                            state.layerBUri = null
                            state.activeLayer = event.pendingLayerIndex
                            state.pendingLayer = -1
                            state.veilActive = false
                        }
                        // else: stale error from prior generation — drop silently
                    }
                }
            }
        } else {
            if (activeLayerHasArt) {
                state.veilActive = true
                kotlinx.coroutines.delay(150)
            }
            state.layerAUri = null
            state.layerBUri = null
            state.activeLayer = targetLayer
            state.pendingLayer = -1
            state.veilActive = false
        }
    }
}


@Composable
internal fun BlurAmbient(
    artworkUri: String?,
    trackArtist: String,
    palette: AmbientPalette,
    bottomExtension: Float = 0f,
) {
    // Overscan-containment parity with sibling ambient styles (StainedGlass, AuramiteShimmer):
    // the translationY term size.height*0.12f*bottomExtension must stay inside the overscale
    // margin. The producer bounds it to [0,1]; the clamp defends the invariant at consumption.
    val bottomExtension = bottomExtension.coerceIn(0f, 1f)
    val motion = rememberLissajousMotion()
    val state = rememberCoilLayerState()
    // V11: channel is remembered for the lifetime of this composable; LaunchedEffect
    // inside manageCoilTransition is the sole consumer of events from this channel.
    val events = remember { Channel<TransitionEvent>(Channel.UNLIMITED) }
    // Explicit close on composable disposal — makes ownership contract explicit;
    // post-dispose trySend returns false (closed-channel signal) instead of enqueue-to-GC.
    DisposableEffect(events) {
        onDispose { events.close() }
    }
    manageCoilTransition(artworkUri, state, events)

    val layerAAlpha by animateFloatAsState(
        if (state.activeLayer == 0) 1f else 0f, tween(1000, easing = FastOutSlowInEasing), label = "blurLA")
    val layerBAlpha by animateFloatAsState(
        if (state.activeLayer == 1) 1f else 0f, tween(1000, easing = FastOutSlowInEasing), label = "blurLB")
    val veilAlpha by animateFloatAsState(
        if (state.veilActive) 0.6f else 0f,
        tween(if (state.veilActive) 150 else 300, easing = FastOutSlowInEasing), label = "blurVeil")

    // V3: blurRadiusPx hoisted outside graphicsLayer lambda (lambda runs on draw thread
    // without Density context; Dp→px conversion requires Density).
    val density = LocalDensity.current
    val blurRadiusDp = 80.dp
    val blurRadiusPx = remember(blurRadiusDp, density) {
        with(density) { blurRadiusDp.toPx() }
    }
    val configuration = LocalConfiguration.current
    val halfWidthPx = remember(configuration, density) {
        with(density) { configuration.screenWidthDp.dp.toPx().toInt() / 2 }
    }
    val halfHeightPx = remember(configuration, density) {
        with(density) { configuration.screenHeightDp.dp.toPx().toInt() / 2 }
    }
    // Context hoisted once for this composable scope.
    // Used to build allowHardware(false) ImageRequests for blurredAlphaLayer-fed AsyncImages.
    val context = LocalContext.current

    // See Modifier.ambientTopFence in AmbientBackground.kt.
    Box(modifier = Modifier.fillMaxSize().ambientTopFence()) {
        Box(
            modifier = Modifier.fillMaxSize().graphicsLayer {
                scaleX = 1.5f * motion.breath; scaleY = 1.5f * motion.breath
                translationX = size.width * motion.panX
                translationY = size.height * motion.panY + size.height * 0.12f * bottomExtension
            },
        ) {
            // The dominant-colour underlay stays at full alpha, always, so a cover with transparency never shows
            // what lies beneath (the ambient's box is fenced, but the stage's veil and the screen behind are not).
            Box(modifier = Modifier.fillMaxSize().background(palette.dominant))

            // The 80dp blur is not a per-frame RenderEffect. The pre-blurred
            // pair is the shared funnel's ([ambientBlurRequest] and [PreBlurredLayer]), as Dual Parallax and Prismatic's. API >= 31:
            // the source is blurred ONCE at decode by GaussianBlurTransformation (a true Gaussian, at a quarter-size decode and a
            // quarter sigma) and drawn as one bilinear quad under this graphicsLayer's moving matrix; only the layer
            // alpha remains per frame. No RenderEffect is made here, so the tombstone-24 SkImageFilter lifetime hazard (see
            // blurredAlphaLayer) does not arise. API < 31: StackBlur at decode, drawn Crop. The success event, and so the
            // crossfade, waits for the blurred bitmap: nothing unblurred is ever shown.
            //
            // Each URI is captured at composable scope into an immutable local BEFORE the layer is constructed; the
            // callbacks send that captured URI, so a stale callback after recompose is dropped by the collector's guard.
            // The requests carry allowHardware(false) (the funnel builds them so).
            val layerAModel = state.layerAUri
            val layerARequest = remember(layerAModel, blurRadiusPx, halfWidthPx, halfHeightPx) {
                layerAModel?.let { ambientBlurRequest(context, it, blurRadiusPx, null, BLUR_STACK_FRACTION, halfWidthPx, halfHeightPx) }
            }
            PreBlurredLayer(
                layerARequest, layerAAlpha, 1f,
                onSuccess = { layerAModel?.let { events.trySend(TransitionEvent.NearLayerSuccess(0, it)) } },
                onError = { layerAModel?.let { events.trySend(TransitionEvent.NearLayerError(0, it)) } },
            )
            val layerBModel = state.layerBUri
            val layerBRequest = remember(layerBModel, blurRadiusPx, halfWidthPx, halfHeightPx) {
                layerBModel?.let { ambientBlurRequest(context, it, blurRadiusPx, null, BLUR_STACK_FRACTION, halfWidthPx, halfHeightPx) }
            }
            PreBlurredLayer(
                layerBRequest, layerBAlpha, 1f,
                onSuccess = { layerBModel?.let { events.trySend(TransitionEvent.NearLayerSuccess(1, it)) } },
                onError = { layerBModel?.let { events.trySend(TransitionEvent.NearLayerError(1, it)) } },
            )
        }

        // API <31 scrim — reduced from 0.55f to 0.30f now that real blur is present;
        // visual-weight trim, not blur compensation.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            Box(modifier = Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.30f)))
        }
        if (veilAlpha > 0f) {
            Box(modifier = Modifier.fillMaxSize().background(Color.Black.copy(alpha = veilAlpha)))
        }
    }
}

// ==== PRE-BLURRED LAYER (shared by Dual Parallax and Prismatic) ====

/**
 * The request for one blurred layer image (the ONE funnel for every decode-time blur: Blur, Dual
 * Parallax, Prismatic and the lit cover). API >= 31: the source is decoded at a QUARTER of the box ([BLUR_DECODE_REDUCTION]
 * per axis; the box being twice [halfWidthPx] by [halfHeightPx]) and blurred ONCE there by [GaussianBlurTransformation] at a
 * quarter of [sigmaPx] (sigma in the pixels of the full box; the transformation's low-resolution sigma stays at least its
 * `MIN_LOW_RES_SIGMA` while the quarter sigma is 8 px or more), centre-cropped to the box's aspect and clamped at its edges as the
 * layer's `RenderEffect` blur was; [colourMatrix], if any, is applied BEFORE the blur, as the layer's colour filter was; the
 * caller draws it FillBounds, one bilinear quad. API < 31: the half-size [StackBlurTransformation] at [stackFraction] of the
 * half width, drawn Crop; there [colourMatrix] is NOT applied, the caller keeps its draw-time colour filter, unless
 * [gaussianBelowS] (the lit cover, whose Gaussian runs on every API level). Hardware bitmaps are off on both (the transformation reads pixels).
 */
internal fun ambientBlurRequest(
    context: Context,
    uri: String,
    sigmaPx: Float,
    colourMatrix: FloatArray?,
    stackFraction: Float,
    halfWidthPx: Int,
    halfHeightPx: Int,
    gaussianBelowS: Boolean = false,
): ImageRequest {
    val builder = ImageRequest.Builder(context).data(uri).allowHardware(false)
    return if (gaussianBelowS || Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        builder
            .size(
                Size(
                    (halfWidthPx * 2 / BLUR_DECODE_REDUCTION).coerceAtLeast(1),
                    (halfHeightPx * 2 / BLUR_DECODE_REDUCTION).coerceAtLeast(1),
                ),
            )
            .transformations(GaussianBlurTransformation(sigmaPx / BLUR_DECODE_REDUCTION, colourMatrix))
            .build()
    } else {
        builder
            .transformations(StackBlurTransformation((halfWidthPx * stackFraction).toInt().coerceAtLeast(1)))
            .size(Size(halfWidthPx, halfHeightPx))
            .build()
    }
}

/**
 * One pre-blurred layer image: [request] drawn FillBounds (API >= 31, already cropped and blurred) or Crop (API < 31),
 * under a layer whose only per-frame property is alpha, [alpha] x [alphaGain]. Shown while [request] is set or [alpha]
 * has not faded out (> 0.05), as the live-blur layers were.
 */
@Composable
internal fun PreBlurredLayer(
    request: ImageRequest?,
    alpha: Float,
    alphaGain: Float,
    colorFilter: ColorFilter? = null,
    onSuccess: () -> Unit = {},
    onError: () -> Unit = {},
) {
    if (request == null && alpha <= 0.05f) return
    AsyncImage(
        model = request,
        contentDescription = null,
        contentScale = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) ContentScale.FillBounds else ContentScale.Crop,
        modifier = Modifier.fillMaxSize().graphicsLayer { this.alpha = alpha * alphaGain },
        colorFilter = colorFilter,
        onSuccess = { onSuccess() },
        onError = { onError() },
    )
}


/**
 * No live blur. Each of the four layer images (deep and near, slots A and B) is pre-blurred at decode, at its own
 * sigma (deep 120 dp, near 40 dp: two distinct images per slot, as the cache key carries sigma), by [ambientBlurRequest];
 * the parallax scale and offsets stay live in the layers' `graphicsLayer` lambdas.
 */
@Composable
internal fun DualParallaxAmbient(
    artworkUri: String?,
    trackArtist: String,
    palette: AmbientPalette,
    bottomExtension: Float = 0f,
) {
    // Overscan-containment parity (see BlurAmbient): the clamp bounds the bottomExtension term
    // the near and deep layers add to their pan.
    val bottomExtension = bottomExtension.coerceIn(0f, 1f)
    val motion = rememberLissajousMotion().amplified(DUAL_PARALLAX_MOTION_GAIN)
    val state = rememberCoilLayerState()
    // V11: channel for near-layer events only. See TransitionEvent KDoc for deep-stub rationale.
    val events = remember { Channel<TransitionEvent>(Channel.UNLIMITED) }
    // Explicit close on composable disposal.
    DisposableEffect(events) {
        onDispose { events.close() }
    }
    manageCoilTransition(artworkUri, state, events)

    val layerAAlpha by animateFloatAsState(
        if (state.activeLayer == 0) 1f else 0f, tween(1000, easing = FastOutSlowInEasing), label = "dpLA")
    val layerBAlpha by animateFloatAsState(
        if (state.activeLayer == 1) 1f else 0f, tween(1000, easing = FastOutSlowInEasing), label = "dpLB")
    val veilAlpha by animateFloatAsState(
        if (state.veilActive) 0.6f else 0f,
        tween(if (state.veilActive) 150 else 300, easing = FastOutSlowInEasing), label = "dpVeil")

    val density = LocalDensity.current
    val deepBlurPx = remember(density) { with(density) { DUAL_PARALLAX_DEEP_BLUR_DP.dp.toPx() } }
    val nearBlurPx = remember(density) { with(density) { DUAL_PARALLAX_NEAR_BLUR_DP.dp.toPx() } }
    val configuration = LocalConfiguration.current
    val halfWidthPx = remember(configuration, density) {
        with(density) { configuration.screenWidthDp.dp.toPx().toInt() / 2 }
    }
    val halfHeightPx = remember(configuration, density) {
        with(density) { configuration.screenHeightDp.dp.toPx().toInt() / 2 }
    }
    // Context hoisted once for this composable scope.
    val context = LocalContext.current

    // Each URI is captured into an immutable local at composable scope; the near-layer callbacks send that
    // captured URI, so a stale callback after recompose is dropped by the collector's generation-bracket guard.
    val layerAModel = state.layerAUri
    val layerBModel = state.layerBUri
    val deepARequest = remember(layerAModel, deepBlurPx, halfWidthPx, halfHeightPx) {
        layerAModel?.let {
            ambientBlurRequest(context, it, deepBlurPx, null, DUAL_PARALLAX_DEEP_STACK_FRACTION, halfWidthPx, halfHeightPx)
        }
    }
    val deepBRequest = remember(layerBModel, deepBlurPx, halfWidthPx, halfHeightPx) {
        layerBModel?.let {
            ambientBlurRequest(context, it, deepBlurPx, null, DUAL_PARALLAX_DEEP_STACK_FRACTION, halfWidthPx, halfHeightPx)
        }
    }
    val nearARequest = remember(layerAModel, nearBlurPx, halfWidthPx, halfHeightPx) {
        layerAModel?.let {
            ambientBlurRequest(context, it, nearBlurPx, null, DUAL_PARALLAX_NEAR_STACK_FRACTION, halfWidthPx, halfHeightPx)
        }
    }
    val nearBRequest = remember(layerBModel, nearBlurPx, halfWidthPx, halfHeightPx) {
        layerBModel?.let {
            ambientBlurRequest(context, it, nearBlurPx, null, DUAL_PARALLAX_NEAR_STACK_FRACTION, halfWidthPx, halfHeightPx)
        }
    }

    // See Modifier.ambientTopFence in AmbientBackground.kt.
    Box(modifier = Modifier.fillMaxSize().ambientTopFence()) {
        // Deep layer — heavy blur, moves opposite to foreground
        Box(
            modifier = Modifier.fillMaxSize().graphicsLayer {
                scaleX = 1.6f * motion.breath; scaleY = 1.6f * motion.breath
                translationX = size.width * -motion.panX * 0.7f
                translationY = size.height * -motion.panY * 0.7f + size.height * 0.12f * bottomExtension
            },
        ) {
            Box(modifier = Modifier.fillMaxSize().background(palette.dominant))
            // Deep-layer callbacks remain empty stubs — see the TransitionEvent KDoc. Only the near layers send events.
            PreBlurredLayer(deepARequest, layerAAlpha, DUAL_PARALLAX_DEEP_ALPHA)
            PreBlurredLayer(deepBRequest, layerBAlpha, DUAL_PARALLAX_DEEP_ALPHA)
        }

        // Near layer — lighter blur, follows Lissajous
        Box(
            modifier = Modifier.fillMaxSize().graphicsLayer {
                scaleX = DUAL_PARALLAX_NEAR_SCALE * motion.breath; scaleY = DUAL_PARALLAX_NEAR_SCALE * motion.breath
                translationX = size.width * motion.panX
                translationY = size.height * motion.panY + size.height * 0.10f * bottomExtension
            },
        ) {
            // V11: the near layers' callbacks send events to the channel rather than writing state; the success event,
            // and so the crossfade, waits for the near layer's blurred bitmap.
            PreBlurredLayer(
                nearARequest, layerAAlpha, DUAL_PARALLAX_NEAR_ALPHA,
                onSuccess = { layerAModel?.let { events.trySend(TransitionEvent.NearLayerSuccess(0, it)) } },
                onError = { layerAModel?.let { events.trySend(TransitionEvent.NearLayerError(0, it)) } },
            )
            PreBlurredLayer(
                nearBRequest, layerBAlpha, DUAL_PARALLAX_NEAR_ALPHA,
                onSuccess = { layerBModel?.let { events.trySend(TransitionEvent.NearLayerSuccess(1, it)) } },
                onError = { layerBModel?.let { events.trySend(TransitionEvent.NearLayerError(1, it)) } },
            )
        }

        // API <31 scrim — reduced from 0.55f to 0.30f now that real blur is present;
        // visual-weight trim, not blur compensation.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            Box(modifier = Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.30f)))
        }
        if (veilAlpha > 0f) {
            Box(modifier = Modifier.fillMaxSize().background(Color.Black.copy(alpha = veilAlpha)))
        }
    }
}


/**
 * No live blur, and the orbit angle is read in each channel's `graphicsLayer` lambda (the layer phase), so the
 * ambient does not recompose every frame. Each channel image is pre-blurred at decode with its own channel matrix
 * applied before the blur (as the layer's colour filter was), one request per channel (the cache key carries the matrix).
 */
@Composable
internal fun PrismaticAmbient(
    artworkUri: String?,
    trackArtist: String,
    palette: AmbientPalette,
    bottomExtension: Float = 0f,
) {
    // Overscan-containment parity (see BlurAmbient). Also feeds the bottom-fade gradient below.
    val bottomExtension = bottomExtension.coerceIn(0f, 1f)
    val motion = rememberLissajousMotion().amplified(PRISMATIC_MOTION_GAIN)
    val state = rememberCoilLayerState()
    // V11: channel for near-layer events only.
    val events = remember { Channel<TransitionEvent>(Channel.UNLIMITED) }
    // Explicit close on composable disposal.
    DisposableEffect(events) {
        onDispose { events.close() }
    }
    manageCoilTransition(artworkUri, state, events)

    val layerAAlpha by animateFloatAsState(
        if (state.activeLayer == 0) 1f else 0f, tween(1000, easing = FastOutSlowInEasing), label = "prLA")
    val layerBAlpha by animateFloatAsState(
        if (state.activeLayer == 1) 1f else 0f, tween(1000, easing = FastOutSlowInEasing), label = "prLB")
    val veilAlpha by animateFloatAsState(
        if (state.veilActive) 0.6f else 0f,
        tween(if (state.veilActive) 150 else 300, easing = FastOutSlowInEasing), label = "prVeil")

    val density = LocalDensity.current
    val blurRadiusPx = remember(density) { with(density) { PRISMATIC_BLUR_DP.dp.toPx() } }
    val configuration = LocalConfiguration.current
    val halfWidthPx = remember(configuration, density) {
        with(density) { configuration.screenWidthDp.dp.toPx().toInt() / 2 }
    }
    val halfHeightPx = remember(configuration, density) {
        with(density) { configuration.screenHeightDp.dp.toPx().toInt() / 2 }
    }
    // Context hoisted once for this composable scope.
    val context = LocalContext.current

    // Chromatic orbit: red and blue circle the green copy on opposite sides. The State is held, NOT read here: each
    // channel's graphicsLayer lambda reads it.
    val infinite = rememberInfiniteTransition(label = "prismatic")
    val chromaAngle = infinite.animateFloat(
        initialValue = 0f, targetValue = (2.0 * Math.PI).toFloat(),
        animationSpec = infiniteRepeatable(tween(PRISMATIC_CHROMA_ORBIT_MS, easing = LinearEasing), RepeatMode.Restart),
        label = "chromaAngle",
    )
    // registry.L3 / registry.H4-rm — Prismatic owns a SECOND continuous auto-motion source
    // (the chromatic drift) independent of rememberLissajousMotion(). Freeze it to its neutral
    // (0 = channels aligned, no drift) under reduce-motion so Prismatic yields a fully static
    // field, mirroring the Lissajous rest treatment. rememberReduceMotion() is evaluated on
    // every pass (in the branch condition), Rules-of-Hooks safe.
    val split = if (rememberReduceMotion()) 0f else PRISMATIC_CHROMA_SPLIT

    // Red at +orbit, green at rest, blue at -orbit.
    val channels = remember {
        listOf(
            PrismaticChannel(prismaticChannelMatrix(0, 1f), 1f),
            PrismaticChannel(prismaticChannelMatrix(1, 1f / 2f), 0f),
            PrismaticChannel(prismaticChannelMatrix(2, 1f / 3f), -1f),
        )
    }
    // The decode request of [channel] for [uri]; the visible channels and the pending loaders build it identically, so
    // the pending load warms the bitmap the channel then shows (no blank-on-swap).
    fun channelRequest(uri: String, channel: PrismaticChannel): ImageRequest =
        ambientBlurRequest(context, uri, blurRadiusPx, channel.matrix, PRISMATIC_BLUR_FRACTION, halfWidthPx, halfHeightPx)
    // API < 31 blurs one shared image and filters it at draw time, so the pending load needs only one request.
    val preBlurredColour = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

    // See Modifier.ambientTopFence in AmbientBackground.kt.
    Box(modifier = Modifier.fillMaxSize().ambientTopFence()) {
        // Dominant background fades to transparent at the bottom edge when collapsed
        // so no hard palette border appears against the nav area below.
        Box(
            modifier = Modifier.fillMaxSize().background(
                if (bottomExtension < 0.01f) {
                    androidx.compose.ui.graphics.SolidColor(palette.dominant)
                } else {
                    Brush.verticalGradient(
                        0.0f to palette.dominant,
                        0.75f to palette.dominant,
                        1.0f to palette.dominant.copy(alpha = lerp(1f, 0f, bottomExtension)),
                    )
                }
            )
        )

        val currentUri = if (state.activeLayer == 0) state.layerAUri else state.layerBUri
        val currentAlpha = if (state.activeLayer == 0) layerAAlpha else layerBAlpha
        for (channel in channels) {
            Box(
                modifier = Modifier.fillMaxSize().graphicsLayer {
                    scaleX = PRISMATIC_SCALE * motion.breath; scaleY = PRISMATIC_SCALE * motion.breath
                    val shortSide = kotlin.math.min(size.width, size.height)
                    val angle = chromaAngle.value
                    val chromaX = if (split == 0f) 0f else split * kotlin.math.cos(angle)
                    val chromaY = if (split == 0f) 0f else split * kotlin.math.sin(angle)
                    translationX = size.width * motion.panX + shortSide * chromaX * channel.sign
                    translationY = size.height * motion.panY + size.height * 0.12f * bottomExtension +
                        shortSide * chromaY * channel.sign
                },
            ) {
                // Chromatic channels are display-only (the pending loader below owns the success/error signals).
                // The request is keyed to currentUri.
                val currentRequest = remember(currentUri, blurRadiusPx, halfWidthPx, halfHeightPx) {
                    currentUri?.let { channelRequest(it, channel) }
                }
                if (currentRequest != null) {
                    PreBlurredLayer(
                        currentRequest, currentAlpha, 1f,
                        colorFilter = if (preBlurredColour) null else channel.filter,
                    )
                }
            }
        }

        // Pending layer: invisible loader that drives crossfade via near-layer events (V11).
        // Near-layer signal source for Prismatic — the three channel Boxes above are display-only.
        //
        // Both state.pendingLayer and the URI at that slot are captured into
        // immutable composable-scope locals BEFORE the AsyncImage is constructed. Lambdas
        // capture these locals by value at construction time — a stale callback fired after
        // recompose sends the OLD captured (pendingLayerSnapshot, pendingUriSnapshot) pair,
        // which the collector's URI guard correctly rejects. Reading state.pendingLayer or
        // state.layerXUri inside the lambda body would re-introduce the read-at-fire-time bug.
        val pendingLayerSnapshot = state.pendingLayer
        val pendingUri = when (pendingLayerSnapshot) {
            0 -> state.layerAUri
            1 -> state.layerBUri
            else -> null
        }
        val pendingUriSnapshot = pendingUri ?: ""
        // The loaders load the channels' own requests, so the success event, and the flip it triggers, wait for every
        // bitmap the channels will show. remember is unconditional (Rules of Hooks), above the visibility guard.
        val pendingRequests = remember(pendingUri, blurRadiusPx, halfWidthPx, halfHeightPx) {
            pendingUri?.let { uri ->
                (if (preBlurredColour) channels else channels.take(1)).map { channelRequest(uri, it) }
            }.orEmpty()
        }
        // Counted on the main thread, where Coil delivers its callbacks.
        val pendingLoaded = remember(pendingRequests, pendingLayerSnapshot) { intArrayOf(0) }
        if (pendingUri != null && pendingLayerSnapshot != state.activeLayer) {
            // onSuccess/onError capture pendingUriSnapshot (raw URI string) — NOT the request handle — so the
            // generation-bracket URI guard in the channel reducer works correctly. A repeated error is dropped by it.
            for (request in pendingRequests) {
                AsyncImage(
                    model = request, contentDescription = null, contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize().graphicsLayer { alpha = 0f },
                    onSuccess = {
                        pendingLoaded[0]++
                        if (pendingLayerSnapshot >= 0 && pendingLoaded[0] == pendingRequests.size) {
                            events.trySend(TransitionEvent.NearLayerSuccess(pendingLayerSnapshot, pendingUriSnapshot))
                        }
                    },
                    onError = {
                        if (pendingLayerSnapshot >= 0) {
                            events.trySend(TransitionEvent.NearLayerError(pendingLayerSnapshot, pendingUriSnapshot))
                        }
                    },
                )
            }
        }

        // API <31 scrim — reduced from 0.55f to 0.30f now that real blur is present;
        // visual-weight trim, not blur compensation.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            Box(modifier = Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.30f)))
        }
        if (veilAlpha > 0f) {
            Box(modifier = Modifier.fillMaxSize().background(Color.Black.copy(alpha = veilAlpha)))
        }
    }
}
