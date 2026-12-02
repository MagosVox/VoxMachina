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

package com.voxmachinaaudio.player.widget

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.util.Log
import android.view.View
import android.widget.RemoteViews
import com.voxmachinaaudio.player.MainActivity
import com.voxmachinaaudio.player.R
import com.voxmachinaaudio.player.audio.diagnostics.RenderFidelity
import com.voxmachinaaudio.player.engine.queue.RepeatMode
import com.voxmachinaaudio.player.engine.queue.ShuffleMode
import com.voxmachinaaudio.player.common.MODULATED_DSD_DISPLAY_NAME

/**
 * Size-aware RemoteViews builder.
 *
 * Produces per-bucket RemoteViews from SharedPreferences("vox_widget"):
 *   - STRIP (4×1): transport-only over blurred art, SizeF(100f, 56f)
 *   - SLAB  (4×2): metadata top + transport bottom, SizeF(100f, 130f) [default / pre-31]
 *   - TALL  (≥220dp): slab with more breathing room, SizeF(100f, 220f)
 *
 * Width=100 is the low floor fixing the Nova/S24 sub-minWidth disqualification; height drives
 * bucket selection. See [WidgetSizeBucket] for the full rationale.
 *
 * API 31+: [buildSizeMap] returns a [Map]<[android.util.SizeF],[RemoteViews]> for the
 * [RemoteViews(Map)] constructor — the launcher picks the variant that fits its allocation.
 * Pre-31: [build] returns a single [RemoteViews] for the bucket selected by the caller
 * (via [WidgetSizeBucket.selectFromOptions] or the SLAB fallback).
 *
 * Single prefs read per [build] call — all three bucket renderers share the same prefs
 * snapshot. State read is NOT forked per bucket.
 *
 * Action delivery routes through [WidgetActionReceiver] for FGS-safe dispatch.
 * Blurred background bitmap is read from the pre-baked bg cache file (written by
 * [LesserWitnessController.persistAlbumArt] via [WidgetBlurHelper]).
 */
internal object LesserWitnessRemoteViewsBuilder {

    private const val TAG = "LesserWitnessBuilder"

    /** SharedPreferences name for widget state. Single source of truth. */
    const val PREF_NAME = "vox_widget"

    // ---- Pref keys — canonical home for all widget pref string literals ----
    const val PREF_KEY_HAS_BOOKMARK = "vox.widget.has_bookmark"
    const val PREF_KEY_CURRENT_APHORISM = "vox.widget.current_aphorism"
    const val PREF_KEY_FLICKER_VISIBLE = "vox.widget.flicker_visible"
    const val PREF_KEY_SESSION_ACTIVE = "vox.widget.session_active"
    const val PREF_KEY_TITLE = "vox.widget.title"
    const val PREF_KEY_ARTIST = "vox.widget.artist"
    const val PREF_KEY_ALBUM_ART_PATH = "vox.widget.album_art_path"
    /**
     * Per-bucket blurred background art paths (Defect-2 fix — each bucket has its own
     * aspect-cropped bitmap so fitXY display lands baked rounded corners on widget edges).
     * STRIP 270×56, SLAB 270×130, TALL 270×220.
     */
    const val PREF_KEY_BG_ART_PATH_STRIP = "vox.widget.bg_art_path_strip"
    const val PREF_KEY_BG_ART_PATH_SLAB  = "vox.widget.bg_art_path_slab"
    const val PREF_KEY_BG_ART_PATH_TALL  = "vox.widget.bg_art_path_tall"
    const val PREF_KEY_FIDELITY_ORDINAL = "vox.widget.fidelity_ordinal"
    const val PREF_KEY_SHUFFLE_ORDINAL = "vox.widget.shuffle_ordinal"
    const val PREF_KEY_REPEAT_ORDINAL = "vox.widget.repeat_ordinal"
    const val PREF_KEY_IS_PAUSED = "vox.widget.is_paused"
    /**
     * True when the current pipeline is heretical (AudioTrack/BT).
     * When true, the badge renders "HERETICAL" in [COLOR_BADGE_HERETICAL] regardless of
     * [PREF_KEY_FIDELITY_ORDINAL] — heretical has no [RenderFidelity] enum entry.
     */
    const val PREF_KEY_IS_HERETICAL = "vox.widget.is_heretical"
    /**
     * Heretical route qualifier / modifier suffix stored for
     * the widget badge. Meaning differs by posture:
     * - RESIGNED: canonical hereticalRouteLabel output (ALL-CAPS chip form).
     * - GRANTED: transformation modifier word — one of "DSP", "RESAMPLE", "REPACK", or "".
     * - DENIED / RECONNECTING: not read (badge is fixed text).
     * Empty string when no qualifier is available.
     */
    const val PREF_KEY_HERETICAL_ROUTE = "vox.widget.heretical_route"
    /**
     * PENITENT posture state token. One of "RESIGNED", "GRANTED", "NATIVE", "DENIED",
     * "RECONNECTING". Empty string or absent → treat as RESIGNED. ("NATIVE" = SHARED-native tier.)
     */
    const val PREF_KEY_PENITENT_POSTURE_STATE = "vox.widget.penitent_posture_state"
    /**
     * Defensive guard: true when the NATIVE badge is lawfully "Native" (transformation
     * is rate-native: null, DspProcessing, or WidenAtDecode). False when a rate-changing or
     * depth-narrowing transformation is present — in that case the widget must NOT render "NATIVE"
     * in the badge. This is always true for reachable native sessions; the flag exists
     * only to prevent the badge lie if the structural invariant is ever violated.
     *
     * Written by [LesserWitnessController.onHereticalDiagnosticsChanged]; read by [applyBadge].
     * Defaults true (absent key = clean = "NATIVE" badge rendered) — safe for widget
     * states that never wrote this key.
     */
    const val PREF_KEY_NATIVE_IS_CLEAN = "vox.widget.native_is_clean"

