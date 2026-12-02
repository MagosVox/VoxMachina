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

import com.voxmachinaaudio.player.audio.source.network.DownloadFailureReason
import com.voxmachinaaudio.player.audio.source.network.userVisibleCopy
import com.voxmachinaaudio.player.engine.EngineError
import com.voxmachinaaudio.player.engine.ErrorCode

/**
 * Translates [DownloadEvent.Failed] fidelity-unverifiable refusals (E16,
 * [DownloadFailureReason.MimeUnverifiable]) into [EngineError]s for the VM-visible
 * error surface, with per-server notification damping: a queue played against
 * one misconfigured server would otherwise raise an
 * E16 dialog per track, repeating a lesson already taught.
 *
 * **Damping is UI-notification policy, NOT a fidelity or trust decision.** Every
 * MimeUnverifiable download is still refused at the
 * [com.voxmachinaaudio.player.audio.source.network.NetworkDownloadStream.open]
 * routing site — the refusal semantics are untouched; no
 * bytes of unverifiable fidelity ever reach the library. This class only decides
 * whether the user is SHOWN the E16 dialog again: the recovery action (cure the
 * server's firmware or MIME configuration) is identical for every track that server
 * serves, so the dialog is raised once per offending server per service lifetime;
 * later refusals from the same server are logged by the caller, not surfaced.
 *
 * **Server identity:** keyed on the failed request's
 * [com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest.sourceServerId]
 * (stable UPnP server UUID — the same key the coordinator dedupes and cancels on);
 * falls back to [DownloadFailureReason.MimeUnverifiable.serverFriendlyName], then to
 * a shared unknown-server bucket, when the id is absent.
 *
 * State is service-scoped: one instance per [PlaybackService] lifetime, so a service
 * restart re-arms notification. Caveat : an OS-driven
 * background kill is not a session boundary the USER perceives — the re-notification
 * after such a kill is a tolerated false repeat (cost: one modal), not a semantic
 * feature; the dialog copy discloses the once-per-server damping either way.
 *
 * Extracted as its own class (rather than inline collector logic) for direct JVM
 * testability — [DownloadErrorBridgeTest] pins the damping contract.
 *
 * @param nextErrorId Supplier of unique [EngineError.id]s — the service's
 *   `downloadErrorIdCounter` (1e9-based, see its KDoc for the collision analysis).
 */
internal class DownloadErrorBridge(
    private val nextErrorId: () -> Long,
) {

    /** Server keys already granted an E16 dialog this service lifetime. */
    private val notifiedServerKeys = mutableSetOf<String>()

    /**
     * Returns the [EngineError] to emit onto the download error surface for [event],
     * or null when nothing should be emitted:
     * - non-[DownloadEvent.Failed] events;
     * - failures other than [DownloadFailureReason.MimeUnverifiable] (they stay on
     *   the dormant archive surface until their own UI gate lands);
     * - MimeUnverifiable failures from a server already notified this service
     *   lifetime (damped — the refusal itself still occurred; only the repeat
     *   dialog is withheld).
     *
     * On the first failure per server the returned error's
     * [EngineError.downloadFailureReason] carries the failed request's
     * `displayName` as [DownloadFailureReason.MimeUnverifiable.trackDisplayName],
     * so the dialog can name the causal track (a delayed
     * encounter must read coherently).
     */
    fun bridge(event: DownloadEvent): EngineError? {
        if (event !is DownloadEvent.Failed) return null
        val reason = event.reason as? DownloadFailureReason.MimeUnverifiable ?: return null
        val serverKey = event.request.request.sourceServerId
            ?: reason.serverFriendlyName
            ?: UNKNOWN_SERVER_KEY
        if (!notifiedServerKeys.add(serverKey)) return null
        val namedReason = reason.copy(trackDisplayName = event.request.request.displayName)
        return EngineError(
            id = nextErrorId(),
            code = ErrorCode.NETWORK_MIME_UNVERIFIABLE,
            summary = "${namedReason.userVisibleCopy()} [${ErrorCode.NETWORK_MIME_UNVERIFIABLE}]",
            detail = namedReason.displayMessage(),
            downloadFailureReason = namedReason,
        )
    }

    private companion object {
        /** Fallback damping key when neither `sourceServerId` nor `friendlyName` is known. */
        const val UNKNOWN_SERVER_KEY = "<unknown-server>"
    }
}
