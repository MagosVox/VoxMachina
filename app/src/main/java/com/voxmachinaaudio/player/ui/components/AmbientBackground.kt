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
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.util.lerp
import androidx.palette.graphics.Palette
import coil3.SingletonImageLoader
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.size.Size
import coil3.toBitmap
import android.os.Build
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.zip.CRC32

/**
 * Ambient art style enum. Persisted in DataStore (name-based via [AmbientStyle.valueOf];
 * ordinal-stability is non-load-bearing but new entries should tail-append as defensive hygiene).
 *
 * Image-based styles (Coil-backed) — BLUR, DUAL_PARALLAX, PRISMATIC — use a Coil
 * two-layer crossfade against the current artwork.
 * Video-based / CINEMATIC styles (MediaPlayer-backed) — SINGULARITY, GLASS_VIGIL, VESPER_SMOKE,
 * NOOSPHERICA, AETHERIC_MOTES, LIGHTFALL — wrap a `TextureView` carrying a hardware-decoded looped H.264/HEVC asset, optionally
 * layered beneath a per-style overlay (Glass Vigil's top-crush graduated vignette; Vesper Smoke's,
 * Noospherica's, Aetheric Motes' and Lightfall's palette tint and breathing light).
 * NowPlayingScreen's central album art renders above the video substrate; no
 * Coil crossfade drives the substrate. Future video entries (Quasar, Pillars per RAF)
 * share the MediaPlayer-backed pattern.
 * Procedural styles use animated palette colors extracted from artwork.
 * MATERIAL styles use AGSL `RuntimeShader` for per-pixel BRDF GPU rendering
 * (distinct from the CINEMATIC video-baked register: both produce
 * 3D-looking output but via different mechanisms).
 *
 * @property label Human-facing label shown in the picker.
 * @property minSdk Minimum Android SDK at which this style is renderable. Picker entries
 *   whose [minSdk] exceeds the device API render as disabled (M3 DropdownMenuItem
 *   `enabled=false`) with a tap-detection overlay surfacing an archeotech RichTooltip.
 *   Default 29 (project minSdk) — no behavioral change for non-3D entries.
 *   AGSL-rendered MATERIAL entries (AURAMITE_SHIMMER, LANTERN_OBSIDIAN, ETCHED_COGITATOR,
 *   STAINED_GLASS, TARNISHED_BRONZE) require `minSdk = 33`
 *   — picker greys out on sub-Tiramisu devices and the sealed entry has no
 *   legacy render path. The video-baked CINEMATIC entries (SINGULARITY, GLASS_VIGIL, VESPER_SMOKE, NOOSPHERICA,
 *   AETHERIC_MOTES, LIGHTFALL) keep
 *   `minSdk = 29`: the framed motion is
 *   pre-rendered into the video source, so there is no AGSL render path to gate and no
 *   archeotech-grey on any device.
 */
