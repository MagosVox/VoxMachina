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

package com.voxmachinaaudio.player.engine.usb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import android.util.Log
import com.voxmachinaaudio.player.VoxLog
import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.DescriptorScanner
import com.voxmachinaaudio.player.audio.ProbeRatePicker
import com.voxmachinaaudio.player.audio.ScannerResult
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.profileFor
import com.voxmachinaaudio.player.audio.hvc.HvcVolumeRange
import com.voxmachinaaudio.player.audio.diagnostics.DacCapabilities
import com.voxmachinaaudio.player.audio.diagnostics.DeviceDiagnostics
import com.voxmachinaaudio.player.audio.diagnostics.duplicateAltNumbersOf
import com.voxmachinaaudio.player.engine.coordinator.CoordinatorEvent
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.engine.regime.RegimeClassifier
import com.voxmachinaaudio.player.engine.regime.RegimeSelection
import com.voxmachinaaudio.player.engine.regime.RegimeSelectionSnapshot
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Owns USB device state and protocol methods extracted from PlaybackEngine.
 *
 * Responsibilities:
 * - Device attach/detach lifecycle and idempotency guard
 * - USB permission request (manifest-dialog polling + explicit PendingIntent path)
 * - USB descriptor scan via [DescriptorScanner] and [com.voxmachinaaudio.player.audio.dsd.DsdCapabilityScanner]
 * - Connection open/close with deferred-close safety (fd must not close while URBs are pending)
 * - Published USB state flows: [scannerLog], [profileTable], [chosenSpecText], [connectedDeviceName]
 *
 * Integration:
 * - [onEvent] receives [CoordinatorEvent] values that were previously forwarded to
 *   [PlaybackEngine.dispatchEvent]. PlaybackEngine sets this lambda at construction.
 * - [onDeviceCapabilitiesChanged] delivers [DeviceDiagnostics] to [EngineDiagnosticsPublisher].
 *   Null signals a clear (device detached).
 * - [currentTrialJob] is a lambda that reads [PlaybackEngine.trialJob] — the live session job
 *   that must complete before a new connection may be opened or the fd closed.
 */
