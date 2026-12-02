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

// Kept as BtRouteRepository — wraps literal Android Bluetooth APIs (AudioDeviceCallback,
// BluetoothA2dp, BluetoothAdapter). Zero engine.* or audio.* imports.
package com.voxmachinaaudio.player.bt

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import com.voxmachinaaudio.player.heretical.route.HereticalUsbRoute
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Enumerates currently-connected qualifying Bluetooth and USB audio output devices for the
 * heretical pipeline's output-device picker.
 *
 * ## Bluetooth — admission predicate
 * Qualifying [AudioDeviceInfo.type] values:
 * - [AudioDeviceInfo.TYPE_BLUETOOTH_A2DP] — always admitted (minSdk 29+)
 * - [AudioDeviceInfo.TYPE_BLE_HEADSET] — admitted on API 31+ only
 * - [AudioDeviceInfo.TYPE_BLE_SPEAKER] — admitted on API 31+ only
 * LE Audio Broadcast ([AudioDeviceInfo.TYPE_BLE_BROADCAST] — Auracast) is REFUSED.
 *
 * ## USB shared-mixer
 * USB audio outputs available via the Android shared mixer are exposed as [usbRoutes], a
 * separate [StateFlow] that does NOT interfere with [routes] or [activeRoute]. Qualifying
 * USB types are [AudioDeviceInfo.TYPE_USB_DEVICE] and [AudioDeviceInfo.TYPE_USB_HEADSET].
 * No additional permission is required — [AudioManager.getDevices] is unrestricted.
 * USB enumeration is driven by the same [AudioDeviceCallback] that refreshes BT routes,
 * so both flows update atomically on device connect/disconnect.
 *
 * ## Codec detection
 * A2DP codec status is queried via reflective access to `BluetoothA2dp.getCodecStatus`
 * (hidden API; requires API 26+, always satisfied at minSdk 29). The [BluetoothA2dp] proxy
 * is obtained asynchronously via [BluetoothAdapter.getProfileProxy]; the `onServiceConnected`
 * callback triggers a [refreshRoutes] re-run so any route built before the proxy was ready
 * is rebuilt with codec data once the proxy connects. [BtCodec.UNKNOWN] is returned — and is
 * the correct honest outcome — when BLUETOOTH_CONNECT is not granted (proactively checked
 * before reflection on API 31+), when the proxy is not yet connected, or when Android
 * non-SDK restrictions block the reflective call. LE Audio codec equivalent is deferred.
 */