enum class AmbientStyle(val label: String, val minSdk: Int = 29) {
    BLUR("Blur"),
    DUAL_PARALLAX("Dual Parallax"),
    PRISMATIC("Prismatic"),
    CHROMATIC_DRIFT("Chromatic Drift"),
    BOKEH("Bokeh Orbs"),
    FORGE_HEARTH("Forge Hearth"),
    TOPOGRAPHIC("Topographic"),
    AURORA("Aurora"),
    STAINED_GLASS("Stained Glass", minSdk = 33),
    NOISE_WASH("Noise Wash"),
    MINIMAL("Minimal"),
    // User-visible label is "Aureate Shimmer" ("Aureate", Latin aureus = golden, is dictionary English). The enum
    // constant intentionally keeps the AURAMITE_SHIMMER name because PlaybackViewModel
    // persists AmbientStyle by enum-name into DataStore — renaming the constant would
    // silently wipe saved selections. Asset paths, color tokens, and the
    // AmbientStyleAuramiteShimmer.kt file are internal; only this label is user-facing.
    AURAMITE_SHIMMER("Aureate Shimmer", minSdk = 33),
    LANTERN_OBSIDIAN("Lantern Obsidian", minSdk = 33),
    ETCHED_COGITATOR("Etched Cogitator", minSdk = 33),
    TARNISHED_BRONZE("Tarnished Bronze", minSdk = 33),
    // First MediaPlayer-backed video register; landscape Pixabay 4K Kerr clip + Lissajous
    // Drift Matrix on TextureView + static screen-anchored album-art overlay. minSdk left at
    // project default (29): MediaPlayer + TextureView are core-API since pre-21. Appended at
    // the end: new entries tail-append, never reuse an ordinal.
    SINGULARITY("Singularity"),
    // Rainy-window ambient: second MediaPlayer-backed CINEMATIC entry. 3840x2160 (4K) HEVC
    // rain-on-glass loop (Pexels Free License, contributor Phil Desforges; seamlessly looped +
    // audio stripped upstream in DaVinci Resolve) + X-only single-sine drift + top-crush-
    // only graduated vignette (no plinth: the 4K master renders the bottom band crisp enough to show).
    // minSdk left at project default (29): MediaPlayer + TextureView + Compose
    // Brush.verticalGradient are all pre-API-33. Appended at end.
    GLASS_VIGIL("Glass Vigil"),
    // Third MediaPlayer-backed CINEMATIC entry: a 3840x2160 HEVC smoke clip on Glass Vigil's
    // video layer and player discipline, with its own horizontal pan, tinted by the album's
    // accent and dominant palette colours and lit by a slowly breathing light, both drawn as
    // multiply draws. minSdk left at project default (29).
    // Appended at end.
    VESPER_SMOKE("Vesper Smoke"),
    // Fourth MediaPlayer-backed CINEMATIC entry: a 3840x2160 HEVC film of thin lines and
    // nodes, drawn by VesperSmokeAmbient with its own film and log tag (same tint, light,
    // breath and pan). minSdk left at project default (29).
    // Appended at end.
    NOOSPHERICA("Noospherica"),
    // Fifth MediaPlayer-backed CINEMATIC entry: a 3840x2160 HEVC film of drifting dust,
    // drawn by VesperSmokeAmbient with its own film and log tag (same tint, light,
    // breath and pan). minSdk left at project default (29).
    // Appended at end.
    AETHERIC_MOTES("Aetheric Motes"),
    // Sixth MediaPlayer-backed CINEMATIC entry: a 3840x2160 HEVC film of light streaks,
    // drawn by VesperSmokeAmbient with its own film and log tag (same tint, light,
    // breath and pan). minSdk left at project default (29).
    // Appended at end.
    LIGHTFALL("Lightfall"),
}

/**
 * Animated palette extracted from album artwork. Three color targets that
 * smoothly crossfade on track change via [animateColorAsState].
 *
 * Falls back to CRC32-seeded warm hues when no artwork is available.
 */
data class AmbientPalette(
    val dominant: Color,
    val muted: Color,
    val accent: Color,
) {
    companion object {
        /** CRC32-seeded warm fallback palette. Artist-keyed so all tracks
         *  by the same artist share the same ambient mood. */
        fun fallback(artist: String): AmbientPalette {
            val seed = if (artist.isEmpty()) 30L
            else CRC32().apply { update(artist.toByteArray()) }.value
            val hue = 15f + (seed % 30).toFloat()
            return AmbientPalette(
                dominant = Color.hsl(hue, 0.55f, 0.40f),
                muted = Color.hsl(hue, 0.35f, 0.30f),
                accent = Color.hsl(hue, 0.65f, 0.50f),
            )
        }
    }
}

/**
 * Extracts an animated [AmbientPalette] from artwork. Loads a 64x64 bitmap
 * via Coil, runs Palette API, then animates color targets on change.
 */
