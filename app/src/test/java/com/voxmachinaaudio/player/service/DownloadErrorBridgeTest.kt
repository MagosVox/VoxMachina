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
import com.voxmachinaaudio.player.engine.ErrorCode
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

/**
 * Pins the [DownloadErrorBridge] contract — Risen Wire Gate 3 Veritas cure
 * (Ergonomicus P1): per-server E16 notification damping plus causal-context
 * threading (trackDisplayName) at the PlaybackService bridge.
 *
 * Damping contract: the FIRST MimeUnverifiable failure per server per service
 * lifetime produces an [com.voxmachinaaudio.player.engine.EngineError]; later
 * failures from the same server produce null (logged by the caller, never emitted).
 * A different server still emits. This is UI-notification policy only — refusal
 * semantics (§III.8) live upstream at NetworkDownloadStream and are untouched.
 */
class DownloadErrorBridgeTest {

    // ---------------------------------------------------------------------------
    // Fixtures
    // ---------------------------------------------------------------------------

    private fun newBridge(): DownloadErrorBridge {
        val counter = AtomicLong(1_000_000_000L)
        return DownloadErrorBridge(nextErrorId = counter::getAndIncrement)
    }

    private fun failedEvent(
        serverId: String? = "uuid:server-a",
        friendlyName: String? = "Music Vault",
        displayName: String = "Dawn.flac",
        reason: DownloadFailureReason = DownloadFailureReason.MimeUnverifiable(
            advertised = "audio/flac",
            serverFriendlyName = friendlyName,
        ),
    ): DownloadEvent.Failed = DownloadEvent.Failed(
        request = DownloadRequest(
            request = OneFilePlaybackRequest(
                uriString = "http://nas/$displayName",
                displayName = displayName,
                sourceServerId = serverId,
                sourceFriendlyName = friendlyName,
            ),
        ),
        reason = reason,
    )

    // ---------------------------------------------------------------------------
    // First failure per server emits — with causal context threaded
    // ---------------------------------------------------------------------------

    @Test
    fun `first MimeUnverifiable failure emits an E16 error carrying the track displayName`() {
        val bridge = newBridge()
        val error = bridge.bridge(failedEvent(displayName = "Dawn.flac"))

        assertNotNull("First failure per server must emit", error)
        assertEquals(ErrorCode.NETWORK_MIME_UNVERIFIABLE, error!!.code)
        val reason = error.downloadFailureReason
        assertTrue(reason is DownloadFailureReason.MimeUnverifiable)
        assertEquals(
            "Bridge must thread the failed request's displayName into the reason",
            "Dawn.flac",
            (reason as DownloadFailureReason.MimeUnverifiable).trackDisplayName,
        )
    }

    // ---------------------------------------------------------------------------
    // Damping: second failure same server emits nothing; different server still emits
    // ---------------------------------------------------------------------------

    @Test
    fun `second failure from the same server emits nothing`() {
        val bridge = newBridge()
        assertNotNull(bridge.bridge(failedEvent(serverId = "uuid:server-a", displayName = "Dawn.flac")))
        assertNull(
            "Second MimeUnverifiable failure from the same server must be damped",
            bridge.bridge(failedEvent(serverId = "uuid:server-a", displayName = "Noon.flac")),
        )
    }

    @Test
    fun `a different server still emits after the first is damped`() {
        val bridge = newBridge()
        assertNotNull(bridge.bridge(failedEvent(serverId = "uuid:server-a")))
        assertNull(bridge.bridge(failedEvent(serverId = "uuid:server-a")))

        val other = bridge.bridge(
            failedEvent(serverId = "uuid:server-b", friendlyName = "Second Vault"),
        )
        assertNotNull("A different server's first failure must still emit", other)
    }

    @Test
    fun `damping keys on sourceServerId falling back to friendlyName when id is absent`() {
        val bridge = newBridge()
        assertNotNull(bridge.bridge(failedEvent(serverId = null, friendlyName = "Music Vault")))
        assertNull(
            "With null sourceServerId, the friendlyName carries server identity for damping",
            bridge.bridge(failedEvent(serverId = null, friendlyName = "Music Vault")),
        )
        assertNotNull(
            "A different friendlyName is a different server",
            bridge.bridge(failedEvent(serverId = null, friendlyName = "Other Vault")),
        )
    }

    // ---------------------------------------------------------------------------
    // Cohort scope: only MimeUnverifiable failures bridge; other events pass through
    // ---------------------------------------------------------------------------

    @Test
    fun `non-MimeUnverifiable failures do not bridge`() {
        val bridge = newBridge()
        assertNull(
            bridge.bridge(
                failedEvent(
                    reason = DownloadFailureReason.TranscodingRejected(
                        advertised = "audio/flac",
                        observed = "audio/mpeg",
                    ),
                ),
            ),
        )
    }

    @Test
    fun `non-Failed events do not bridge`() {
        val bridge = newBridge()
        val request = failedEvent().request
        assertNull(bridge.bridge(DownloadEvent.Started(request)))
        assertNull(bridge.bridge(DownloadEvent.Completed(request, cachedUri = null)))
    }
}
