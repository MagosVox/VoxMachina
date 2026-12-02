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

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.widget.RemoteViews

/**
 * AppWidgetProvider. Pushes size-aware RemoteViews:
 * - [onUpdate]: pushes API-31+ size-map or pre-31 SLAB fallback.
 * - [onAppWidgetOptionsChanged]: pre-31 path — when the launcher resizes the widget,
 *   selects the correct bucket from the options bundle and pushes the appropriate layout.
 *   On API 31+, [onAppWidgetOptionsChanged] is a no-op (the SizeF map handles it launcher-side).
 *
 * Visibility: public (exported in manifest, instantiated by framework reflection).
 */
class LesserWitnessWidgetReceiver : AppWidgetProvider() {

    companion object {
        private const val TAG = "LesserWitnessReceiver"
    }

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray,
    ) {
        val prefs = context.getSharedPreferences(LesserWitnessRemoteViewsBuilder.PREF_NAME, Context.MODE_PRIVATE)
        if (Build.VERSION.SDK_INT >= 31) {
            // API 31+: size-map pushed once; launcher selects bucket per allocation.
            @Suppress("NewApi")
            val sizeMap = LesserWitnessRemoteViewsBuilder.buildSizeMap(context, prefs)
            @Suppress("NewApi")
            val views = RemoteViews(sizeMap)
            for (id in appWidgetIds) {
                appWidgetManager.updateAppWidget(id, views)
            }
        } else {
            // Pre-31: use SLAB as the default (safe for 4×2 placements).
            // onAppWidgetOptionsChanged will refine to the correct bucket after placement.
            val views = LesserWitnessRemoteViewsBuilder.build(context, prefs, WidgetSizeBucket.Bucket.SLAB)
            for (id in appWidgetIds) {
                appWidgetManager.updateAppWidget(id, views)
            }
        }
    }

    /**
     * Pre-31 size-change handler.
     *
     * On API 31+, this method is called by the framework when the widget size changes but the
     * SizeF map already handles layout selection launcher-side — we return early to avoid a
     * redundant push.
     *
     * On pre-31, when the user resizes the widget, the launcher calls this method with the
     * updated options bundle. We select the correct bucket and push the appropriate layout.
     * We also persist the selected bucket ordinal for the optimistic echo path.
     */
    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle?,
    ) {
        super.onAppWidgetOptionsChanged(context, appWidgetManager, appWidgetId, newOptions)

        if (Build.VERSION.SDK_INT >= 31) {
            // SizeF map handles selection on 31+; no push needed here.
            return
        }

        val prefs = context.getSharedPreferences(LesserWitnessRemoteViewsBuilder.PREF_NAME, Context.MODE_PRIVATE)
        val bucket = WidgetSizeBucket.selectFromOptions(newOptions)
        // Persist per widget id for the optimistic echo (multi-widget).
        prefs.edit().putInt(WidgetSizeBucket.bucketPrefKey(appWidgetId), bucket.ordinal).apply()
        Log.d(TAG, "onAppWidgetOptionsChanged: id=$appWidgetId bucket=$bucket")
        val views = LesserWitnessRemoteViewsBuilder.build(context, prefs, bucket)
        appWidgetManager.updateAppWidget(appWidgetId, views)
    }
}