    // Distinct PendingIntent request codes for activity-targeting nav intents.
    private const val RC_NAV_NOW_PLAYING = 2001
    private const val RC_NAV_LIBRARY = 2002

    // ARGB color constants.
    private const val COLOR_WARM_WHITE_ACCENT = 0xFFF2E8D8.toInt()
    private const val COLOR_DIM_WHITE = 0xFFC0C0C0.toInt()
    private const val COLOR_SOFT_WHITE = 0xFFF5F5F5.toInt()
    private const val COLOR_BADGE_BIT_PERFECT = 0xFFFFA000.toInt()
    private const val COLOR_BADGE_LOSSLESS_PROCESSING = 0xFFE8D8C0.toInt()
    private const val COLOR_BADGE_DSP_ACTIVE = 0xFF42A5F5.toInt()

    // Mirrors ui.theme.BadgeDsdModulated.
    private const val COLOR_BADGE_DSD_MODULATED = 0xFF9575CD.toInt()
    /** Heretical badge — steel-violet. */
    private const val COLOR_BADGE_HERETICAL = 0xFF8C7FBD.toInt()

    // Inactive shuffle/repeat: alpha = 0.35 + soft-white tint.
    private const val INACTIVE_ALPHA = 0.35f
    private const val ACTIVE_ALPHA = 1.0f

    /**
     * Build a size-aware [RemoteViews] for the given [bucket].
     *
     * All callers (pre-31 fallback, [LesserWitnessWidgetReceiver.onUpdate], optimistic echo)
     * use this entry point and supply the bucket from [WidgetSizeBucket].
     *
     * State is read once from [prefs] and passed to the per-bucket render function.
     * The blurred background bitmap is loaded from [PREF_KEY_BG_ART_PATH_STRIP] /
     * [PREF_KEY_BG_ART_PATH_SLAB] / [PREF_KEY_BG_ART_PATH_TALL] if present.
     *
     * @param context  Android context (for resource resolution + PendingIntents).
     * @param prefs    SharedPreferences("vox_widget").
     * @param bucket   Which size bucket to render. Defaults to [WidgetSizeBucket.Bucket.SLAB].
     */
    fun build(
        context: Context,
        prefs: SharedPreferences,
        bucket: WidgetSizeBucket.Bucket = WidgetSizeBucket.Bucket.SLAB,
    ): RemoteViews {
        val state = readState(context, prefs)
        return renderBucket(context, prefs, state, bucket)
    }

