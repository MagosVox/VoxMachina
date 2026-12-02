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
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import com.voxmachinaaudio.player.MainActivity
import com.voxmachinaaudio.player.service.PlaybackService

/**
 * FGS-safe action dispatcher.
 *
 * Widget transport taps fire PendingIntents that target this receiver instead of
 * directly calling [Context.startForegroundService]. The receiver attempts the
 * foreground-service start and falls back to launching [MainActivity] (with the
 * service action carried as an extra so MainActivity can re-dispatch from
 * foreground context) if the platform refuses.
 *
 * Rationale: on API 31+ if [PlaybackService] is
 * dead (force-stopped, battery-killed, process pruned), a widget-originated
 * `startForegroundService` call throws [android.app.ForegroundServiceStartNotAllowedException]
 * silently. The user sees the widget appear dead. Routing through this intermediate
 * receiver lets us catch the exception and recover by bringing MainActivity foreground
 * (foreground activities can start FGS without restriction); MainActivity then
 * re-dispatches the originally requested action so the user's tap is honored.
 *
 * **Lifetime discipline:** all post-receive work
 * (pref write + optimistic echo update push + FGS start attempt + fallback) is held
 * inside a [goAsync] block. The OS keeps the receiver's process alive until
 * [PendingResult.finish] is called from the worker thread; this keeps the dead-service
 * fallback path's thread alive.
 *
 * Action vocabulary is widget-internal — see [ACTION_PLAY] etc. The mapping to
 * [PlaybackService] actions lives in [mapToServiceAction]. Keeping the surfaces
 * separate means widget action identity is independent of service action identity.
 */
class WidgetActionReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "WidgetActionReceiver"

        /** Intent extra carrying the widget action string. */
        const val EXTRA_ACTION = "vox.widget.action"

        // Widget-internal action vocabulary. Distinct from [PlaybackService] action strings.
        const val ACTION_PLAY = "VOX_WIDGET_PLAY"
        const val ACTION_PAUSE = "VOX_WIDGET_PAUSE"
        const val ACTION_SKIP_NEXT = "VOX_WIDGET_SKIP_NEXT"
        const val ACTION_SKIP_PREV = "VOX_WIDGET_SKIP_PREV"
        const val ACTION_TOGGLE_SHUFFLE = "VOX_WIDGET_TOGGLE_SHUFFLE"
        const val ACTION_TOGGLE_REPEAT_MODE = "VOX_WIDGET_TOGGLE_REPEAT_MODE"

        // Distinct PendingIntent request codes per action.
        // Prior implementation used `action.hashCode()`, which carried a structural collision
        // risk — distinct integer constants give a compile-time uniqueness guarantee.
        const val RC_PLAY = 1001
        const val RC_PAUSE = 1002
        const val RC_SKIP_NEXT = 1003
        const val RC_SKIP_PREV = 1004
        const val RC_TOGGLE_SHUFFLE = 1005
        const val RC_TOGGLE_REPEAT_MODE = 1006

        /**
         * Returns the distinct PendingIntent request code reserved for [widgetAction].
         * Used by [LesserWitnessRemoteViewsBuilder.pendingActionIntent].
         */
        fun requestCodeFor(widgetAction: String): Int = when (widgetAction) {
            ACTION_PLAY -> RC_PLAY
            ACTION_PAUSE -> RC_PAUSE
            ACTION_SKIP_NEXT -> RC_SKIP_NEXT
            ACTION_SKIP_PREV -> RC_SKIP_PREV
            ACTION_TOGGLE_SHUFFLE -> RC_TOGGLE_SHUFFLE
            ACTION_TOGGLE_REPEAT_MODE -> RC_TOGGLE_REPEAT_MODE
            else -> 0  // unreachable — defensive default
        }

        /**
         * Intent extra carrying the SERVICE action string (already mapped from widget
         * action) that MainActivity should re-dispatch once it reaches foreground.
         * Consumed by a dedicated `LaunchedEffect(deferredServiceAction)` in MainActivity
         * (a SEPARATE effect from the widget-dest LaunchedEffect; both keys fire
         * independently off the same incoming intent).
         */
        const val EXTRA_DEFERRED_SERVICE_ACTION = "vox.widget.deferred_service_action"

        private fun mapToServiceAction(widgetAction: String): String? = when (widgetAction) {
            ACTION_PLAY -> PlaybackService.ACTION_PLAY
            ACTION_PAUSE -> PlaybackService.ACTION_PAUSE
            ACTION_SKIP_NEXT -> PlaybackService.ACTION_SKIP_NEXT
            ACTION_SKIP_PREV -> PlaybackService.ACTION_SKIP_PREV
            ACTION_TOGGLE_SHUFFLE -> PlaybackService.ACTION_TOGGLE_SHUFFLE
            ACTION_TOGGLE_REPEAT_MODE -> PlaybackService.ACTION_TOGGLE_REPEAT_MODE
            else -> null
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        val widgetAction = intent.getStringExtra(EXTRA_ACTION)
        if (widgetAction == null) {
            Log.w(TAG, "onReceive: no EXTRA_ACTION on intent — ignoring")
            return
        }
        val serviceAction = mapToServiceAction(widgetAction)
        if (serviceAction == null) {
            Log.w(TAG, "onReceive: unknown widget action $widgetAction — ignoring")
            return
        }

        // goAsync extends the receiver's process lifetime until finish() is called from
        // the worker thread. Without this, the optimistic-echo update push and the
        // MainActivity fallback are at risk of being killed if the process has no other
        // foreground component (exactly the dead-service path the fallback exists for).
        val pendingResult = goAsync()
        Thread {
            try {
                // (1) Optimistic state echo — pref write + immediate widget update.
                // The user sees the icon/tint change instantly while the engine round-trip
                // (50-200ms) catches up; controller.onDiagnosticsChanged reconciles when
                // engine truth arrives.
                applyOptimisticEcho(context, widgetAction)

                // (2) Service dispatch attempt.
                val serviceIntent = Intent(context, PlaybackService::class.java).apply {
                    this.action = serviceAction
                }
                try {
                    ContextCompat.startForegroundService(context, serviceIntent)
                    Log.i(TAG, "onReceive: forwarded $widgetAction -> $serviceAction")
                } catch (e: IllegalStateException) {
                    // API 31+ ForegroundServiceStartNotAllowedException extends IllegalStateException.
                    // Caught here as the catch-all for backward compatibility across API levels.
                    Log.w(TAG, "onReceive: FGS start refused for $widgetAction (service likely dead); falling back to MainActivity", e)
                    routeViaMainActivity(context, serviceAction)
                } catch (e: SecurityException) {
                    // Some OEM Android forks throw SecurityException for background FGS starts.
                    Log.w(TAG, "onReceive: SecurityException on FGS start for $widgetAction; falling back to MainActivity", e)
                    routeViaMainActivity(context, serviceAction)
                }
            } finally {
                pendingResult.finish()
            }
        }.start()
    }

    /**
     * Write predicted post-action state to prefs and push a widget update inline
     * so the user sees immediate visual feedback (icon brightens / dims / swaps).
     * The controller's eventual update overwrites these with engine-confirmed truth.
     *
     * Skip taps that can't be predicted cleanly without queue context (SKIP_NEXT/PREV
     * — the next track's metadata is engine-resident; we don't precompute it here).
     */
    private fun applyOptimisticEcho(context: Context, widgetAction: String) {
        val prefs = context.getSharedPreferences(LesserWitnessRemoteViewsBuilder.PREF_NAME, Context.MODE_PRIVATE)
        val editor = prefs.edit()
        var changed = false
        when (widgetAction) {
            ACTION_PLAY -> {
                editor.putBoolean(LesserWitnessRemoteViewsBuilder.PREF_KEY_IS_PAUSED, false)
                changed = true
            }
            ACTION_PAUSE -> {
                editor.putBoolean(LesserWitnessRemoteViewsBuilder.PREF_KEY_IS_PAUSED, true)
                changed = true
            }
            ACTION_TOGGLE_SHUFFLE -> {
                // ShuffleMode: OFF=0, ON=1. Toggle.
                val curr = prefs.getInt(LesserWitnessRemoteViewsBuilder.PREF_KEY_SHUFFLE_ORDINAL, 0)
                editor.putInt(LesserWitnessRemoteViewsBuilder.PREF_KEY_SHUFFLE_ORDINAL, if (curr == 0) 1 else 0)
                changed = true
            }
            ACTION_TOGGLE_REPEAT_MODE -> {
                // RepeatMode: OFF=0, ALL=1, ONE=2. Cycle OFF→ALL→ONE→OFF (mirrors service handler).
                val curr = prefs.getInt(LesserWitnessRemoteViewsBuilder.PREF_KEY_REPEAT_ORDINAL, 0)
                editor.putInt(LesserWitnessRemoteViewsBuilder.PREF_KEY_REPEAT_ORDINAL, (curr + 1) % 3)
                changed = true
            }
            // SKIP_NEXT / SKIP_PREV: can't predict next track metadata without queue access. Skip.
        }
        if (!changed) return
        editor.apply()

        try {
            val mgr = AppWidgetManager.getInstance(context)
            val component = ComponentName(context, LesserWitnessWidgetReceiver::class.java)
            val ids = mgr.getAppWidgetIds(component)
            if (ids.isEmpty()) return

            if (android.os.Build.VERSION.SDK_INT >= 31) {
                // API 31+: size-map — launcher picks the correct bucket.
                @Suppress("NewApi")
                val sizeMap = LesserWitnessRemoteViewsBuilder.buildSizeMap(context, prefs)
                @Suppress("NewApi")
                val views = android.widget.RemoteViews(sizeMap)
                for (id in ids) {
                    mgr.updateAppWidget(id, views)
                }
            } else {
                // Pre-31: read the last-known bucket PER WIDGET ID
                // so two differently-sized pinned widgets each get the correct layout.
                // Falls back to SLAB if the per-id pref is absent (first echo before any
                // full update — safe default).
                for (id in ids) {
                    val lastBucketOrdinal = prefs.getInt(
                        WidgetSizeBucket.bucketPrefKey(id),
                        WidgetSizeBucket.Bucket.SLAB.ordinal,
                    )
                    val bucket = WidgetSizeBucket.Bucket.entries.getOrElse(lastBucketOrdinal) { WidgetSizeBucket.Bucket.SLAB }
                    val views = LesserWitnessRemoteViewsBuilder.build(context, prefs, bucket)
                    mgr.updateAppWidget(id, views)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "applyOptimisticEcho: update push failed", e)
        }
    }

    /**
     * Fallback path when direct FGS start is refused. Launches MainActivity with:
     *   - `vox.widget.dest = "now_playing"` so the activity opens the player surface
     *   - `vox.widget.deferred_service_action = <SERVICE_ACTION>` so the activity
     *     re-dispatches the originally requested transport action from foreground
     *     context (where FGS start is unconditionally permitted).
     *
     * The user's transport tap is never silently dropped when the service is dead.
     */
    private fun routeViaMainActivity(context: Context, serviceAction: String) {
        val mainIntent = Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra("vox.widget.dest", "now_playing")
            putExtra(EXTRA_DEFERRED_SERVICE_ACTION, serviceAction)
        }
        try {
            context.startActivity(mainIntent)
        } catch (e: Exception) {
            Log.e(TAG, "routeViaMainActivity: failed to start MainActivity", e)
        }
    }
}
