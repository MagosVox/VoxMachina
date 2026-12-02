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

package com.voxmachinaaudio.player.service

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import androidx.core.content.ContextCompat
import android.os.IBinder
import android.util.Log

/**
 * Manages binding to [PlaybackService] and provides the bound service reference.
 *
 * Same-process LocalBinder — synchronous, type-safe, zero serialization.
 * Service (and its engine, accessible via `service.engine`) is available
 * immediately after [onServiceConnected].
 */
class PlaybackServiceConnection(
    private val onServiceAvailable: (PlaybackService) -> Unit,
) : ServiceConnection {

    companion object {
        private const val TAG = "ServiceConnection"
    }

    var service: PlaybackService? = null
        private set

    val isBound: Boolean get() = service != null

    override fun onServiceConnected(name: ComponentName, binder: IBinder) {
        val svc = (binder as PlaybackService.LocalBinder).service
        service = svc
        Log.i(TAG, "Bound to PlaybackService — service available")
        onServiceAvailable(svc)
    }

    override fun onServiceDisconnected(name: ComponentName) {
        service = null
        Log.w(TAG, "PlaybackService disconnected")
    }

    /**
     * Bind to PlaybackService. Call from Activity.onCreate().
     * The service is created if not already running.
     */
    fun bind(context: Context) {
        val intent = Intent(context, PlaybackService::class.java)
        // Start as foreground service — survives activity unbinding and app backgrounding.
        // PlaybackService.onCreate() calls startForeground() immediately with idle notification.
        ContextCompat.startForegroundService(context, intent)
        context.bindService(intent, this, Context.BIND_AUTO_CREATE)
    }

    /**
     * Unbind from PlaybackService. Call from Activity.onDestroy().
     */
    fun unbind(context: Context) {
        if (isBound) {
            context.unbindService(this)
            service = null
        }
    }
}