    /**
     * Build a [Map]<[android.util.SizeF],[RemoteViews]> for API 31+ size-adaptive widgets.
     *
     * The map contains all three buckets. The launcher selects the variant whose key dimensions
     * are ≤ the allocated widget size. All three share a single prefs read.
     *
     * Return type is [RemoteViews] — the [RemoteViews(Map)] constructor wraps the map.
     * Callers on API 31+ should use:
     *   ```kotlin
     *   val views = RemoteViews(buildSizeMap(context, prefs))
     *   ```
     *
     * Only callable on API 31+; guarded by the caller (LesserWitnessController.triggerFullUpdate).
     */
    fun buildSizeMap(
        context: Context,
        prefs: SharedPreferences,
    ): Map<android.util.SizeF, RemoteViews> {
        val state = readState(context, prefs)
        return mapOf(
            WidgetSizeBucket.STRIP_SIZE to renderBucket(context, prefs, state, WidgetSizeBucket.Bucket.STRIP),
            WidgetSizeBucket.SLAB_SIZE  to renderBucket(context, prefs, state, WidgetSizeBucket.Bucket.SLAB),
            WidgetSizeBucket.TALL_SIZE  to renderBucket(context, prefs, state, WidgetSizeBucket.Bucket.TALL),
        )
    }

    // ---- Internal: state snapshot ----

    /**
     * Immutable snapshot of all prefs values for a single render pass.
     *
     * Note: there is no fgBitmap field. The blurred background IS the art; there is no foreground
     * thumbnail rendered in any bucket by design (bg-only art presentation).
     * The fg album-art cache file ([PREF_KEY_ALBUM_ART_PATH]) is written by
     * [LesserWitnessController.persistAlbumArt] for the downscaled source, but the builder
     * renders only the pre-blurred bg (per-bucket [PREF_KEY_BG_ART_PATH_*]). If a fg thumbnail is
     * ever introduced, add the field then.
     *
     * Three separate bgBitmap fields — one per bucket — so each bucket receives
     * its own aspect-cropped bitmap that can be displayed fitXY with baked rounded corners.
     */
    private data class WidgetState(
        val hasBookmark: Boolean,
        val aphorism: String,
        val flickerVisible: Boolean,
        val sessionActive: Boolean,
        val title: String?,
        val artist: String?,
        val bgBitmapStrip: Bitmap?,  // blurred bg for STRIP bucket; null = use substrate fallback
        val bgBitmapSlab: Bitmap?,   // blurred bg for SLAB bucket
        val bgBitmapTall: Bitmap?,   // blurred bg for TALL bucket
        val fidelity: RenderFidelity?,
        val isHeretical: Boolean,
        val hereticalRoute: String,
        val penitentPostureState: String,
        /** True when the NATIVE badge may claim "NATIVE" (rate-native transformation).
         *  Defaults true — absent key treated as clean. */
        val nativeIsClean: Boolean,
        val shuffleMode: ShuffleMode,
        val repeatMode: RepeatMode,
        val isPaused: Boolean,
    )