internal class UsbConnectionManager(
    private val appContext: Context,
    private val usbManager: UsbManager,
    private val scope: CoroutineScope,
    /** Replaces PlaybackEngine.dispatchEvent for all USB-originated coordinator events. */
    private val onEvent: (CoordinatorEvent) -> Unit,
    /**
     * Delivers [DeviceDiagnostics] to [EngineDiagnosticsPublisher.setDeviceCapabilities].
     * Null argument signals [EngineDiagnosticsPublisher.clearDeviceCapabilities].
     */
    private val onDeviceCapabilitiesChanged: (DeviceDiagnostics?) -> Unit,
    /**
     * Returns the currently active [Job] for the running session (PlaybackEngine.trialJob).
     * Read at scan time to await prior-session teardown before opening a new USB connection.
     * Also read by [executeCloseConnection] to decide whether to defer the fd close.
     */
    private val currentTrialJob: () -> Job?,
) : AcFunnel {

    companion object {
        private const val TAG = "UsbConnectionManager"
        private const val ACTION_USB_PERMISSION =
            "com.voxmachinaaudio.player.USB_PERMISSION"

        // USB Audio Class subclass constants (UAC1/UAC2/UAC3 spec, Table A-2).
        // NOTE: DescriptorScanner.kt defines USB_SUBCLASS_AUDIO_STREAMING = 0x02 privately;
        // lifting it to internal would require a DescriptorScanner.kt edit, so a
        // parallel literal is used here.
        private const val USB_SUBCLASS_AUDIOSTREAMING = 0x02
    }


    /**
     * Owns the single dedicated AC-control thread every AC-interface
     * claim→transfer→release bracket is confined to. Constructed at
     * [UsbConnectionManager] init — i.e. before the first scan-time claim ever runs —
     * so there is no window where a claimant could reach the AC interface before the
     * funnel exists. See [AcControlThread]'s KDoc for the full Design D rationale;
     * extracted there (dependency-free) so it is directly JVM-testable.
     */
    private val acControlThread = AcControlThread()

    /**
     * Plain, **non-`suspend`** blocking funnel onto the AC-control thread — the
     * session-config family's access surface. See [AcControlThread.runOnAc] for the
     * full `tc.Th5` threading contract, misuse guard, per-call-site timeout discipline,
     * and teardown-safety.
     */
    fun <T> runOnAc(timeoutMs: Long, onUnavailable: () -> T, block: () -> T): T =
        acControlThread.runOnAc(timeoutMs, onUnavailable, block)

    /** [AcFunnel] conformance — forwards to [runOnAc]. Lets session-config callees that
     *  only hold an [AcFunnel] reference (not the full [UsbConnectionManager]) reach the
     *  funnel via the existing injected-lambda test seam. */
    override fun <T> run(timeoutMs: Long, onUnavailable: () -> T, block: () -> T): T =
        runOnAc(timeoutMs, onUnavailable, block)

    /**
     * Coroutine-suspending access surface onto the AC-control thread — the HVC family's
     * entry point (`withContext(acDispatcher) { ... }` around the whole
     * `dispatchHvcSetCurLocked` body, PlaybackService). See [AcControlThread
     * .acDispatcher] for the full contract.
     */
    val acDispatcher: CoroutineDispatcher get() = acControlThread.acDispatcher

    // ---- USB device state (cross-thread — @Volatile for JMM visibility) ----

    @Volatile var currentDevice: UsbDevice? = null
        private set

    @Volatile var currentConnection: UsbDeviceConnection? = null
        private set

    @Volatile var currentProfiles: List<DescriptorProfile> = emptyList()
        private set


    /**
     * Emits `true` when [currentProfiles] becomes non-empty (scan complete),
     * `false` when cleared on detach. Consumers use the rising edge to discharge
     * held play vows and trigger autoplay.
     *
     * **Ordering guarantee:** [setProfiles] writes [currentProfiles] BEFORE writing
     * this flow's value, on the same thread, in the same critical section. Consumers
     * observing `true` always see a non-empty [currentProfiles]. This is the
     * publish-after-assignment invariant.
     */
    private val _profilesPresent = MutableStateFlow<Boolean>(currentProfiles.isNotEmpty())
    val profilesPresent: StateFlow<Boolean> = _profilesPresent.asStateFlow()

    /**
     * Sole write path for [currentProfiles]. Writes the field THEN updates the flow,
     * preserving the publish-after-assignment ordering constraint.
     * ALL [currentProfiles] mutations route through this function — direct writes
     * outside this setter are forbidden.
     */
    private fun setProfiles(new: List<DescriptorProfile>) {
        currentProfiles = new
        _profilesPresent.value = new.isNotEmpty()
    }

    @Volatile var currentSpec: StreamSpec? = null
        private set

    @Volatile var currentScanLog: List<String> = emptyList()
        private set

    @Volatile var currentScannerResult: ScannerResult? = null
        private set

    @Volatile var currentRegimeSelection: RegimeSelection? = null
        internal set   // also written by PlaybackEngine.executeQueueStartTrack / executeCreateSession (per-track re-classify)

    @Volatile var currentDsdProfile: com.voxmachinaaudio.player.audio.dsd.DsdCapabilityScanner.DacDsdProfile? = null
        private set


    /** Connection-scoped: tracks rates rejected by provisional SET_CUR probe.
     *  A failed probe at 96kHz does not lock out 48kHz — only the specific rejected rate
     *  is excluded from future PROVISIONAL attempts. Reset on device attach.
     *  Uses @Volatile with immutable Set (copy-on-write) for thread safety.
     */
    @Volatile var provisionalRejectedRates: Set<Int> = emptySet()
        internal set

    /**
     * Invoked at the connection-scoped reset, beside the [provisionalRejectedRates] reset: the Engine
     * clears the connection-scoped state it holds (the creed's step-down cap:
     * A cap learned on one DAC must not outlive its connection). Null until the Engine binds
     * it; a manager built without an Engine has nothing to clear.
     */
    @Volatile internal var onConnectionScopedReset: (() -> Unit)? = null

    /** Per-session: reset on first entry of executeCreateSession (not on retry). */
    @Volatile var currentProvisionalSetCurAttempted: Boolean = false
        internal set

    @Volatile var currentProvisionalSetCurAccepted: Boolean = false
        internal set

    @Volatile var currentProvisionalRequestedRateHz: Int = 0
        internal set

    /**
     * Set by [onDeviceAttached] when triggered from a USB_DEVICE_ATTACHED broadcast (hot-plug).
     * When true, [executeRequestPermission] defers explicit requestPermission() to allow the
     * manifest association dialog ("Always open with this app?") to resolve first.
     * On cold-start (refreshDevice), this stays false and permission is requested immediately.
     */
    @Volatile var manifestDialogExpected: Boolean = false
        private set

    /**
     * Last known output sample rate in Hz. Set from StreamSpec at session creation,
     * persisted to DataStore, restored on cold launch. Used by recovery bookmarks
     * and ViewModel hold-last position display. Initial default 48000 on first-ever
     * install — documented, not hidden.
     */
    @Volatile var lastKnownOutputRateHz: Int = 48000
        internal set

    /** Rites of the Forge: user override for postSetCurDelayMs. Null = use quirk profile value. */
    @Volatile var postSetCurDelayOverrideMs: Long? = null

    /** User override for post-SET_INTERFACE dwell. Null = use
     *  default (PlaybackStateStore.DEFAULT_POST_SET_INTERFACE_DELAY_MS, 150ms). */
    @Volatile var postSetInterfaceDelayOverrideMs: Int? = null

    /** User override for SET_INTERFACE retry count. Null = use default (3). */
    @Volatile var setInterfaceRetryCountOverride: Int? = null

    /** User override for pre-open alt-0 bounce. Null = use default (true). */
    @Volatile var forceIfaceResetOverride: Boolean? = null


    // @Volatile — cancelled from shutdown() (any thread).
    @Volatile var permissionPollJob: Job? = null
        private set

    // @Volatile — cancelled from shutdown() (any thread).
    @Volatile var scanJob: Job? = null
        private set

    /** Tracked deferred connection close, joined in shutdown.
     *  @Volatile — read from shutdown() (any thread). */
    @Volatile var deferredCloseJob: Job? = null
        private set


    private val _scannerLog = MutableStateFlow<List<String>>(emptyList())
    val scannerLog: StateFlow<List<String>> = _scannerLog.asStateFlow()

    private val _profileTable = MutableStateFlow("")
    val profileTable: StateFlow<String> = _profileTable.asStateFlow()

    private val _chosenSpecText = MutableStateFlow("")
    val chosenSpecText: StateFlow<String> = _chosenSpecText.asStateFlow()

    private val _connectedDeviceName = MutableStateFlow<String?>(null)
    val connectedDeviceName: StateFlow<String?> = _connectedDeviceName.asStateFlow()

    /**
     * DAC-reported HVC volume range from the most recent scan. Mirrors the shape of
     * [_profilesPresent]: initialized from [currentScannerResult] (null at construction),
     * set to `scannerResult.hvcVolumeRange` on scan completion (~L628), and set to null
     * on device detach (~L408).
     *
     * Ordering guarantee: written AFTER [currentScannerResult] is assigned at both sites,
     * so observers see a consistent snapshot.
     */
    private val _hvcVolumeRange = MutableStateFlow<HvcVolumeRange?>(currentScannerResult?.hvcVolumeRange)
    val hvcVolumeRange: StateFlow<HvcVolumeRange?> = _hvcVolumeRange.asStateFlow()


    /**
     * Receives USB permission grant/deny broadcasts. Registered/unregistered by the service
     * against [permissionIntentFilter].
     */
    val permissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == ACTION_USB_PERMISSION) {
                val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                if (granted) {
                    onEvent(CoordinatorEvent.PermissionGranted)
                } else {
                    onEvent(CoordinatorEvent.PermissionDenied)
                }
            }
        }
    }

    /** Intent filter for [permissionReceiver] — matches ACTION_USB_PERMISSION. */
    fun permissionIntentFilter(): IntentFilter = IntentFilter(ACTION_USB_PERMISSION)


    /**
     * Call on cold-start: finds the richest True Cantor (USB audio streaming device)
     * among all enumerated USB devices and triggers [onDeviceAttached] if one is present.
     * Uses [findAudioDevice], which applies [UsbDevice.isTrueCantor] filtering and
     * lexicographic tie-break over (cantorAltCount, cantorPacketSum, productName-present, deviceId).
     */
    fun refreshDevice() {
        val device = findAudioDevice(usbManager)
        if (device != null) {
            onDeviceAttached(device)
        }
    }

    /**
     * Called when a USB device is attached — either from a hot-plug broadcast or [refreshDevice].
     *
     * Idempotency guard: if the coordinator already knows this device, the call is silently
     * skipped. Prevents double-dispatch from broadcast + intent delivery racing on the same
     * physical attach event.
     *
     * @param fromBroadcast True when called from a USB_DEVICE_ATTACHED broadcast (hot-plug).
     *   Causes permission polling to defer for manifest association dialog resolution.
     */
    fun onDeviceAttached(device: UsbDevice, fromBroadcast: Boolean = false) {
        if (currentDevice?.deviceId == device.deviceId) {
            Log.d(TAG, "onDeviceAttached: device ${device.productName} already known — skipped")
            return
        }

        // Hot-plug non-Cantor reject + deferred rescue.
        // Some OEM USB stacks (Samsung One UI / MIUI / ColorOS variants) broadcast
        // ATTACH only for the topmost device. If a hub-with-DAC is hot-plugged,
        // we may receive only the hub broadcast — the DAC enumerates into
        // mgr.deviceList silently. The hub is rejected (it is not the DAC) — and without a rescue path,
        // the DAC sits unbound until app relaunch. The deferred refreshDevice
        // rescue closes that hole: a sibling True Cantor in deviceList is given
        // a picker pass after the broadcast settles.
        if (!device.isTrueCantor()) {
            Log.i(TAG, "onDeviceAttached: ${device.productName} is not a True Cantor — scheduling rescue scan")
            scope.launch {
                delay(250L)  // Let downstream-device enumeration settle
                if (currentDevice == null) refreshDevice()
            }
            return
        }

        // Sticky-bind guard. A bound True Cantor is not displaced by a hot-plug
        // arrival of another True Cantor. Threat model: user has a fixed DAC
        // bound; user plugs in a UAC2-rich gaming headset through the same hub;
        // headset's alt count outscores the DAC; picker would re-elect the
        // headset and silently abandon music playback. Sticky-bind defers any
        // such transition to an explicit detach-then-attach cycle, where the
        // user has unambiguously expressed intent.
        val bound = currentDevice
        if (bound != null && bound.isTrueCantor()) {
            Log.i(TAG, "onDeviceAttached: ${device.productName} arrived but ${bound.productName} is bound — sticky")
            return
        }

        manifestDialogExpected = fromBroadcast
        provisionalRejectedRates = emptySet()  // Connection-scoped reset — clean slate
        onConnectionScopedReset?.invoke()
        currentDevice = device
        val name = "${device.manufacturerName ?: "Unknown"} ${device.productName ?: "USB Audio"}"
        _connectedDeviceName.value = name
        onEvent(CoordinatorEvent.DeviceAttached(device.deviceId.toString(), name))
    }

    /**
     * Called when a USB device is detached.
     *
     * Dispatches [CoordinatorEvent.DeviceDetached] BEFORE clearing scan artifacts —
     * [executeInvalidateSession] (triggered synchronously) reads currentSampleRateHz
     * for bookmark position calculation; clearing first would corrupt bookmarks.
     *
     * **FIELD-PARITY NOTE:** the clear set here must
     * stay in sync with [invalidateUsbIdentity]. A shared-call refactor was considered
     * but rejected: the load-bearing dispatch ordering (DeviceDetached fires BETWEEN the
     * device-identity clears and the scan-artifact clears) cannot be preserved when
     * [invalidateUsbIdentity] performs all clears atomically. Both methods must clear the
     * same fields. Cross-reference: see [invalidateUsbIdentity].
     */
    fun onDeviceDetached() {
        currentDevice = null
        _connectedDeviceName.value = null
        manifestDialogExpected = false
        permissionPollJob?.cancel()
        permissionPollJob = null
        // Dispatch BEFORE clearing scan artifacts
        onEvent(CoordinatorEvent.DeviceDetached)
        // Clear stale scan artifacts AFTER dispatch
        // Route through setProfiles so _profilesPresent falls to false.
        setProfiles(emptyList())
        currentSpec = null
        currentScannerResult = null
        // Mirror null to the hvcVolumeRange flow so the Settings slider reverts to
        // the conservative -60..0 fallback immediately on detach.
        _hvcVolumeRange.value = null
        currentDsdProfile = null
        onDeviceCapabilitiesChanged(null)
    }

    /**
     * Invalidates the USB device identity in preparation for a clean re-acquire on a
     * software flip back to the sacred road (BIT_PERFECT / SOURCE_MATCHING / WIDE on USB).
     *
     * **Purpose:** on a software flip out to
     * HERETICAL, [executeCloseConnectionAwaitable] nulls `currentConnection` but never
     * `currentDevice`. Flip-back's `refreshDevice → onDeviceAttached` then hits the
     * idempotency guard (`if (currentDevice?.deviceId == device.deviceId) return`) and
     * short-circuits, leaving the connection permanently null and `profilesPresent` stuck
     * true. This method clears the identity so the guard is disarmed and flip-back walks
     * the full fresh-attach path: adaptive permission → open → scan → exclusive claim.
     *
     * **Derived from [onDeviceDetached].** The clear set mirrors [onDeviceDetached]'s
     * shared clears. See FIELD-PARITY NOTE on [onDeviceDetached]: both methods must clear the same fields.
     *
     * **Deliberately excluded (each exclusion annotated below):**
     * - `onEvent(CoordinatorEvent.DeviceDetached)` — EXCLUDED: we are re-acquiring, not
     *   detaching. Dispatching DeviceDetached would surface a spurious "DAC disconnected"
     *   to the UI / error stream and end the scrobble session mid-flip. The reattach's
     *   DeviceAttached → [handleDeviceAttached] fully resets coordinator state on its own.
     * - `onDeviceCapabilitiesChanged(null)` — EXCLUDED: diagnostics are already cleared
     *   by `prepareUsbHandoff` on the flip-out leg (a direct
     *   `diagnosticsPublisher.clearDeviceCapabilities()` call); clearing again here is a no-op at best.
     */
    fun invalidateUsbIdentity() {
        currentDevice = null
        _connectedDeviceName.value = null
        manifestDialogExpected = false
        // Cancel any stale permission-poll job. Without this, a poll
        // job launched during a prior acquire could fire PermissionGranted into the new
        // reacquire at an unexpected moment, causing a double-dispatch.
        permissionPollJob?.cancel()
        permissionPollJob = null
        // Route through setProfiles so _profilesPresent falls to false.
        // This is load-bearing: the rising edge on the subsequent rescan is what triggers
        // dispatchHvcFirstAttach (HVC setpoint re-push) and dispatchOnProfilesReady
        // (auto-resume). Without this drop, profilesPresent stays true and no rising edge
        // fires.
        setProfiles(emptyList())
        currentSpec = null
        currentScannerResult = null
        // Mirror null to the hvcVolumeRange flow.
        _hvcVolumeRange.value = null
        currentDsdProfile = null
    }


    /**
     * Execute the USB permission request flow. If permission is already held, fires
     * [CoordinatorEvent.PermissionGranted] immediately. Otherwise, if a manifest dialog
     * is expected (hot-plug), polls [UsbManager.hasPermission] for up to 5 seconds before
     * falling back to an explicit [requestPermissionExplicit] dialog.
     */
    fun executeRequestPermission() {
        val device = currentDevice ?: return

        if (usbManager.hasPermission(device)) {
            manifestDialogExpected = false
            onEvent(CoordinatorEvent.PermissionGranted)
            return
        }

        if (manifestDialogExpected) {
            // Hot-plug: the manifest association dialog ("Always open with this app?")
            // is likely showing. Poll hasPermission() to detect when the user grants
            // via that dialog. If the user dismisses it or it times out, fall back
            // to our explicit requestPermission() dialog.
            manifestDialogExpected = false
            permissionPollJob?.cancel()
            permissionPollJob = scope.launch {
                Log.d(TAG, "Deferring permission request — manifest dialog expected")
                repeat(10) { // Poll every 500ms for 5 seconds
                    delay(500)
                    val dev = currentDevice ?: return@launch
                    if (usbManager.hasPermission(dev)) {
                        Log.i(TAG, "Permission granted via manifest dialog")
                        onEvent(CoordinatorEvent.PermissionGranted)
                        return@launch
                    }
                }
                // Manifest dialog was dismissed or didn't appear — fallback
                Log.i(TAG, "Manifest dialog timeout — falling back to explicit permission request")
                val dev = currentDevice ?: return@launch
                requestPermissionExplicit(dev)
            }
            return
        }

        // Cold-start or no manifest dialog — request immediately
        requestPermissionExplicit(device)
    }

    private fun requestPermissionExplicit(device: UsbDevice) {
        // FLAG_MUTABLE required: USB permission broadcast delivers UsbDevice extra
        // via PendingIntent.send() fillIn. FLAG_IMMUTABLE would silently drop
        // EXTRA_PERMISSION_GRANTED, breaking the permission callback.
        // Explicit intent (setPackage) required: Android 14+ (API 34) disallows
        // FLAG_MUTABLE PendingIntents with implicit intents.
        val permIntent = Intent(ACTION_USB_PERMISSION).apply {
            setPackage(appContext.packageName)
        }
        val pi = PendingIntent.getBroadcast(
            appContext, 0,
            permIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
        )
        usbManager.requestPermission(device, pi)
    }


    /**
     * Open the USB connection and run [DescriptorScanner] to build capability profiles.
     *
     * Single-flight: cancels any in-progress scan before launching a new one.
     *
     * Awaits:
     * 1. Prior session teardown ([currentTrialJob]) — opening a new connection while URBs are
     *    pending can crash the kernel USB driver.
     * 2. Deferred connection close ([deferredCloseJob]) — defense-in-depth against fd leaks.
     *
     * On success dispatches [CoordinatorEvent.ScanCompleted].
     * On failure dispatches [CoordinatorEvent.ScanFailed].
     */
    fun executeOpenConnectionAndScan() {
        val device = currentDevice ?: return

        scanJob?.cancel()
        scanJob = scope.launch(Dispatchers.IO) {
            // Wait for any prior session to fully terminate before opening a new
            // USB connection. The old session's finally block must finish halting
            // native isochronous URBs and releasing interfaces.
            val priorJob = currentTrialJob()
            if (priorJob != null && priorJob.isActive) {
                Log.i(TAG, "Waiting for prior session teardown before opening new connection")
                try { priorJob.join() } catch (_: Exception) { }
                Log.i(TAG, "Prior session teardown complete")
            }

            // Await deferred connection close.
            val priorCloseJob = deferredCloseJob
            if (priorCloseJob != null && priorCloseJob.isActive) {
                Log.i(TAG, "Waiting for deferred connection close before opening new connection")
                try {
                    withTimeoutOrNull(5000L) { priorCloseJob.join() }
                        ?: Log.w(TAG, "Deferred close did not complete within 5s — proceeding")
                } catch (_: Exception) { }
            }

            try {
                val connection = usbManager.openDevice(device)
                    ?: throw IllegalStateException("Failed to open USB device")
                currentConnection = connection

                val scannerResult = DescriptorScanner.scan(device, connection, appContext, runOnAc = this@UsbConnectionManager)
                val allProfiles = scannerResult.profiles
                val scanLog = scannerResult.logLines

                val quirkProfile = if (allProfiles.isNotEmpty()) {
                    val first = allProfiles[0]
                    com.voxmachinaaudio.player.audio.device.DeviceQuirkRegistry
                        .profileFor(first.vendorId, first.productId)
                } else {
                    com.voxmachinaaudio.player.audio.device.DeviceQuirkRegistry.DEFAULT
                }

                // DSD capability inference from PCM profiles.
                val dsdProfile = com.voxmachinaaudio.player.audio.dsd.DsdCapabilityScanner.scan(allProfiles)
                if (dsdProfile.hasDsdSupport || dsdProfile.withheldNativeRates.isNotEmpty()) {
                    Log.i(
                        TAG,
                        "DSD: native=${dsdProfile.nativeDsdRates}, doP=${dsdProfile.dopCapableRates}, " +
                            "withheld=${dsdProfile.withheldNativeRates}",
                    )
                }

                // Scan-time classify probes device capability — always WIDE: the classifier's own probe policy,
                // not the listener's (whose default is Source Matching); it carries no scan baseline, so the Wide
                // stereo rule does not act here (Chosen Measure CI-4).
                // BIT_PERFECT requires sourceFormat (unavailable at scan time) and
                // would reject unconditionally, leaving currentSpec null.
                // Policy is applied at session assembly when source format is known.
                // Smart probe: use a real alt's truth, not hardcoded 48kHz/stereo.
                val probeProfile = allProfiles
                    .filter { it.alternateSetting !in quirkProfile.blacklistedAlternateSettings }
                    .firstOrNull()
                val probeRate = probeProfile?.let {
                    ProbeRatePicker.pick(it.sampleRates, it.continuousRange)
                } ?: 48000
                val probeChannels = probeProfile?.channelCount?.takeIf { it > 0 } ?: 2
                val regimeSelection = RegimeClassifier.classify(
                    profiles = allProfiles,
                    requestedSampleRateHz = probeRate,
                    requestedChannelCount = probeChannels,
                    policy = FidelityPolicy.WIDE,
                    quirkProfile = quirkProfile,
                )

                val spec: StreamSpec? = when (regimeSelection) {
                    is RegimeSelection.Selected -> regimeSelection.streamSpec
                    is RegimeSelection.Rejected -> null
                }

                val profiles = allProfiles.filter {
                    it.alternateSetting !in quirkProfile.blacklistedAlternateSettings
                }

                currentRegimeSelection = regimeSelection
                // Route through setProfiles so _profilesPresent rises to true
                // AFTER currentProfiles is assigned. Ordering is load-bearing.
                setProfiles(profiles)
                currentSpec = spec
                currentScanLog = scanLog
                currentScannerResult = scannerResult
                // Publish the DAC-reported range AFTER currentScannerResult is assigned
                // so flow observers always see a consistent snapshot.
                _hvcVolumeRange.value = scannerResult.hvcVolumeRange
                currentDsdProfile = dsdProfile

                _profileTable.value = buildProfileTable(profiles)
                _chosenSpecText.value = when (regimeSelection) {
                    is RegimeSelection.Selected -> formatSpec(regimeSelection.streamSpec)
                    is RegimeSelection.Rejected -> "Regime rejected: ${regimeSelection.reason.name}"
                }
                _scannerLog.value = scanLog

                // Publish device diagnostics at scan completion.
                // The spec's whole identity, not its alt number alone.
                val publishProfile = spec?.let { profileFor(it, profiles) } ?: profiles.firstOrNull()
                if (publishProfile != null) {
                    onDeviceCapabilitiesChanged(
                        buildDeviceDiagnostics(publishProfile, scanLog, regimeSelection)
                    )
                }

                onEvent(CoordinatorEvent.ScanCompleted(profiles, spec))
            } catch (e: Exception) {
                VoxLog.e(TAG, "Scan failed", e)
                onEvent(CoordinatorEvent.ScanFailed(e.message ?: "Unknown scan error"))
            }
        }
    }


    /**
     * Close the USB connection, deferring the fd close until [currentTrialJob] completes
     * if a session is still active. Closing the fd while URBs are pending can crash the
     * kernel USB driver (phone restart) — this deferred pattern is the sole safe path.
     *
     * Cancels any in-flight [scanJob] first.
     * Tracks [deferredCloseJob] for join in shutdown.
     */
    fun executeCloseConnection() {
        // Cancel in-flight scan if device detaches during scan.
        scanJob?.cancel()
        scanJob = null

        val jobToAwait = currentTrialJob()
        val connToClose = currentConnection
        currentConnection = null

        if (jobToAwait != null && jobToAwait.isActive && connToClose != null) {
            // Track deferred close for join in shutdown.
            deferredCloseJob = scope.launch(Dispatchers.IO) {
                try {
                    jobToAwait.join()
                } catch (_: Exception) { }
                Log.d(TAG, "Deferred connection close — trialJob finished")
                connToClose.close()
            }
        } else {
            connToClose?.close()
        }
    }

    /**
     * Variant of [executeCloseConnection] that returns an awaitable [Job].
     *
     * Performs the same close sequence as [executeCloseConnection] (scan cancel, deferred
     * fd-close if a trial job is running) and returns a [Job] the caller can [Job.join] to
     * confirm the Kotlin fd-close has completed.
     *
     * The flip FSM calls this and joins the returned Job before
     * advancing `owner` to `None`. Running under `NonCancellable` at the call site ensures
     * the fd-close reaches the kernel even if the outer coroutine is cancelled mid-flip.
     *
     * **Not a replacement for [executeCloseConnection]** on the detach / shutdown paths —
     * those callers do not need (or want) to suspend; only the flip FSM uses this variant.
     */
    fun executeCloseConnectionAwaitable(): Job {
        scanJob?.cancel()
        scanJob = null

        val jobToAwait = currentTrialJob()
        val connToClose = currentConnection
        currentConnection = null

        val closeJob: Job = if (jobToAwait != null && jobToAwait.isActive && connToClose != null) {
            scope.launch(Dispatchers.IO) {
                try {
                    jobToAwait.join()
                } catch (_: Exception) { }
                Log.d(TAG, "Awaitable deferred connection close — trialJob finished")
                connToClose.close()
            }
        } else {
            connToClose?.close()
            // Connection was already idle — return a pre-completed Job so the caller
            // can join() without suspending.
            kotlinx.coroutines.CompletableDeferred(Unit)
        }
        deferredCloseJob = closeJob
        return closeJob
    }


    /**
     * A device is a True Cantor if it owns ≥1 AudioStreaming altsetting
     * with an isochronous OUT endpoint. AudioControl-only interfaces
     * (hub buttons, mixer-only HID-audio shells) are rejected here.
     *
     * Pure function — no [android.hardware.usb.UsbDeviceConnection] required;
     * safe to call pre-permission from [refreshDevice], [findAudioDevice], and
     * [onDeviceAttached].
     */
    private fun UsbDevice.isTrueCantor(): Boolean {
        for (i in 0 until interfaceCount) {
            val itf = getInterface(i)
            if (itf.interfaceClass != UsbConstants.USB_CLASS_AUDIO) continue
            if (itf.interfaceSubclass != USB_SUBCLASS_AUDIOSTREAMING) continue
            for (e in 0 until itf.endpointCount) {
                val ep = itf.getEndpoint(e)
                val isIso = (ep.type == UsbConstants.USB_ENDPOINT_XFER_ISOC)
                val isOut = (ep.direction == UsbConstants.USB_DIR_OUT)
                if (isIso && isOut) return true
            }
        }
        return false
    }

    /**
     * Surface-level Cantor descriptor signal — a tuple, NOT a scalar.
     *
     * Two distinct signals are returned and compared lexicographically by [findAudioDevice]:
     *   - first  = qualifyingAltCount: number of [android.hardware.usb.UsbInterface] entries
     *     with interfaceClass == USB_CLASS_AUDIO AND interfaceSubclass == AUDIOSTREAMING
     *     AND ≥1 iso OUT endpoint (interfaces that would themselves pass [isTrueCantor]).
     *     Zero-bandwidth alt 0 with no iso OUT does NOT count.
     *   - second = sumIsoOutMaxPacketSize: sum of [android.hardware.usb.UsbEndpoint.getMaxPacketSize]
     *     across all iso OUT endpoints on qualifying alts.
     *
     * **Why a tuple, not a packed Int.** UAC2 high-speed iso OUT endpoints can carry
     * maxPacketSize up to ~3072 bytes (high-bandwidth 2-bit multiplier × 1024). A single
     * hi-res alt's packet contribution can therefore exceed any modest fixed multiplier
     * intended to dominate alt count, allowing a fewer-alt + bigger-packet device to
     * out-rank a more-alt + smaller-packet device contrary to the primary heuristic.
     * Lexicographic tuple comparison enforces the alt-count-dominant ordering exactly.
     */
    private fun UsbDevice.cantorAltCount(): Int {
        var count = 0
        for (i in 0 until interfaceCount) {
            val itf = getInterface(i)
            if (itf.interfaceClass != UsbConstants.USB_CLASS_AUDIO) continue
            if (itf.interfaceSubclass != USB_SUBCLASS_AUDIOSTREAMING) continue
            for (e in 0 until itf.endpointCount) {
                val ep = itf.getEndpoint(e)
                if (ep.type == UsbConstants.USB_ENDPOINT_XFER_ISOC &&
                    ep.direction == UsbConstants.USB_DIR_OUT
                ) { count++; break }
            }
        }
        return count
    }

    private fun UsbDevice.cantorPacketSum(): Int {
        var sum = 0
        for (i in 0 until interfaceCount) {
            val itf = getInterface(i)
            if (itf.interfaceClass != UsbConstants.USB_CLASS_AUDIO) continue
            if (itf.interfaceSubclass != USB_SUBCLASS_AUDIOSTREAMING) continue
            for (e in 0 until itf.endpointCount) {
                val ep = itf.getEndpoint(e)
                if (ep.type == UsbConstants.USB_ENDPOINT_XFER_ISOC &&
                    ep.direction == UsbConstants.USB_DIR_OUT
                ) sum += ep.maxPacketSize
            }
        }
        return sum
    }

    private fun findAudioDevice(mgr: UsbManager): UsbDevice? {
        val candidates = mgr.deviceList.values.filter { it.isTrueCantor() }
        if (candidates.isEmpty()) {
            // Component 4: log rejected set for diagnostics (name + interface-class summary).
            val rejected = mgr.deviceList.values
            if (rejected.isNotEmpty()) {
                rejected.forEach { device ->
                    val classes = (0 until device.interfaceCount)
                        .map { i -> "cls=0x${device.getInterface(i).interfaceClass.toString(16)}" +
                            "/sub=0x${device.getInterface(i).interfaceSubclass.toString(16)}" }
                        .joinToString()
                    Log.i(TAG, "findAudioDevice: rejected non-Cantor ${device.productName} [$classes]")
                }
            }
            return null
        }
        if (candidates.size == 1) return candidates.single()
        // Lexicographic selection: alt-count desc, packet-sum desc, productName-present desc,
        // deviceId asc. Each tier is a separate comparator stage; arithmetic packing is avoided
        // so a hi-res endpoint's maxPacketSize cannot bleed into the alt-count tier.
        return candidates.sortedWith(
            compareByDescending<UsbDevice> { it.cantorAltCount() }
                .thenByDescending { it.cantorPacketSum() }
                .thenByDescending { !it.productName.isNullOrBlank() }
                .thenBy { it.deviceId }
        ).first()
    }


    /**
     * Build [DeviceDiagnostics] from scan-time truth for [EngineDiagnosticsPublisher].
     * Uses current USB state fields — only valid after [executeOpenConnectionAndScan] completes.
     */
    fun buildDeviceDiagnostics(
        profile: DescriptorProfile,
        scanLog: List<String>,
        regimeSelection: RegimeSelection? = null,
    ): DeviceDiagnostics {
        // Snapshot all four @Volatile device-state fields at
        // builder entry. A concurrent USB detach between reads would otherwise yield a mixed-epoch
        // row (e.g., non-null device + null scanResult or stale quirkProfile). Use only locals
        // throughout — no subsequent reads of currentDevice / currentScannerResult /
        // currentProfiles / currentDsdProfile below this block.
        val device = currentDevice
        val scanResult = currentScannerResult
        val profiles = currentProfiles
        val dsdProfile = currentDsdProfile

        val audioSpecVersion = scanResult?.audioSpecVersion ?: 0
        val clockRangeQuerySucceeded = scanResult?.clockRangeQuerySucceeded ?: false

        val capabilities = dsdProfile?.let { dp ->
            DacCapabilities(
                dsdProfile = dp,
                descriptorProfiles = profiles,
            )
        }

        return DeviceDiagnostics(
            vendorId = device?.vendorId ?: 0,
            productId = device?.productId ?: 0,
            deviceName = device?.productName ?: device?.deviceName ?: "Unknown",
            audioSpecVersion = audioSpecVersion,
            altSettingCount = profiles.size,
            chosenAltSetting = profile.alternateSetting,
            chosenBitResolution = profile.bitResolution,
            endpointAddress = profile.endpointAddress,
            feedbackEndpointAddress = profile.feedbackEndpointAddress,
            feedbackMaxPacketSize = profile.feedbackMaxPacketSize,
            captureEndpointAddress = (profile.answering as? com.voxmachinaaudio.player.audio.AnsweringWitness.Source)?.inEndpointAddress ?: 0,
            syncType = profile.syncType,
            clockRangeQuerySucceeded = clockRangeQuerySucceeded,
            setCurSucceeded = false,
            discoveredSampleRates = profile.sampleRates,
            scanLog = scanLog,
            quirkProfile = scanResult?.quirkProfile
                ?: com.voxmachinaaudio.player.audio.device.DeviceQuirkRegistry.DEFAULT,
            quirksFromRegistry = scanResult?.quirksFromRegistry ?: false,
            regimeSelection = regimeSelection?.let { RegimeSelectionSnapshot.from(it) },
            usbSpeedClass = profile.usbSpeedClass,
            usbSpeedClassInferred = profile.usbSpeedClassInferred,
            dacCapabilities = capabilities,
            synchOverrideApplied = scanResult?.synchOverrideApplied ?: 0,
            synchOverrideRejected = scanResult?.synchOverrideRejected ?: 0,
            clockResolutionPath = profile.clockResolutionPath,
            hvcCapability = scanResult?.hvcCapability,
            hvcVolumeRange = scanResult?.hvcVolumeRange,
            hvcWitnessSource = scanResult?.hvcWitnessSource
                ?: com.voxmachinaaudio.player.audio.HvcWitnessSource.LIVE,
            featureUnitWitnesses = scanResult?.featureUnitWitnesses ?: emptyList(),
            // Dossier-only identity rows. `profile` is the one the
            // caller bound: at scan completion, the whole-key lookup `profileFor` by
            // `(endpointAddress, alternateSetting)` (the first profile when there is no spec); the
            // census reads the same `profiles` snapshot as the rest.
            duplicateAltNumbers = duplicateAltNumbersOf(profiles),
            boundInterfaceNumber = profile.interfaceNumber,
            boundAlternateSetting = profile.alternateSetting,
            boundEndpointAddress = profile.endpointAddress,
            boundEndpointSamplingFreqControl = profile.endpointSamplingFreqControl,
            boundTerminalType = profile.terminalType,
        )
    }

    private fun buildProfileTable(profiles: List<DescriptorProfile>): String {
        if (profiles.isEmpty()) return "No profiles found."
        val sb = StringBuilder()
        for (p in profiles) {
            sb.appendLine("Alt ${p.alternateSetting}: ep=0x${p.endpointAddress.toString(16)} " +
                "fb=0x${p.feedbackEndpointAddress.toString(16)} " +
                "fbMaxPkt=${p.feedbackMaxPacketSize} " +
                "sync=${p.syncType} ch=${p.channelCount} " +
                "sub=${p.subslotSize} bit=${p.bitResolution} " +
                "maxPkt=${p.maxPacketSize} interval=${p.endpointInterval} " +
                "rates=${p.sampleRates.sorted()}")
        }
        return sb.toString().trimEnd()
    }

    private fun formatSpec(spec: StreamSpec): String {
        return "rate=${spec.sampleRateHz} ch=${spec.channelCount} " +
            "sub=${spec.subslotSize} bit=${spec.bitResolution} " +
            "fmt=${spec.payloadFormat} ep=0x${spec.endpointAddress.toString(16)} " +
            "fb=0x${spec.feedbackEndpointAddress.toString(16)} " +
            "fbMaxPkt=${spec.feedbackMaxPacketSize} " +
            "sync=${spec.syncType} maxPkt=${spec.maxPacketSize}"
    }

    /** Explicit scope cancellation, in cancellation order. */
    fun shutdown() {
        scanJob?.cancel()
        permissionPollJob?.cancel()
        // deferredCloseJob intentionally NOT cancelled — it must complete to
        // close the USB connection fd. Cancelling it would leak the fd.
        scope.cancel()
        // Shut the AC-control thread down. Any
        // claim submitted after this point sees RejectedExecutionException at
        // runOnAc's submit() and resolves to a silent benign no-op rather
        // than a surfaced error.
        acControlThread.shutdown()
    }
}
