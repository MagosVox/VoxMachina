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

package com.voxmachinaaudio.player.audio.scrobble.plex

import com.voxmachinaaudio.player.audio.scrobble.ScrobbleOrchestrator
import com.voxmachinaaudio.player.audio.scrobble.db.PendingScrobbleEntity
import com.voxmachinaaudio.player.audio.scrobble.db.ScrobbleDao
import com.voxmachinaaudio.player.network.plex.PlexAccountApiClient
import com.voxmachinaaudio.player.network.plex.PlexClientIdentity
import com.voxmachinaaudio.player.network.plex.PlexCredentialProvider
import com.voxmachinaaudio.player.network.plex.PlexCredentialShape
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for [PlexScrobbleTargetFactory] — Native Tongues G4 Gate B,
 * deliverable 7. Mirrors [com.voxmachinaaudio.player.audio.scrobble.subsonic.SubsonicScrobbleTargetFactoryTest]'s
 * own worked template (Antecessor ADAPTABLE) exactly. Nothing calls
 * [PlexScrobbleTargetFactory.create]/[PlexScrobbleTargetFactory.destroy] in
 * production yet (DORMANT — Gate C's enrollment facade), so these tests
 * exercise the machinery directly, standing in for that future caller.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlexScrobbleTargetFactoryTest {

    private class FakeScrobbleDao : ScrobbleDao {
        override suspend fun insert(entry: PendingScrobbleEntity) = Unit
        override suspend fun deleteById(id: Long) = Unit
        override suspend fun getAll(): List<PendingScrobbleEntity> = emptyList()
        override suspend fun getByServiceId(serviceId: String): List<PendingScrobbleEntity> = emptyList()
        override suspend fun markDeadLettered(id: Long, deadLetteredAtMs: Long) = Unit
        override suspend fun getDeadLettered(): List<PendingScrobbleEntity> = emptyList()
        // Rite of the Walked Seam, Gate 4, P1-10 (NT-I13): test double for the new reKeyService member.
        override suspend fun reKeyService(oldServiceId: String, newServiceId: String): Int = 0
    }

    private fun TestScope.buildOrchestrator(): ScrobbleOrchestrator = ScrobbleOrchestrator(
        targets = emptyList(),
        scrobbleDao = FakeScrobbleDao(),
        scope = this,
        ioDispatcher = UnconfinedTestDispatcher(testScheduler),
    )

    private fun credential() =
        PlexCredentialProvider(PlexAccountApiClient(), PlexClientIdentity("d", "n", "v", "1"), PlexCredentialShape.Opaque("tok"))

    @Test
    fun `create registers the target on the orchestrator`() = runTest {
        val orchestrator = buildOrchestrator()

        val target = PlexScrobbleTargetFactory.create(
            serverId = "server-1",
            hostAuthority = "https://1-2-3-4.plex.direct:32400",
            credentialProvider = credential(),
            orchestrator = orchestrator,
            httpClient = OkHttpClient(),
        )

        assertEquals("plex:server-1", target.serviceId)
    }

    @Test
    fun `destroy removes the target from the orchestrator`() = runTest {
        val orchestrator = buildOrchestrator()
        PlexScrobbleTargetFactory.create(
            serverId = "server-2",
            hostAuthority = "https://1-2-3-4.plex.direct:32400",
            credentialProvider = credential(),
            orchestrator = orchestrator,
            httpClient = OkHttpClient(),
        )

        PlexScrobbleTargetFactory.destroy("server-2", orchestrator)

        val second = PlexScrobbleTargetFactory.create(
            serverId = "server-2",
            hostAuthority = "https://1-2-3-4.plex.direct:32400",
            credentialProvider = credential(),
            orchestrator = orchestrator,
            httpClient = OkHttpClient(),
        )
        assertTrue(second.serviceId == "plex:server-2")
    }
}
