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

import android.os.Bundle
import android.util.SizeF

/**
 * Widget size bucket selection.
 *
 * Encapsulates the bucket-selection logic as a pure function so it can be
 * unit-tested without Android framework dependencies (all inputs are primitives).
 *
 * ## Bucket declarations
 *
 * ### STRIP (4×1 transport-only)
 * SizeF key: **SizeF(100f, 56f)**
 * Height floor: < [SLAB_HEIGHT_FLOOR_DP] dp.
 * Content-floor math: Samsung One UI 1-cell row = 56dp. Transport-only fills full height —
 * 5 controls each get (56dp / 1 cell) = 56dp hit zone (≥48dp floor).
 * No metadata zone — 5 controls + metadata cannot meet
 * the 48dp touch floor at 1-cell Samsung allocation (~27–43dp after chrome).
 *
 * ### SLAB (4×2 default)
 * SizeF key: **SizeF(100f, 130f)**
 * Height floor: [SLAB_HEIGHT_FLOOR_DP] = **130dp** ≤ h < [TALL_HEIGHT_FLOOR_DP] dp.
 * Content-floor math (as the layout stands — transport raised to 72dp): 122dp inner height
 * at the 130dp key, fixed chrome 14dp padding + 9dp lux + 72dp transport = 95dp, top zone
 * (weight=1) = 27dp. The metadata stack is 56dp of dp-sized text (title 20 + artist 16 +
 * badge 12 + 3dp and 5dp gaps; it never grows with the OS "Font size" setting because of the
 * app-wide font-scale pin), so at the floor itself the stack exceeds the zone — OPEN, owed a device
 * witness near 130dp;
 * above ~160dp the flexible weight clears it.
 * Note: on fine-grid launchers (Samsung ~56dp cells) a 2-cell placement yields ~112dp, which
 * falls below the 130dp slab floor and correctly selects STRIP instead. This is intended —
 * at 112dp the inner height is 104dp and the slab's fixed chrome alone (14dp padding + 9dp lux
 * + 72dp transport = 95dp) leaves 9dp for the 56dp metadata stack, so STRIP is the correct
 * fallback.
 *
 * ### TALL (≥220dp)
 * SizeF key: **SizeF(100f, 220f)**
 * Height floor: [TALL_HEIGHT_FLOOR_DP] = **220dp**.
 * Same structure as slab; at the 220dp key the inner height is 212dp, fixed chrome 18dp padding
 * + 9dp lux + 72dp transport = 99dp, top zone (weight=1) = 113dp — the 62dp metadata stack
 * (title 22 + artist 17 + badge 13 + 4dp and 6dp gaps) clears it with room for the blurred art
 * around it.
 *
 * ## SizeF key width
 * **100dp** is used as the width floor for all SizeF keys (not the widget's declared minWidth).
 *
 * Background: API 31+ `RemoteViews(Map<SizeF, RemoteViews>)` picks the largest key whose
 * dimensions are *both* satisfied by the launcher's allocated size. Early analysis assumed the
 * launcher would always report ≥ minWidth (296dp), so 270dp keys seemed conservative. In
 * practice, Samsung / Nova Launcher on API 31+ reports the *cell-grid* allocation, which can
 * fall below the declared minWidth: a Nova 4-wide widget on an S24 measured **266.86dp wide**
 * — below the 270dp key width. With 270dp keys Android found no matching key and fell back to
 * the smallest entry (STRIP), so metadata-bearing SLAB/TALL were never selected.
 *
 * Fix: drop the width to **100dp** — a floor that any real widget placement will always exceed
 * (Nova portrait 266.86dp and landscape 343.71dp both clear it by a wide margin). This makes
 * HEIGHT the sole effective discriminant, which is exactly the intent: the three buckets differ
 * only in height, and the width available to a 4-column widget is always comfortably large.
 *
 * The pre-31 [selectFromOptions] / [selectFromMinHeightDp] path is unaffected — it uses the
 * height-only `select()` function and never consults these SizeF objects.
 *
 * ## Key/floor consistency invariant
 * [SLAB_SIZE].height == [SLAB_HEIGHT_FLOOR_DP] and [TALL_SIZE].height == [TALL_HEIGHT_FLOOR_DP].
 * This invariant ensures the API 31+ SizeF map keys and the pre-31 [selectFromOptions] floor
 * logic select the same bucket at any given allocation height. A mismatch would cause pre-31
 * devices to select a different bucket than the SizeF map for the same launcher allocation.
 *
 * ## Pre-31 fallback
 * API <31 does not support the SizeF constructor. The pre-31 fallback is **SLAB** — the same
 * layout as the 4×2 bucket. Size selection is then done via onAppWidgetOptionsChanged
 * (see [selectFromOptions]).
 */
internal object WidgetSizeBucket {

