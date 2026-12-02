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

package com.voxmachinaaudio.player.bt

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.voxmachinaaudio.player.heretical.route.HereticalRouteSelection
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.btRouteDataStore by preferencesDataStore(name = "bt_route_preference")

/**
 * DataStore-backed persistence for the selected heretical output route.
 *
 * Decoding priority for [selectedRouteSelection]:
 * 1. Speaker sentinel present → [HereticalRouteSelection.BuiltInSpeaker].
 * 2. Wired sentinel present (speaker absent) → [HereticalRouteSelection.WiredHeadset].
 * 3. USB productName key present (both sentinels absent) → [HereticalRouteSelection.UsbShared].
 * 4. BT productName + profile present → [HereticalRouteSelection.Bt].
 * 5. None of the above → [HereticalRouteSelection.BuiltInSpeaker] (cold-start floor).
 *
 * Missing keys and malformed BT profile values all decode to [HereticalRouteSelection.BuiltInSpeaker].
 *
 * **DI idiom:** primary constructor takes [Context] (production path — pins application context).
 * For test injection use the internal secondary constructor that accepts a pre-built [DataStore]
 * directly, bypassing the Context delegate entirely.
 */
public class BtRoutePreferences private constructor(
    private val contextRef: Context?,
    private val injectedDataStore: DataStore<Preferences>?,
) {
    /** Primary constructor — production path. Pins application context. */
    public constructor(context: Context) : this(context.applicationContext, injectedDataStore = null)

    /**
     * Secondary constructor for test injection — accepts a [DataStore] directly,
     * bypassing the file-scope Context delegate. No Context required.
     */
    internal constructor(testStore: DataStore<Preferences>) : this(
        contextRef = null,
        injectedDataStore = testStore,
    )

    private val effectiveDataStore: DataStore<Preferences>
        get() = injectedDataStore ?: contextRef!!.btRouteDataStore

    public fun selectedRouteSelection(): Flow<HereticalRouteSelection> =
        effectiveDataStore.data.map { prefs ->
            if (prefs[KEY_SPEAKER_SENTINEL] == true) {
                return@map HereticalRouteSelection.BuiltInSpeaker
            }
            if (prefs[KEY_WIRED_SENTINEL] == true) {
                return@map HereticalRouteSelection.WiredHeadset
            }
            val usbName = prefs[KEY_USB_PRODUCT_NAME]
            if (usbName != null) {
                val usbDeviceId = prefs[KEY_USB_DEVICE_ID] ?: 0
                return@map HereticalRouteSelection.UsbShared(usbName, usbDeviceId)
            }
            val name = prefs[KEY_PRODUCT_NAME] ?: return@map HereticalRouteSelection.BuiltInSpeaker
            val profileStr = prefs[KEY_PROFILE] ?: return@map HereticalRouteSelection.BuiltInSpeaker
            val profile = runCatching { BtProfile.valueOf(profileStr) }.getOrNull()
                ?: return@map HereticalRouteSelection.BuiltInSpeaker
            HereticalRouteSelection.Bt(name, profile)
        }

    @Deprecated(
        message = "Use selectedRouteSelection() to surface the full route selection.",
        replaceWith = ReplaceWith("selectedRouteSelection()"),
    )
    public fun selectedRoute(): Flow<Pair<String, BtProfile>?> =
        selectedRouteSelection().map { selection ->
            (selection as? HereticalRouteSelection.Bt)?.let { it.productName to it.profile }
        }

    public suspend fun saveBuiltInSpeaker() {
        effectiveDataStore.edit { prefs ->
            prefs[KEY_SPEAKER_SENTINEL] = true
            prefs.remove(KEY_PRODUCT_NAME)
            prefs.remove(KEY_PROFILE)
            prefs.remove(KEY_USB_PRODUCT_NAME)
            prefs.remove(KEY_USB_DEVICE_ID)
            prefs.remove(KEY_WIRED_SENTINEL)
        }
    }

    /**
     * Persist the BT route selection: the listener's pick in the route picker or, under
     * HERETICAL, the arrival watcher's choice of a newly connected device.
     *
     * Keyed on [productName] (not the session-volatile [android.media.AudioDeviceInfo.id])
     * because Android reassigns device ids across reconnects and reboots — only the product
     * name is stable across sessions.
     */
    public suspend fun saveSelectedRoute(productName: String, profile: BtProfile) {
        effectiveDataStore.edit { prefs ->
            prefs[KEY_PRODUCT_NAME] = productName
            prefs[KEY_PROFILE] = profile.name
            prefs.remove(KEY_SPEAKER_SENTINEL)
            prefs.remove(KEY_USB_PRODUCT_NAME)
            prefs.remove(KEY_USB_DEVICE_ID)
            prefs.remove(KEY_WIRED_SENTINEL)
        }
    }

    public suspend fun saveUsbSharedRoute(productName: String, deviceId: Int) {
        effectiveDataStore.edit { prefs ->
            prefs[KEY_USB_PRODUCT_NAME] = productName
            prefs[KEY_USB_DEVICE_ID] = deviceId
            prefs.remove(KEY_SPEAKER_SENTINEL)
            prefs.remove(KEY_PRODUCT_NAME)
            prefs.remove(KEY_PROFILE)
            prefs.remove(KEY_WIRED_SENTINEL)
        }
    }

    public suspend fun clearSelectedRoute() {
        saveBuiltInSpeaker()
    }

    public suspend fun saveWiredRoute() {
        effectiveDataStore.edit { prefs ->
            prefs[KEY_WIRED_SENTINEL] = true
            prefs.remove(KEY_SPEAKER_SENTINEL)
            prefs.remove(KEY_PRODUCT_NAME)
            prefs.remove(KEY_PROFILE)
            prefs.remove(KEY_USB_PRODUCT_NAME)
            prefs.remove(KEY_USB_DEVICE_ID)
        }
    }

    public companion object {
        public fun from(context: Context): BtRoutePreferences =
            BtRoutePreferences(context)

        private val KEY_PRODUCT_NAME: Preferences.Key<String> =
            stringPreferencesKey("bt_route_product_name")
        private val KEY_PROFILE: Preferences.Key<String> =
            stringPreferencesKey("bt_route_profile")
        private val KEY_SPEAKER_SENTINEL: Preferences.Key<Boolean> =
            booleanPreferencesKey("bt_route_speaker_sentinel")
        private val KEY_USB_PRODUCT_NAME: Preferences.Key<String> =
            stringPreferencesKey("heretical_usb_product_name")
        private val KEY_USB_DEVICE_ID: Preferences.Key<Int> =
            intPreferencesKey("heretical_usb_device_id")
        private val KEY_WIRED_SENTINEL: Preferences.Key<Boolean> =
            booleanPreferencesKey("bt_route_wired_sentinel")
    }
}
