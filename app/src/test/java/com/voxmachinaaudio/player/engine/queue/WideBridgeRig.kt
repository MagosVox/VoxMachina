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

package com.voxmachinaaudio.player.engine.queue

import com.voxmachinaaudio.player.audio.ScannerResult
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.diagnostics.EngineDiagnosticsPublisher
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo
import com.voxmachinaaudio.player.common.WideOutputTarget
import com.voxmachinaaudio.player.engine.regime.RegimeSelection
import com.voxmachinaaudio.player.engine.session.WideDispatcherShell
import com.voxmachinaaudio.player.engine.session.fillUnstubbedSeams
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import kotlinx.coroutines.CoroutineScope

/**
 * The bridge half of the Wide production-path rigs: an Unsafe-allocated [QueueEventBridge] whose engine cells are the
 * SAME cells as a [WideDispatcherShell]'s, so a real cold start publishes where the real dispatcher reads. Every
 * unstubbed seam throws by name. DECLARED fake (TA3): the allocated bridge and its seam lambdas.
 */
internal object WideBridgeRig {
    fun bridgeOver(
        s: WideDispatcherShell,
        scope: CoroutineScope,
        chosen: WideOutputTarget,
        onSelectionWrite: (RegimeSelection?) -> Unit = {},
        onOverrideWrite: (StreamSpec?) -> Unit = {},
        refusedRates: () -> Set<Int> = { s.usb.provisionalRejectedRates },
        appContext: android.content.Context? = null,
    ): QueueEventBridge {
        val bridge = ModulatedBuilderHarness.wideShell(chosen)
        fillUnstubbedSeams(bridge, QueueEventBridge::class.java)
        fun set(name: String, value: Any?) =
            QueueEventBridge::class.java.getDeclaredField(name).also { it.isAccessible = true }.set(bridge, value)
        val manager = QueueManager(listOf(OneFilePlaybackRequest(id = 1, uriString = "file:///a.dsf", displayName = "A")))
        set("scope", scope)
        if (appContext != null) set("appContext", appContext)
        set("diagnosticsPublisher", EngineDiagnosticsPublisher())
        set("queueManager", manager)
        set("queueCoordinator", PlaybackQueueCoordinator(manager))
        set("queueLock", Any())
        set("activePrewarmedPayload", java.util.concurrent.atomic.AtomicReference<com.voxmachinaaudio.player.engine.session.SessionPayload?>(null))
        set("getWideOutputTargetLive", { s.live })
        set("setPendingStartSeekFrame", { _: Long? -> })
        set("setPendingStartSeekPositionMs", { _: Long? -> })
        set("getTrialJob", { null as kotlinx.coroutines.Job? })
        set("getCurrentSpec", { s.usb.currentSpec })
        set("getDigitalVolumeEnabledLive", { s.dvEnabled })
        set("setActiveTrackUriString", { _: String? -> })
        set("setActiveTrackServerId", { _: String? -> })
        set("setActiveTrackMimeType", { _: String? -> })
        set("setActiveTrackServerDeclaredTranscode", { _: Boolean -> })
        set("setActiveDsdStreamInfo", { _: DsdStreamInfo? -> })
        set("getActiveFidelityPolicy", { s.policy })
        set("getCurrentScannerResult", { null as ScannerResult? })
        set("getCurrentProfiles", { s.profiles })
        set("getCurrentDsdProfile", { s.dsdProfile })
        set("getDsdTransportOverrideLive", { s.dsdOverride })
        set("getModulatedTargetDsdRateEffective", { _: Int? -> null as DsdRate? })
        set("getResamplerFilterMode", { com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode.MATHEMATICAL })
        set("getProvisionalRejectedRates", refusedRates)
        set("getCurrentRegimeSelection", { s.regime })
        set("setCurrentRegimeSelection", { r: RegimeSelection? -> s.regime = r; onSelectionWrite(r) })
        set("setSessionOverrideSpec", { o: StreamSpec? -> s.overrideSpec = o; onOverrideWrite(o) })
        set("getSessionOverrideSpec", { s.overrideSpec })
        set("dispatchCoordinatorEvent", { _: com.voxmachinaaudio.player.engine.coordinator.CoordinatorEvent -> })
        return bridge
    }
}