@Composable
fun rememberAmbientPalette(artworkUri: String?, fallbackArtist: String): AmbientPalette {
    val context = LocalContext.current
    // Route palette loads through SingletonImageLoader so the
    // SSRF-gated OkHttp call factory (VoxMachinaApplication.newImageLoader) is applied to art URIs.
    // allowHardware = false is set per-request (ImageRequest.Builder) for palette extraction.
    var rawPalette by remember { mutableStateOf(AmbientPalette.fallback(fallbackArtist)) }

    LaunchedEffect(artworkUri, fallbackArtist) {
        if (artworkUri == null) {
            rawPalette = AmbientPalette.fallback(fallbackArtist)
            return@LaunchedEffect
        }
        val newPalette = withContext(Dispatchers.IO) {
            try {
                val loader = SingletonImageLoader.get(context)
                val request = ImageRequest.Builder(context)
                    .data(artworkUri)
                    .size(Size(64, 64))
                    .allowHardware(false)   // palette extraction requires software bitmap
                    .build()
                val result = loader.execute(request)
                loadAmbientPaletteFromBitmap(
                    (result as? SuccessResult)?.image?.toBitmap(),
                    fallbackArtist,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                AmbientPalette.fallback(fallbackArtist)
            }
        }
        rawPalette = newPalette   // on main dispatcher — LaunchedEffect's scope dispatcher
    }

    val animDominant by animateColorAsState(rawPalette.dominant, tween(1000, easing = FastOutSlowInEasing), label = "palDom")
    val animMuted by animateColorAsState(rawPalette.muted, tween(1000, easing = FastOutSlowInEasing), label = "palMut")
    val animAccent by animateColorAsState(rawPalette.accent, tween(1000, easing = FastOutSlowInEasing), label = "palAcc")

    return AmbientPalette(animDominant, animMuted, animAccent)
}

/**
 * Converts a nullable [Bitmap] to an [AmbientPalette], handling the HARDWARE→ARGB_8888
 * copy requirement for Palette API. Returns [AmbientPalette.fallback] when bitmap is null.
 *
 * V14: only the owned ARGB_8888 copy is recycled; Coil-owned cache bitmaps are never
 * recycled (would corrupt shared cache state).
 *
 * Internal for unit-test access to the bitmap-to-palette conversion path.
 */
internal fun loadAmbientPaletteFromBitmap(bitmap: Bitmap?, fallbackArtist: String): AmbientPalette {
    val p = paletteFromBitmap(bitmap) ?: return AmbientPalette.fallback(fallbackArtist)
    return AmbientPalette(
        dominant = Color(p.getDominantColor(0xFF3D2B1F.toInt())),
        muted = Color(p.getMutedColor(0xFF2B1F0F.toInt())),
        accent = Color(p.getVibrantColor(0xFFD4A544.toInt())),
    )
}

/**
 * Shared helper: both the legacy 3-color
 * [loadAmbientPaletteFromBitmap] and the new N-color [expandedSwatches] path can call
 * through this helper if/when they want a pre-built [Palette]. v1's [expandedSwatches]
 * builds the Palette inline because it operates on `swatches` directly and needs
 * Color-typed output, but the seam exists for future consolidation.
 *
 * HARDWARE-bitmap copy discipline is preserved exactly (only owned
 * ARGB_8888 copy is recycled; Coil-owned cache bitmaps are never recycled).
 */
internal fun paletteFromBitmap(bitmap: Bitmap?): Palette? {
    if (bitmap == null) return null
    val (paletteBitmap, isOwned) = if (bitmap.config == Bitmap.Config.HARDWARE) {
        bitmap.copy(Bitmap.Config.ARGB_8888, /* mutable = */ false) to true
    } else {
        bitmap to false  // Coil-owned bitmap — do not recycle
    }
    val p = Palette.from(paletteBitmap).generate()
    if (isOwned) paletteBitmap.recycle()
    return p
}

/**
 * How far below its own box the ambient background may paint, as a multiple of the box's height: the bottom edge of
 * [ambientTopFence]'s clip. The LUMINOUS lit background (the veil and the lit layer) reaches exactly as far, so no
 * ambient is ever seen undimmed past the box.
 */
internal const val AMBIENT_BOTTOM_REACH = 2f

/**
 * Asymmetric overflow guard for ambient surfaces.
 *
 * Top + sides clipped at the layout bounds so overscan / blur halos / out-of-bounds
 * draws cannot bleed into the status-bar strip above. Bottom is permitted to overflow
 * up to 2× height so the bottomExtension translation (controls-collapsed reveal zone)
 * keeps its overscan reach below the layout boundary.
 *
 * Applied to all ambient styles that either overscan via graphicsLayer (BLUR,
 * DUAL_PARALLAX, PRISMATIC) or paint past their nominal size in DrawScope
 * (AURORA, CHROMATIC_DRIFT, FORGE_HEARTH, NOISE_WASH, TOPOGRAPHIC).
 *
 * AURAMITE_SHIMMER, LANTERN_OBSIDIAN, and ETCHED_COGITATOR are deliberately NOT fenced
 * here — each self-fences at its own graphicsLayer via top-pivot geometry
 * (transformOrigin y=0 under any scaleY > 1 expands downward only — current value is
 * scaleY=1.10) AND an explicit `clip = true`. See the respective AGSL composables'
 * outer graphicsLayer blocks.
 */
internal fun Modifier.ambientTopFence(): Modifier = this.drawWithContent {
    clipRect(
        left = 0f,
        top = 0f,
        right = size.width,
        bottom = size.height * AMBIENT_BOTTOM_REACH,
    ) {
        this@drawWithContent.drawContent()
    }
}

/**
 * Alpha of the scrim's last (bottom) stop. The filmed styles (GLASS_VIGIL, VESPER_SMOKE,
 * NOOSPHERICA, AETHERIC_MOTES, LIGHTFALL, SINGULARITY) cannot draw past their frame, so it stays 1 at every
 * `bottomExtension`; every other style eases it to 0 as the controls collapse.
 */
internal fun ambientScrimFloor(style: AmbientStyle, bottomExtension: Float): Float = when (style) {
    AmbientStyle.GLASS_VIGIL,
    AmbientStyle.VESPER_SMOKE,
    AmbientStyle.NOOSPHERICA,
    AmbientStyle.AETHERIC_MOTES,
    AmbientStyle.LIGHTFALL,
    AmbientStyle.SINGULARITY -> 1f
    else -> lerp(1.00f, 0.00f, bottomExtension)
}

/**
 * Ambient background orchestrator. Routes to style-specific implementations.
 *
 * Image-based styles (BLUR, DUAL_PARALLAX, PRISMATIC) use Coil two-layer
 * crossfade with pendingLayer guard for rapid skips.
 *
 * Procedural styles use palette-extracted animated colors on Canvas.
 *
 * Gradient scrim is always applied on top — non-negotiable readability.
 *
 * @param artworkUri Album art content URI as string. Null for no-art tracks.
 * @param trackTitle Title for fallback. Computed internally (Law D1).
 * @param trackArtist Artist for CRC32 hue fallback. Computed internally (Law D1).
 * @param style The ambient art style to render.
 */
@Composable
fun AmbientBackground(
    artworkUri: String?,
    trackTitle: String,
    trackArtist: String,
    style: AmbientStyle = AmbientStyle.BLUR,
    modifier: Modifier = Modifier,
    bottomExtension: Float = 0f,
    // False while the LUMINOUS lit background is composed, which draws this scrim itself in its veil (one node).
    scrim: Boolean = true,
    // The SINGULARITY entry hosts its Lissajous Drift Matrix time anchor `t` on the ViewModel
    // (survives config change + track change; resets only on style-change-TOWARD-SINGULARITY).
    // When null (default), the SINGULARITY composable falls back to a local zero flow + no-op
    // tick — drift is then effectively static. Real wiring lives at the NowPlaying
    // call site, which passes the PlaybackViewModel's `singularityTimeMsFlow`.
    singularityTimeFlow: kotlinx.coroutines.flow.StateFlow<Long>? = null,
    onSingularityTick: (Long) -> Unit = {},
    // Paired with singularityTimeFlow. Same null-default contract — previews/tests
    // without a VM skip the transit entirely.
    singularityTransitFlow: kotlinx.coroutines.flow.StateFlow<SingularityTransitState>? = null,
    onSingularityTransitRoll: (SingularityTransitState) -> Unit = {},
) {
    val palette = rememberAmbientPalette(artworkUri, trackArtist)

    Box(modifier = modifier.fillMaxSize()) {
        // V8: AnimatedContent gates the outgoing subtree's compositional lifetime to the exit
        // transition duration — RenderThread drains before dispose. Crossfade tears down the
        // outgoing subtree's RenderEffects/graphicsLayer offscreens at an internal dispose point
        // that may race with in-flight vkBeginCommandBuffer on Adreno Vulkan.
        // .using(null) suppresses the default SizeTransform spring; all ambient styles are
        // fillMaxSize so size never varies, but suppressing it explicitly is doctrinal.
        // Fade curve mirrors Crossfade exactly: simultaneous 600ms tweens with FastOutSlowInEasing.
        AnimatedContent(
            targetState = style,
            transitionSpec = {
                (fadeIn(tween(600, easing = FastOutSlowInEasing))
                    togetherWith fadeOut(tween(600, easing = FastOutSlowInEasing)))
                    .using(null)
            },
            label = "ambientStyle",
        ) { currentStyle ->
            Box(modifier = Modifier.fillMaxSize()) {
                when (currentStyle) {
                    AmbientStyle.BLUR -> BlurAmbient(artworkUri, trackArtist, palette, bottomExtension)
                    AmbientStyle.DUAL_PARALLAX -> DualParallaxAmbient(artworkUri, trackArtist, palette, bottomExtension)
                    AmbientStyle.PRISMATIC -> PrismaticAmbient(artworkUri, trackArtist, palette, bottomExtension)
                    AmbientStyle.CHROMATIC_DRIFT -> ChromaticDriftAmbient(palette, bottomExtension)
                    AmbientStyle.BOKEH -> BokehAmbient(palette, bottomExtension)
                    AmbientStyle.FORGE_HEARTH -> ForgeHearthAmbient(palette, bottomExtension)
                    AmbientStyle.TOPOGRAPHIC -> TopographicAmbient(palette, bottomExtension)
                    AmbientStyle.AURORA -> AuroraAmbient(palette, bottomExtension)
                    AmbientStyle.STAINED_GLASS -> {
                        // STAINED_GLASS requires API 33+
                        // (AGSL RuntimeShader; no legacy render path). Strict no-op on sub-Tiramisu
                        // — the picker greys this entry so the user cannot tap-
                        // activate it; this guard catches the same-frame race where persisted state
                        // from a higher-API device reaches this dispatch before the NowPlayingScreen
                        // LaunchedEffect write-through reconciles it to BLUR. No fallback render —
                        // the gradient scrim above plus the screen behind suffice for the race frame.
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            val stainedPalette = rememberStainedGlassPalette(artworkUri, trackArtist)
                            StainedGlassAmbient(stainedPalette, bottomExtension)
                        }
                    }
                    AmbientStyle.NOISE_WASH -> NoiseWashAmbient(palette, bottomExtension)
                    AmbientStyle.MINIMAL -> MinimalAmbient(palette)
                    AmbientStyle.AURAMITE_SHIMMER ->
                        // AURAMITE_SHIMMER requires API 33+
                        // (AGSL RuntimeShader; no legacy render path). Strict no-op on sub-Tiramisu
                        // — picker grey-out prevents tap-activation; this guard catches the race
                        // window for restored persisted state.
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            AuramiteShimmerAmbient(palette, bottomExtension)
                        }
                    AmbientStyle.LANTERN_OBSIDIAN ->
                        // LANTERN_OBSIDIAN requires API 33+
                        // (AGSL RuntimeShader; no legacy render path). Strict no-op on sub-Tiramisu
                        // — picker grey-out prevents tap-activation; this guard catches the race
                        // window for restored persisted state.
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            LanternObsidianAmbient(palette, bottomExtension)
                        }
                    AmbientStyle.ETCHED_COGITATOR ->
                        // ETCHED_COGITATOR requires API 33+
                        // (AGSL RuntimeShader; no legacy render path). Strict no-op on sub-Tiramisu
                        // — picker grey-out prevents tap-activation; this guard catches the race
                        // window for restored persisted state.
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            EtchedCogitatorAmbient(palette, bottomExtension = bottomExtension)
                        }
                    AmbientStyle.TARNISHED_BRONZE ->
                        // TARNISHED_BRONZE requires API 33+
                        // (AGSL RuntimeShader; no legacy render path). Strict no-op on sub-Tiramisu
                        // — picker grey-out prevents tap-activation; this guard catches the race
                        // window for restored persisted state.
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            TarnishedBronzeAmbient(palette, bottomExtension)
                        }
                    AmbientStyle.GLASS_VIGIL -> {
                        // Second CINEMATIC ambient. Drift `t` is locally `remember`-d
                        // inside the composable — NOT ViewModel-hoisted (unlike the Singularity entry).
                        // No transit / overlay state to thread through. Composable carries a top-crush-
                        // only vignette. The rain video fills its frame via fillMaxSize and cannot
                        // draw past it; the scrim's last stop stays black (ambientScrimFloor), so the
                        // film dissolves at the bottom edge — same as the other filmed styles.
                        GlassVigilAmbient()
                    }
                    AmbientStyle.VESPER_SMOKE -> {
                        // Third CINEMATIC ambient: Glass Vigil's video layer on the smoke film,
                        // tinted by the album palette (which already crossfades on track change).
                        VesperSmokeAmbient(palette)
                    }
                    AmbientStyle.NOOSPHERICA -> {
                        // Fourth CINEMATIC ambient: Vesper Smoke's drawing (tint, light, breath,
                        // pan) on the lines-and-nodes film, with its own log tag.
                        VesperSmokeAmbient(
                            palette,
                            assetPath = NOOSPHERICA_ASSET_PATH,
                            logTag = NOOSPHERICA_LOG_TAG,
                        )
                    }
                    AmbientStyle.AETHERIC_MOTES -> {
                        // Fifth CINEMATIC ambient: Vesper Smoke's drawing (tint, light, breath,
                        // pan) on the drifting-dust film, with its own log tag.
                        VesperSmokeAmbient(
                            palette,
                            assetPath = AETHERIC_MOTES_ASSET_PATH,
                            logTag = AETHERIC_MOTES_LOG_TAG,
                        )
                    }
                    AmbientStyle.LIGHTFALL -> {
                        // Sixth CINEMATIC ambient: Vesper Smoke's drawing (tint, light, breath,
                        // pan) on the light-streak film, with its own log tag.
                        VesperSmokeAmbient(
                            palette,
                            assetPath = LIGHTFALL_ASSET_PATH,
                            logTag = LIGHTFALL_LOG_TAG,
                        )
                    }
                    AmbientStyle.SINGULARITY -> {
                        // Video-backed ambient — drifting Kerr black hole video, no overlay.
                        // ViewModel-hosted time flow is the drift anchor; default-null
                        // path (e.g. previews, tests without a VM) supplies a zero
                        // StateFlow so drift becomes a stable identity transform.
                        val flow = singularityTimeFlow
                            ?: remember { kotlinx.coroutines.flow.MutableStateFlow(0L) }
                        SingularityAmbient(
                            singularityTimeFlow = flow,
                            onSingularityTick = onSingularityTick,
                            transitStateFlow = singularityTransitFlow,
                            onTransitRoll = onSingularityTransitRoll,
                        )
                    }
                }
            }
        }

        // Gradient scrim. Readability in dark cabin — non-negotiable in normal mode.
        // When bottomExtension > 0 (controls collapsed), the bottom stops ease toward
        // transparent so the ambient fills the newly-exposed zone
        // (doctrine: Geometric Canon Amendment VII, the vacated-zone host — the verse band and the filmed styles' black last stop are the named exceptions).
        // The filmed styles cannot draw past their frame, so their last stop stays black at every
        // bottomExtension and the film dissolves into the tab row's slot; the other styles ease
        // that stop to transparent as above (see ambientScrimFloor).
        val scrimMid   = lerp(0.55f, 0.20f, bottomExtension)
        val scrimLow   = lerp(0.88f, 0.10f, bottomExtension)
        val scrimFloor = ambientScrimFloor(style, bottomExtension)
        if (scrim) Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        colorStops = arrayOf(
                            0.0f  to Color.Transparent,
                            0.3f  to Color.Transparent,
                            0.6f  to MatteBlack.copy(alpha = scrimMid),
                            0.82f to MatteBlack.copy(alpha = scrimLow),
                            1.0f  to MatteBlack.copy(alpha = scrimFloor),
                        ),
                    ),
                ),
        )
    }
}