    private fun readState(context: Context, prefs: SharedPreferences): WidgetState {
        val hasBookmark = prefs.getBoolean(PREF_KEY_HAS_BOOKMARK, false)
        val storedAphorism = prefs.getString(PREF_KEY_CURRENT_APHORISM, null)
        val flickerVisible = prefs.getBoolean(PREF_KEY_FLICKER_VISIBLE, true)
        val sessionActive = prefs.getBoolean(PREF_KEY_SESSION_ACTIVE, false)
        val title = prefs.getString(PREF_KEY_TITLE, null)
        val artist = prefs.getString(PREF_KEY_ARTIST, null)
        // PREF_KEY_ALBUM_ART_PATH is not read here: only the pre-blurred bg is rendered.
        // The fg art cache is written by LesserWitnessController.persistAlbumArt and available
        // for future rites; add a fgBitmap field to WidgetState if a fg thumbnail is introduced.
        // Defect-2 fix: three per-bucket bg bitmaps, each aspect-cropped for fitXY display.
        val bgArtPathStrip = prefs.getString(PREF_KEY_BG_ART_PATH_STRIP, null)
        val bgArtPathSlab  = prefs.getString(PREF_KEY_BG_ART_PATH_SLAB, null)
        val bgArtPathTall  = prefs.getString(PREF_KEY_BG_ART_PATH_TALL, null)
        val fidelityOrdinal = prefs.getInt(PREF_KEY_FIDELITY_ORDINAL, -1)
        val fidelity = if (fidelityOrdinal in 0 until RenderFidelity.entries.size) {
            RenderFidelity.entries[fidelityOrdinal]
        } else null
        val isHeretical = prefs.getBoolean(PREF_KEY_IS_HERETICAL, false)
        val hereticalRoute = prefs.getString(PREF_KEY_HERETICAL_ROUTE, "") ?: ""
        val penitentPostureState = prefs.getString(PREF_KEY_PENITENT_POSTURE_STATE, "") ?: ""
        // Default true — absent key treated as clean so
        // existing NATIVE sessions continue to render "PENITENT · NATIVE" unchanged.
        val nativeIsClean = prefs.getBoolean(PREF_KEY_NATIVE_IS_CLEAN, true)
        val shuffleOrdinal = prefs.getInt(PREF_KEY_SHUFFLE_ORDINAL, 0)
        val repeatOrdinal = prefs.getInt(PREF_KEY_REPEAT_ORDINAL, 0)
        val shuffleMode = ShuffleMode.entries.getOrElse(shuffleOrdinal) { ShuffleMode.OFF }
        val repeatMode = RepeatMode.entries.getOrElse(repeatOrdinal) { RepeatMode.OFF }
        val isPaused = prefs.getBoolean(PREF_KEY_IS_PAUSED, true)

        // Force ARGB_8888 on decode so the transparent rounded
        // corners baked by WidgetBlurHelper.applyCornerMask survive the PNG → disk → decode
        // round-trip. Without inPreferredConfig some devices/API levels may decode into
        // RGB_565 (no alpha channel) or premultiply in a way that collapses transparent pixels
        // to opaque black, reproducing the sharp dark corner defect on device.
        val bgDecodeOpts = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        fun decodeBg(path: String?, bucket: String): Bitmap? =
            if (path != null) {
                try { BitmapFactory.decodeFile(path, bgDecodeOpts) }
                catch (e: Exception) { Log.w(TAG, "bg art decode failed ($bucket): $path", e); null }
            } else null

        val bgBitmapStrip = decodeBg(bgArtPathStrip, "STRIP")
        val bgBitmapSlab  = decodeBg(bgArtPathSlab,  "SLAB")
        val bgBitmapTall  = decodeBg(bgArtPathTall,  "TALL")

        val aphorism = storedAphorism ?: LesserWitnessAphorismPool.pick(prefs)

        return WidgetState(
            hasBookmark = hasBookmark,
            aphorism = aphorism,
            flickerVisible = flickerVisible,
            sessionActive = sessionActive,
            title = title,
            artist = artist,
            bgBitmapStrip = bgBitmapStrip,
            bgBitmapSlab  = bgBitmapSlab,
            bgBitmapTall  = bgBitmapTall,
            fidelity = fidelity,
            isHeretical = isHeretical,
            hereticalRoute = hereticalRoute,
            penitentPostureState = penitentPostureState,
            nativeIsClean = nativeIsClean,
            shuffleMode = shuffleMode,
            repeatMode = repeatMode,
            isPaused = isPaused,
        )
    }

    // ---- Internal: per-bucket render ----

    private fun renderBucket(
        context: Context,
        prefs: SharedPreferences,
        state: WidgetState,
        bucket: WidgetSizeBucket.Bucket,
    ): RemoteViews = when (bucket) {
        WidgetSizeBucket.Bucket.STRIP -> renderStrip(context, prefs, state)
        WidgetSizeBucket.Bucket.SLAB  -> renderSlab(context, prefs, state)
        WidgetSizeBucket.Bucket.TALL  -> renderTall(context, prefs, state)
    }

    // ---- STRIP ----