public class BtRouteRepository(
    private val appContext: Context,
    private val scope: CoroutineScope,
) {

    public companion object {
        private const val TAG = "BtRouteRepository"

        /**
         * Stateless admission predicate for analog wired headphone output device types.
         *
         * Admits [AudioDeviceInfo.TYPE_WIRED_HEADSET] (3) and
         * [AudioDeviceInfo.TYPE_WIRED_HEADPHONES] (4).
         * [AudioDeviceInfo.TYPE_USB_HEADSET] (22) is explicitly excluded — it is a USB-C
         * dongle DAC and belongs to the USB-shared road, not the analog wired path.
         *
         * Exposed for unit testing (JVM, no Android framework required): callers can verify
         * the type-classification logic against the known SDK constant values without
         * instantiating a [BtRouteRepository] (which requires [Context]).
         */
        internal fun isWiredType(type: Int): Boolean =
            type == AudioDeviceInfo.TYPE_WIRED_HEADSET || type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES

        /**
         * Pure reduction from a list of [AudioDeviceInfo] type integers to the wired-present
         * boolean that [BtRouteRepository.wiredConnected] emits.
         *
         * This is the function [refreshRoutes] calls — the test target is the same code path,
         * not a parallel copy. Accepts a list of `Int` type values (mapped from
         * [AudioDeviceInfo.type]) so callers can supply synthetic device lists without
         * constructing [AudioDeviceInfo] instances.
         *
         * Exposed in companion for unit testing without constructing [BtRouteRepository]
         * (which requires a live [Context] + [AudioManager] registration).
         */
        internal fun computeWiredPresent(types: List<Int>): Boolean =
            types.any { isWiredType(it) }

        /**
         * Maps an A2DP codec-type integer (as returned by the reflective
         * `BluetoothCodecConfig.getCodecType()`) to a [BtCodec].
         *
         * ## Source of truth
         * Indices are the canonical AOSP `BluetoothCodecConfig.SOURCE_CODEC_TYPE_*` constants
         * (verified against `packages/modules/Bluetooth/framework/.../BluetoothCodecConfig.java`):
         * `SBC=0, AAC=1, APTX=2, APTX_HD=3, LDAC=4, LC3=5, OPUS=6` — and `MAX=7` is a sentinel,
         * not a codec; `INVALID=1000000`. Indices 0–4 are the stable pre-LE-Audio constants;
         * `LC3` (5) and `OPUS` (6) were appended in the Android 13/14 era (Android 10 had
         * `MAX=5`, i.e. no codec at index 5).
         *
         * ## Honest-unknown over guess
         * Anything not in 0–6 — the `MAX` sentinel (7), `INVALID`, future codec types, and any
         * vendor-extended type — resolves to [BtCodec.UNKNOWN]. We do NOT guess.
         * [BtCodec.SAMSUNG_SCALABLE] and [BtCodec.APTX_ADAPTIVE] are intentionally NOT mapped:
         * they have no standard AOSP constant (vendor-extended, OEM-specific integer values that
         * vary and cannot be witnessed truthfully through the public API). Those enum members are
         * kept DORMANT — no honest code path emits them.
         *
         * Pure function; exposed `internal` in the companion for pure-JVM testability (mirrors
         * [isWiredType] / [computeWiredPresent]).
         */
        internal fun mapBluetoothCodecTypeToEnum(codecType: Int): BtCodec = when (codecType) {
            0 -> BtCodec.SBC
            1 -> BtCodec.AAC
            2 -> BtCodec.APTX
            3 -> BtCodec.APTX_HD
            4 -> BtCodec.LDAC
            5 -> BtCodec.LC3   // AOSP SOURCE_CODEC_TYPE_LC3 (API 33+)
            6 -> BtCodec.OPUS  // AOSP SOURCE_CODEC_TYPE_OPUS (API 34+)
            else -> BtCodec.UNKNOWN // 7=MAX sentinel, vendor codecs, INVALID → honest unknown
        }
    }

    private val audioManager: AudioManager =
        appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    /**
     * A2DP profile proxy — obtained asynchronously via [BluetoothAdapter.getProfileProxy].
     * Null during the window before the service listener fires. Codec queries that arrive
     * in this window return [BtCodec.UNKNOWN] without throwing.
     */
    @Volatile
    private var a2dpProxy: BluetoothA2dp? = null

    private val _routes = MutableStateFlow<List<BtRoute>>(emptyList())

    /**
     * Currently-connected qualifying Bluetooth audio output devices.
     *
     * Emits an empty list when no qualifying device is connected or Bluetooth is unavailable.
     * Updates immediately on device connect/disconnect via [AudioDeviceCallback].
     */
    public val routes: StateFlow<List<BtRoute>> = _routes.asStateFlow()

    private val _activeRoute = MutableStateFlow<BtRoute?>(null)

    /**
     * The currently-selected Android media output route if it is a qualifying BT device,
     * null otherwise.
     */
    public val activeRoute: StateFlow<BtRoute?> = _activeRoute.asStateFlow()

    private val _usbRoutes = MutableStateFlow<List<HereticalUsbRoute>>(emptyList())

    /**
     * Currently-connected USB audio output devices available via the Android shared mixer.
     *
     * Qualifying types: [AudioDeviceInfo.TYPE_USB_DEVICE] and [AudioDeviceInfo.TYPE_USB_HEADSET].
     * No additional permission is required. Driven by the same [AudioDeviceCallback] as [routes]
     * so both flows update atomically on device connect/disconnect.
     *
     * This flow is INDEPENDENT of [routes] and [activeRoute] — the BT enumeration and codec
     * detection logic is completely unaffected by USB enumeration.
     */
    public val usbRoutes: StateFlow<List<HereticalUsbRoute>> = _usbRoutes.asStateFlow()

    private val _wiredConnected = MutableStateFlow(false)

    /**
     * True when at least one analog wired headphone output is currently connected.
     *
     * Driven by the same [AudioDeviceCallback] as [routes] and [usbRoutes], so this flow
     * updates atomically with them on device connect/disconnect. The value is derived inside
     * [refreshRoutes] from the same [connectedOutputs] snapshot that produces [usbRoutes] —
     * no separate registration or permission is required.
     *
     * Qualifying types: [AudioDeviceInfo.TYPE_WIRED_HEADSET] (3) and
     * [AudioDeviceInfo.TYPE_WIRED_HEADPHONES] (4). [AudioDeviceInfo.TYPE_USB_HEADSET] (22)
     * is explicitly excluded — that is a USB-C dongle DAC and belongs to the USB-shared road.
     */
    public val wiredConnected: StateFlow<Boolean> = _wiredConnected.asStateFlow()

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<AudioDeviceInfo>) {
            Log.d(TAG, "onAudioDevicesAdded: ${addedDevices.size} device(s)")
            refreshRoutes()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<AudioDeviceInfo>) {
            Log.d(TAG, "onAudioDevicesRemoved: ${removedDevices.size} device(s)")
            refreshRoutes()
        }
    }

    init {
        audioManager.registerAudioDeviceCallback(deviceCallback, null)

        val adapter = BluetoothAdapter.getDefaultAdapter()
        if (adapter != null) {
            adapter.getProfileProxy(
                appContext,
                object : BluetoothProfile.ServiceListener {
                    override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                        if (profile == BluetoothProfile.A2DP) {
                            a2dpProxy = proxy as BluetoothA2dp
                            // V.6-witness: proxy-connect re-resolve — any BtRoute built before the
                            // proxy was ready carried codec=UNKNOWN. Rebuilding here lets codec data
                            // reach the Pipeline Card without a session teardown, via the existing
                            // live-diagnostics re-emit path. §H8 (static-target): observability only.
                            Log.d(TAG, "V.6-witness: A2DP proxy connected — re-resolving routes with codec data")
                            refreshRoutes()
                        }
                    }

                    override fun onServiceDisconnected(profile: Int) {
                        if (profile == BluetoothProfile.A2DP) {
                            a2dpProxy = null
                            Log.d(TAG, "A2DP proxy disconnected")
                        }
                    }
                },
                BluetoothProfile.A2DP,
            )
        } else {
            Log.d(TAG, "No Bluetooth adapter — BtRouteRepository will remain empty")
        }

        refreshRoutes()
    }

    /**
     * Release resources. Unregisters the [AudioDeviceCallback].
     * Call from service/pipeline teardown.
     */
    public fun release() {
        audioManager.unregisterAudioDeviceCallback(deviceCallback)
        val proxy = a2dpProxy
        if (proxy != null) {
            BluetoothAdapter.getDefaultAdapter()?.closeProfileProxy(BluetoothProfile.A2DP, proxy)
            a2dpProxy = null
        }
        Log.d(TAG, "released")
    }

    private fun refreshRoutes() {
        scope.launch(Dispatchers.Main) {
            val connectedOutputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)

            val qualifying = connectedOutputs
                .filter { isQualifyingType(it.type) }
                .map { info -> buildRoute(info) }

            _routes.value = qualifying
            Log.d(TAG, "routes refreshed: ${qualifying.size} qualifying BT device(s)")

            val activeInfo = resolveActiveDevice(connectedOutputs)
            _activeRoute.value = if (activeInfo != null) {
                qualifying.firstOrNull { it.deviceId == activeInfo.id }
            } else {
                null
            }

            Log.d(TAG, "activeRoute: ${_activeRoute.value?.productName}")

            // USB shared-mixer routes: enumerated from the same connectedOutputs snapshot; no permission required.
            val qualifyingUsb = connectedOutputs
                .filter { isQualifyingUsbType(it.type) }
                .map { info -> HereticalUsbRoute(deviceId = info.id, productName = info.productName.toString()) }

            _usbRoutes.value = qualifyingUsb
            Log.d(TAG, "usbRoutes refreshed: ${qualifyingUsb.size} qualifying USB device(s)")

            // Wired headphone connected state: enumerated from the same connectedOutputs snapshot. Qualifies
            // TYPE_WIRED_HEADSET (3) and TYPE_WIRED_HEADPHONES (4) only. TYPE_USB_HEADSET (22) is intentionally excluded
            // — it is a USB-C dongle DAC and belongs to the USB-shared road.
            val wiredPresent = computeWiredPresent(connectedOutputs.map { it.type })
            _wiredConnected.value = wiredPresent
            Log.d(TAG, "wiredConnected refreshed: $wiredPresent")
        }
    }

    private fun resolveActiveDevice(allOutputs: Array<AudioDeviceInfo>): AudioDeviceInfo? {
        val qualifyingOutputs = allOutputs.filter { isQualifyingType(it.type) }
        return when {
            qualifyingOutputs.size == 1 -> qualifyingOutputs.first()
            else -> null
        }
    }

    private fun isQualifyingType(type: Int): Boolean {
        if (type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) return true
        if (Build.VERSION.SDK_INT >= 31) {
            if (type == AudioDeviceInfo.TYPE_BLE_HEADSET) return true
            if (type == AudioDeviceInfo.TYPE_BLE_SPEAKER) return true
        }
        return false
    }

    /**
     * Admission predicate for USB shared-mixer output devices.
     *
     * Admits [AudioDeviceInfo.TYPE_USB_DEVICE] (USB audio class device — covers USB DACs) and
     * [AudioDeviceInfo.TYPE_USB_HEADSET] (USB headset analog class). No permission is required
     * to enumerate these types. [AudioDeviceInfo.TYPE_USB_ACCESSORY] is NOT admitted here — it
     * is an Android Open Accessory (AOA) protocol device, not a standard USB audio class output.
     */
    private fun isQualifyingUsbType(type: Int): Boolean =
        type == AudioDeviceInfo.TYPE_USB_DEVICE || type == AudioDeviceInfo.TYPE_USB_HEADSET

    @SuppressLint("MissingPermission")
    private fun buildRoute(info: AudioDeviceInfo): BtRoute {
        val profile = when {
            info.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> BtProfile.A2DP
            Build.VERSION.SDK_INT >= 31 && info.type == AudioDeviceInfo.TYPE_BLE_HEADSET -> BtProfile.LE_HEADSET
            Build.VERSION.SDK_INT >= 31 && info.type == AudioDeviceInfo.TYPE_BLE_SPEAKER -> BtProfile.LE_SPEAKER
            else -> BtProfile.A2DP
        }

        val (codec, sampleRateHz, bitsPerSample) = when (profile) {
            BtProfile.A2DP -> resolveA2dpCodecInfo(info)
            BtProfile.LE_HEADSET, BtProfile.LE_SPEAKER -> resolveLeAudioCodecInfo()
        }

        return BtRoute(
            deviceId = info.id,
            productName = info.productName.toString(),
            profile = profile,
            codec = codec,
            sampleRateHz = sampleRateHz,
            bitsPerSample = bitsPerSample,
        )
    }

    /**
     * Best-effort A2DP codec resolution via reflective access to hidden `BluetoothA2dp` APIs.
     *
     * ## Privileged-API ceiling (V.6-witness)
     * The active A2DP codec is a privileged / system API surface. Reflective access to
     * `getCodecStatus` / `getCodecConfig` is subject to Android non-SDK restrictions and
     * varies by OEM, API level, and SELinux policy. On many modern devices — particularly
     * API 33+ with tightened hidden-API enforcement — this WILL fail and [BtCodec.UNKNOWN]
     * is the correct, honest outcome. The UI surfaces UNKNOWN truthfully; do NOT fabricate
     * or guess a codec value.
     *
     * Returns [BtCodec.UNKNOWN] (with null sample-rate / bits-per-sample) when:
     * - [BLUETOOTH_CONNECT] is not granted (API 31+) — checked proactively before reflection
     * - [a2dpProxy] is null (proxy not yet connected)
     * - No devices are connected on the proxy
     * - Reflective invocation is blocked by non-SDK restrictions
     * - Any other exception during reflection
     */
    @SuppressLint("MissingPermission")
    private fun resolveA2dpCodecInfo(
        @Suppress("UNUSED_PARAMETER") info: AudioDeviceInfo,
    ): Triple<BtCodec?, Int?, Int?> {
        // V.6-witness: Proactive permission guard — avoids paying the cost of reflection
        // setup only to throw a SecurityException. On API ≤30, BLUETOOTH_CONNECT does not
        // exist; the legacy BLUETOOTH is install-time only and always considered granted if
        // the app is running, so we skip the check below API 31.
        if (Build.VERSION.SDK_INT >= 31) {
            val granted = ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.BLUETOOTH_CONNECT,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                Log.w(
                    TAG,
                    "V.6-witness: BLUETOOTH_CONNECT not granted — codec unwitnessable; " +
                        "returning UNKNOWN without reflection attempt. " +
                        "Grant via BtConnectPermissionGate.requestPermission() to enable codec witness.",
                )
                return Triple(BtCodec.UNKNOWN, null, null)
            }
        }

        val proxy = a2dpProxy ?: run {
            Log.d(TAG, "V.6-witness: A2DP proxy not yet connected — codec unwitnessable (transient)")
            return Triple(BtCodec.UNKNOWN, null, null)
        }

        return try {
            val connectedDevices = proxy.connectedDevices
            if (connectedDevices.isEmpty()) return Triple(BtCodec.UNKNOWN, null, null)
            val method = proxy.javaClass.getMethod(
                "getCodecStatus",
                android.bluetooth.BluetoothDevice::class.java,
            )
            val status = method.invoke(proxy, connectedDevices.first())
                ?: return Triple(BtCodec.UNKNOWN, null, null)
            val codecConfigMethod = status.javaClass.getMethod("getCodecConfig")
            val config = codecConfigMethod.invoke(status)
                ?: return Triple(BtCodec.UNKNOWN, null, null)
            val codecType = (config.javaClass.getMethod("getCodecType").invoke(config) as? Int)
                ?: return Triple(BtCodec.UNKNOWN, null, null)
            val sampleRateMask = (config.javaClass.getMethod("getSampleRate").invoke(config) as? Int)
                ?: return Triple(BtCodec.UNKNOWN, null, null)
            val bpsMask = (config.javaClass.getMethod("getBitsPerSample").invoke(config) as? Int)
                ?: return Triple(BtCodec.UNKNOWN, null, null)
            Triple(
                mapBluetoothCodecTypeToEnum(codecType),
                mapA2dpSampleRate(sampleRateMask),
                mapA2dpBitsPerSample(bpsMask),
            )
        } catch (e: SecurityException) {
            // V.6-witness: Secondary guard — permission revoked between the check above and the
            // reflective call, or an OEM-specific enforcement path denied access.
            Log.w(TAG, "V.6-witness: SecurityException during codec reflection — UNKNOWN", e)
            Triple(BtCodec.UNKNOWN, null, null)
        } catch (e: Exception) {
            // Non-SDK restriction or other reflection failure — UNKNOWN is correct.
            Log.w(TAG, "V.6-witness: Codec reflection failed (non-SDK restriction likely) — UNKNOWN", e)
            Triple(BtCodec.UNKNOWN, null, null)
        }
    }

    private fun resolveLeAudioCodecInfo(): Triple<BtCodec?, Int?, Int?> =
        Triple(BtCodec.UNKNOWN, null, null)

    private fun mapA2dpSampleRate(sampleRateMask: Int): Int? = when {
        sampleRateMask and 0x01 != 0 -> 44100
        sampleRateMask and 0x02 != 0 -> 48000
        sampleRateMask and 0x04 != 0 -> 88200
        sampleRateMask and 0x08 != 0 -> 96000
        sampleRateMask and 0x10 != 0 -> 176400
        sampleRateMask and 0x20 != 0 -> 192000
        else -> null
    }

    private fun mapA2dpBitsPerSample(bitsPerSampleMask: Int): Int? = when {
        bitsPerSampleMask and 0x01 != 0 -> 16
        bitsPerSampleMask and 0x02 != 0 -> 24
        bitsPerSampleMask and 0x04 != 0 -> 32
        else -> null
    }
}