    /**
     * Height floor (dp) at or above which the SLAB bucket is selected.
     * Must equal the height component of [SLAB_SIZE] (130dp) so the SizeF key and the
     * pre-31 floor agree on the same boundary. Allocations below this floor select STRIP.
     */
    const val SLAB_HEIGHT_FLOOR_DP = 130f

    /**
     * Height floor (dp) at or above which the TALL bucket is selected.
     * Must equal the height component of [TALL_SIZE] (220dp) so the SizeF key and the
     * pre-31 floor agree on the same boundary.
     */
    const val TALL_HEIGHT_FLOOR_DP = 220f

    /**
     * Size buckets in order from smallest to largest.
     *
     * API 31+ SizeF map keys. The launcher picks the largest key whose dimensions are
     * satisfied by the allocated widget size; for smaller allocations it falls through
     * to the smallest declared key.
     */
    val STRIP_SIZE = SizeF(100f, 56f)
    val SLAB_SIZE = SizeF(100f, 130f)
    val TALL_SIZE = SizeF(100f, 220f)

    enum class Bucket { STRIP, SLAB, TALL }

    /**
     * Select a [Bucket] given widget width and height in dp.
     *
     * This is a **pure function** — no Android framework calls, fully unit-testable.
     *
     * @param widthDp  Allocated widget width in dp.
     * @param heightDp Allocated widget height in dp.
     * @return The most appropriate [Bucket] for the given allocation.
     */
    fun select(widthDp: Float, heightDp: Float): Bucket = when {
        heightDp < SLAB_HEIGHT_FLOOR_DP -> Bucket.STRIP
        heightDp < TALL_HEIGHT_FLOOR_DP -> Bucket.SLAB
        else -> Bucket.TALL
    }

    /**
     * Select a [Bucket] from an [AppWidgetManager] options bundle (pre-31 path).
     *
     * Reads the min height value from the bundle using the canonical AppWidgetManager
     * option key string. Uses MIN_HEIGHT (the smallest height the widget is currently allocated)
     * for selection — conservative: ensures the layout is never too large for the current
     * allocation.
     *
     * INV-C8 compliance: pre-31 optimistic echo reuses the last-known bucket stored in prefs
     * (see [PREF_KEY_LAST_BUCKET]) rather than attempting real-time size detection.
     *
     * @param options  Bundle from [android.appwidget.AppWidgetManager.getAppWidgetOptions].
     * @return The selected [Bucket]; defaults to [Bucket.SLAB] if options are absent.
     */
    fun selectFromOptions(options: Bundle?): Bucket {
        if (options == null) return Bucket.SLAB
        // android.appwidget.AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT = "appWidgetMinHeight".
        // Use getInt with the literal key string; Bundle stubs in JVM tests may not have
        // AppWidgetManager constants, so we read directly with the known string value.
        val minHeight = options.getInt(BUNDLE_KEY_MIN_HEIGHT, SLAB_HEIGHT_FLOOR_DP.toInt())
        // Use min-height for conservatism: OPTION_APPWIDGET_MIN_HEIGHT is the minimum height
        // the widget can be in its current configuration (smallest dimension on resize handle).
        return selectFromMinHeightDp(minHeight)
    }

    /**
     * Select a [Bucket] from a pre-resolved minimum height value in dp.
     *
     * Extracted as a pure testable function so JVM unit tests can exercise the selection
     * logic without constructing an [android.os.Bundle] (whose stub may not support getInt).
     *
     * @param minHeightDp  The widget's minimum allocated height in dp.
     * @return The selected [Bucket].
     */
    fun selectFromMinHeightDp(minHeightDp: Int): Bucket =
        select(widthDp = 270f, heightDp = minHeightDp.toFloat())

    /**
     * Bundle key for minimum widget height (= AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT).
     * Defined here to allow JVM unit testing without a dependency on AppWidgetManager stubs.
     */
    const val BUNDLE_KEY_MIN_HEIGHT = "appWidgetMinHeight"

    /**
     * SharedPreferences key PREFIX for persisting the last-selected bucket ordinal per widget id.
     * Full key = [PREF_KEY_LAST_BUCKET_PREFIX] + appWidgetId.
     *
     * Per-id keying is required because two differently-sized widgets pinned simultaneously would
     * otherwise clobber each other's bucket with the shared key (INV-C8 multi-widget fix).
     *
     * On API 31+ the SizeF map makes the per-id bucket moot (launcher selects per allocation).
     * On pre-31 only: triggerFullUpdate writes per-id; onAppWidgetOptionsChanged writes for its id;
     * applyOptimisticEcho reads per-id when iterating ids.
     */
    const val PREF_KEY_LAST_BUCKET_PREFIX = "vox.widget.last_bucket."

    /** Convenience: per-widget bucket key for [appWidgetId]. */
    fun bucketPrefKey(appWidgetId: Int): String = "$PREF_KEY_LAST_BUCKET_PREFIX$appWidgetId"
}