    private fun renderStrip(context: Context, prefs: SharedPreferences, state: WidgetState): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.widget_lesser_witness_strip)

        // Background: per-bucket blurred bg bitmap (STRIP aspect 270×56) if available;
        // else substrate fallback (set in XML). Displayed fitXY — baked rounded corners
        // land exactly on widget edges (Defect-2 fix).
        if (state.bgBitmapStrip != null) {
            views.setImageViewBitmap(R.id.widget_strip_bg, state.bgBitmapStrip)
        }
        // (No art/title/badge in strip — transport-only.)

        applyPlayPause(views, state, R.id.widget_strip_icon_play_pause)
        applyShuffle(views, state, R.id.widget_strip_icon_shuffle)
        applyRepeat(views, state, R.id.widget_strip_icon_repeat)

        // Transport PendingIntents.
        views.setOnClickPendingIntent(R.id.widget_strip_btn_shuffle, pendingActionIntent(context, WidgetActionReceiver.ACTION_TOGGLE_SHUFFLE))
        views.setOnClickPendingIntent(R.id.widget_strip_btn_prev, pendingActionIntent(context, WidgetActionReceiver.ACTION_SKIP_PREV))
        views.setOnClickPendingIntent(R.id.widget_strip_btn_next, pendingActionIntent(context, WidgetActionReceiver.ACTION_SKIP_NEXT))
        views.setOnClickPendingIntent(R.id.widget_strip_btn_repeat, pendingActionIntent(context, WidgetActionReceiver.ACTION_TOGGLE_REPEAT_MODE))
        views.setOnClickPendingIntent(R.id.widget_strip_btn_play_pause, buildPlayPausePi(context, state))

        return views
    }

    // ---- SLAB ----

    private fun renderSlab(context: Context, prefs: SharedPreferences, state: WidgetState): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.widget_lesser_witness_slab)

        applyBackground(views, state.bgBitmapSlab, R.id.widget_slab_bg)
        applyMetadataZone(views, state,
            filledId = R.id.widget_slab_filled_top,
            emptyId = R.id.widget_slab_empty_top,
            titleId = R.id.widget_slab_title,
            artistId = R.id.widget_slab_artist,
            badgeId = R.id.widget_slab_badge,
            aphorismId = R.id.widget_slab_aphorism,
        )

        applyPlayPause(views, state, R.id.widget_slab_icon_play_pause)
        applyShuffle(views, state, R.id.widget_slab_icon_shuffle)
        applyRepeat(views, state, R.id.widget_slab_icon_repeat)

        // Top-zone tap → NowPlaying (slab/tall top zone only).
        // RC_NAV_NOW_PLAYING; reuses @string/lesser_witness_album_art_desc as content description.
        if (state.sessionActive && state.title != null) {
            views.setOnClickPendingIntent(R.id.widget_slab_top_zone, pendingActivityIntent(context, "now_playing", RC_NAV_NOW_PLAYING))
            views.setContentDescription(R.id.widget_slab_top_zone, context.getString(R.string.lesser_witness_album_art_desc))
        }

        views.setOnClickPendingIntent(R.id.widget_slab_btn_shuffle, pendingActionIntent(context, WidgetActionReceiver.ACTION_TOGGLE_SHUFFLE))
        views.setOnClickPendingIntent(R.id.widget_slab_btn_prev, pendingActionIntent(context, WidgetActionReceiver.ACTION_SKIP_PREV))
        views.setOnClickPendingIntent(R.id.widget_slab_btn_next, pendingActionIntent(context, WidgetActionReceiver.ACTION_SKIP_NEXT))
        views.setOnClickPendingIntent(R.id.widget_slab_btn_repeat, pendingActionIntent(context, WidgetActionReceiver.ACTION_TOGGLE_REPEAT_MODE))
        views.setOnClickPendingIntent(R.id.widget_slab_btn_play_pause, buildPlayPausePi(context, state))

        return views
    }

    // ---- TALL ----

    private fun renderTall(context: Context, prefs: SharedPreferences, state: WidgetState): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.widget_lesser_witness_tall)

        applyBackground(views, state.bgBitmapTall, R.id.widget_tall_bg)
        applyMetadataZone(views, state,
            filledId = R.id.widget_tall_filled_top,
            emptyId = R.id.widget_tall_empty_top,
            titleId = R.id.widget_tall_title,
            artistId = R.id.widget_tall_artist,
            badgeId = R.id.widget_tall_badge,
            aphorismId = R.id.widget_tall_aphorism,
        )

        applyPlayPause(views, state, R.id.widget_tall_icon_play_pause)
        applyShuffle(views, state, R.id.widget_tall_icon_shuffle)
        applyRepeat(views, state, R.id.widget_tall_icon_repeat)

        // Top-zone tap → NowPlaying (mirrors slab; strip excluded — controls-only by design).
        if (state.sessionActive && state.title != null) {
            views.setOnClickPendingIntent(R.id.widget_tall_top_zone, pendingActivityIntent(context, "now_playing", RC_NAV_NOW_PLAYING))
            views.setContentDescription(R.id.widget_tall_top_zone, context.getString(R.string.lesser_witness_album_art_desc))
        }

        views.setOnClickPendingIntent(R.id.widget_tall_btn_shuffle, pendingActionIntent(context, WidgetActionReceiver.ACTION_TOGGLE_SHUFFLE))
        views.setOnClickPendingIntent(R.id.widget_tall_btn_prev, pendingActionIntent(context, WidgetActionReceiver.ACTION_SKIP_PREV))
        views.setOnClickPendingIntent(R.id.widget_tall_btn_next, pendingActionIntent(context, WidgetActionReceiver.ACTION_SKIP_NEXT))
        views.setOnClickPendingIntent(R.id.widget_tall_btn_repeat, pendingActionIntent(context, WidgetActionReceiver.ACTION_TOGGLE_REPEAT_MODE))
        views.setOnClickPendingIntent(R.id.widget_tall_btn_play_pause, buildPlayPausePi(context, state))

        return views
    }

    // ---- Shared render helpers ----

    /**
     * Apply the per-bucket blurred background bitmap to [bgId].
     *
     * If [bgBitmap] is null, the XML default (etched-cogitator substrate) remains — no explicit
     * setImageViewResource needed. The ImageView in each layout uses scaleType="fitXY" so the
     * baked rounded corners land exactly on the widget boundary (Defect-2 fix).
     */
    private fun applyBackground(views: RemoteViews, bgBitmap: Bitmap?, bgId: Int) {
        if (bgBitmap != null) {
            views.setImageViewBitmap(bgId, bgBitmap)
        }
    }

    /**
     * Apply the metadata top zone: toggle filled/empty visibility and populate text + badge.
     *
     * The heretical/penitent badge logic is identical across slab/tall buckets — extracted here
     * to avoid duplicating the when-chain and the clobber risk of copy-paste drift.
     */
    private fun applyMetadataZone(
        views: RemoteViews,
        state: WidgetState,
        filledId: Int,
        emptyId: Int,
        titleId: Int,
        artistId: Int,
        badgeId: Int,
        aphorismId: Int,
    ) {
        val isFilledState = state.sessionActive && state.title != null
        if (isFilledState) {
            views.setViewVisibility(filledId, View.VISIBLE)
            views.setViewVisibility(emptyId, View.GONE)
            views.setTextViewText(titleId, state.title ?: "")
            views.setTextViewText(artistId, state.artist ?: "")
            applyBadge(views, state, badgeId)
        } else {
            views.setViewVisibility(filledId, View.GONE)
            views.setViewVisibility(emptyId, View.VISIBLE)
            views.setTextViewText(aphorismId, "+ +  ${state.aphorism}  + +")
        }
    }

    /**
     * Apply the fidelity / heretical badge to [badgeId].
     * Heretical/penitent take priority over RenderFidelity.
     */
    private fun applyBadge(views: RemoteViews, state: WidgetState, badgeId: Int) {
        when {
            state.isHeretical -> {
                val badgeText = when (state.penitentPostureState) {
                    "GRANTED" -> {
                        if (state.hereticalRoute.isNotEmpty()) "PENITENT · GRANTED · ${state.hereticalRoute}"
                        else "PENITENT · GRANTED"
                    }
                    // SHARED-native tier. Defensive guard: only claim NATIVE when nativeIsClean (rate-native
                    // transformation). Always true for reachable native sessions; the
                    // guard prevents the NATIVE lie if the structural invariant is ever violated.
                    "NATIVE" -> {
                        if (!state.nativeIsClean) {
                            // Defensive fallback: drop "NATIVE", keep modifier if present.
                            if (state.hereticalRoute.isNotEmpty()) "PENITENT · ${state.hereticalRoute}"
                            else "PENITENT · ACCEPTED" // Defensive-unreachable (nativeIsClean=false requires a rate-changing transform, structurally blocked). Not user-visible in production.
                        } else if (state.hereticalRoute.isNotEmpty()) "PENITENT · NATIVE · ${state.hereticalRoute}"
                        else "PENITENT · NATIVE"
                    }
                    "DENIED" -> "PENITENT · DENIED"
                    "RECONNECTING" -> "PENITENT · DENIED"
                    else -> {
                        val routeSuffix = if (state.hereticalRoute.isNotEmpty()) " · ${state.hereticalRoute}" else ""
                        "HERETICAL$routeSuffix"
                    }
                }
                views.setTextViewText(badgeId, badgeText)
                views.setTextColor(badgeId, COLOR_BADGE_HERETICAL)
                views.setViewVisibility(badgeId, View.VISIBLE)
            }
            state.fidelity != null -> {
                val (badgeText, badgeColor) = badgeFor(state.fidelity, state.flickerVisible)
                views.setTextViewText(badgeId, badgeText)
                views.setTextColor(badgeId, badgeColor)
                views.setViewVisibility(badgeId, View.VISIBLE)
            }
            else -> views.setViewVisibility(badgeId, View.GONE)
        }
    }

    private fun applyPlayPause(views: RemoteViews, state: WidgetState, iconId: Int) {
        val playIcon = if (state.isPaused) R.drawable.ic_play_arrow_widget_centered
                       else R.drawable.ic_pause_widget_centered
        views.setImageViewResource(iconId, playIcon)
    }

    private fun applyShuffle(views: RemoteViews, state: WidgetState, iconId: Int) {
        val active = state.shuffleMode == ShuffleMode.ON
        views.setInt(iconId, "setColorFilter", if (active) COLOR_WARM_WHITE_ACCENT else COLOR_SOFT_WHITE)
        views.setFloat(iconId, "setAlpha", if (active) ACTIVE_ALPHA else INACTIVE_ALPHA)
    }

    private fun applyRepeat(views: RemoteViews, state: WidgetState, iconId: Int) {
        val icon = if (state.repeatMode == RepeatMode.ONE) R.drawable.ic_repeat_one else R.drawable.ic_repeat
        views.setImageViewResource(iconId, icon)
        val active = state.repeatMode != RepeatMode.OFF
        views.setInt(iconId, "setColorFilter", if (active) COLOR_WARM_WHITE_ACCENT else COLOR_SOFT_WHITE)
        views.setFloat(iconId, "setAlpha", if (active) ACTIVE_ALPHA else INACTIVE_ALPHA)
    }

    private fun buildPlayPausePi(context: Context, state: WidgetState): PendingIntent {
        return if (!state.sessionActive && !state.hasBookmark) {
            pendingActivityIntent(context, "library", RC_NAV_LIBRARY)
        } else if (state.isPaused) {
            pendingActionIntent(context, WidgetActionReceiver.ACTION_PLAY)
        } else {
            pendingActionIntent(context, WidgetActionReceiver.ACTION_PAUSE)
        }
    }

    // ---- Badge helper ----

    private fun badgeFor(fidelity: RenderFidelity, flickerVisible: Boolean): Pair<String, Int> = when (fidelity) {
        RenderFidelity.BIT_PERFECT -> {
            val text = if (flickerVisible) "◈  BIT PERFECT" else "   BIT PERFECT"
            text to COLOR_BADGE_BIT_PERFECT
        }
        RenderFidelity.DIGITALLY_ATTENUATED -> "DIGITALLY ATTENUATED" to COLOR_SOFT_WHITE
        RenderFidelity.LOSSLESS_PROCESSING -> "LOSSLESS PROCESSING" to COLOR_BADGE_LOSSLESS_PROCESSING
        RenderFidelity.LOSSLESS_PROCESSING_ATT -> "LOSSLESS PROCESSING · ATT" to COLOR_BADGE_LOSSLESS_PROCESSING
        RenderFidelity.DSP_ACTIVE -> "DSP ACTIVE" to COLOR_BADGE_DSP_ACTIVE
        RenderFidelity.DSP_ACTIVE_ATT -> "DSP ACTIVE · ATT" to COLOR_BADGE_DSP_ACTIVE
        RenderFidelity.DSD_MODULATED -> MODULATED_DSD_DISPLAY_NAME.uppercase() to COLOR_BADGE_DSD_MODULATED
    }

    // ---- PendingIntent helpers ----

    private fun pendingActionIntent(context: Context, action: String): PendingIntent {
        val intent = Intent(context, WidgetActionReceiver::class.java).apply {
            setAction(action)
            putExtra(WidgetActionReceiver.EXTRA_ACTION, action)
        }
        return PendingIntent.getBroadcast(
            context,
            WidgetActionReceiver.requestCodeFor(action),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun pendingActivityIntent(context: Context, dest: String, requestCode: Int): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            putExtra("vox.widget.dest", dest)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        return PendingIntent.getActivity(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}
