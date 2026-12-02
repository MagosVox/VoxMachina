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

// Kept as BtConnectPermissionGate — wraps Android BLUETOOTH_CONNECT runtime permission.
// Zero engine.* or audio.* imports.
package com.voxmachinaaudio.player.bt

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * State of the BLUETOOTH_CONNECT runtime permission.
 */
public sealed interface PermissionState {
    /** BLUETOOTH_CONNECT has been granted. */
    public object Granted : PermissionState

    /** BLUETOOTH_CONNECT was denied (permanently or explicitly) by the user. */
    public object Denied : PermissionState

    /**
     * BLUETOOTH_CONNECT has not yet been requested. The request is triggered by
     * [BtConnectPermissionGate.requestPermission] when the user selects HERETICAL policy.
     */
    public object NotRequested : PermissionState

    /**
     * Android 11 (API 30) and below. The legacy [android.Manifest.permission.BLUETOOTH]
     * permission applies. No runtime permission request is required or performed.
     */
    public object NotRequired : PermissionState
}

/**
 * Guards the BLUETOOTH_CONNECT runtime permission for the HERETICAL fidelity policy.
 *
 * On API 30 and below (Android 11), BLUETOOTH_CONNECT does not exist. [permissionState]
 * is [PermissionState.NotRequired] on those API levels — no dialog is shown.
 *
 * On API 31+ (Android 12+), [permissionState] is computed from
 * [PackageManager.checkSelfPermission] at construction and updated after each request result.
 * [requestPermission] triggers the system permission dialog.
 *
 * ## Activity lifecycle
 * [registerWith] MUST be called in [ComponentActivity.onCreate] before calling
 * [requestPermission].
 */
public class BtConnectPermissionGate(private val activity: ComponentActivity) {

    // Initial state deferred to registerWith() via refresh() — NOT computed at field-init.
    // Avoids unsafe dereference of Activity context before full initialisation on some OEM builds.
    private val _permissionState = MutableStateFlow<PermissionState>(
        if (Build.VERSION.SDK_INT < 31) PermissionState.NotRequired
        else PermissionState.NotRequested,
    )

    /** Reactive permission state. */
    public val permissionState: StateFlow<PermissionState> = _permissionState.asStateFlow()

    private var launcher: ActivityResultLauncher<String>? = null

    /**
     * Register the permission launcher with the given [activity].
     *
     * Must be called in [ComponentActivity.onCreate], before any call to [requestPermission].
     */
    @SuppressLint("InvalidFragmentVersionForActivityResult")
    public fun registerWith(activity: ComponentActivity) {
        if (Build.VERSION.SDK_INT < 31) return
        launcher = activity.registerForActivityResult(
            ActivityResultContracts.RequestPermission(),
        ) { granted ->
            _permissionState.value = if (granted) PermissionState.Granted else PermissionState.Denied
        }
        refresh()
    }

    /**
     * Trigger the BLUETOOTH_CONNECT runtime permission dialog.
     *
     * On API 30 and below ([PermissionState.NotRequired]) this is a no-op.
     * On [PermissionState.Granted] or [PermissionState.Denied] this is also a no-op.
     *
     * @throws IllegalStateException if [registerWith] was not called before this method.
     */
    public fun requestPermission() {
        if (Build.VERSION.SDK_INT < 31) return
        val l = launcher
            ?: error("BtConnectPermissionGate.registerWith() must be called before requestPermission()")
        if (_permissionState.value !is PermissionState.NotRequested) return
        l.launch(Manifest.permission.BLUETOOTH_CONNECT)
    }

    /**
     * Re-compute the current state from PackageManager. Useful after the user returns from
     * the system settings screen having granted permission manually.
     */
    public fun refresh() {
        _permissionState.value = computeInitialState()
    }

    private fun computeInitialState(): PermissionState {
        if (Build.VERSION.SDK_INT < 31) return PermissionState.NotRequired
        return when (ContextCompat.checkSelfPermission(
            activity,
            Manifest.permission.BLUETOOTH_CONNECT,
        )) {
            PackageManager.PERMISSION_GRANTED -> PermissionState.Granted
            else -> PermissionState.NotRequested
        }
    }
}
