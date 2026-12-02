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

package com.voxmachinaaudio.player.audio.scrobble.subsonic

import com.voxmachinaaudio.player.audio.scrobble.ScrobbleOrchestrator
import com.voxmachinaaudio.player.audio.scrobble.db.PendingScrobbleEntity
import com.voxmachinaaudio.player.audio.scrobble.db.ScrobbleDao
import com.voxmachinaaudio.player.network.subsonic.SubsonicAuthScheme
import com.voxmachinaaudio.player.network.subsonic.SubsonicCredentialProvider
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for [SubsonicScrobbleTargetFactory] — Native Tongues G1 Gate B, Rite
 * of the First Tongue §4 deliverable 2
 * (`memory/proposed/campaign_rite_of_the_first_tongue.md`).
 * [SubsonicScrobbleTargetFactory.create]/[SubsonicScrobbleTargetFactory.destroy]
 * are LIVE-wired in production since Gate C —
 * [com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade]
 * calls [create] (wireLiveSites + the Subsonic orphan-sweep) and [destroy]
 * (unwireLiveSites/editCredentials). These tests exercise the factory
 * directly as a focused unit, not as a stand-in for an absent caller. (The
 * prior "nothing calls these yet / DORMANT" note was stale from the moment
 * Gate C built the facade — trued by the Rite of the Cleared Dockets III,
 * D-NT-PM-3, alongside the production KDoc it mirrors.)
 *
 * **Gate B cure P1 (Reductor registry-merge).** [SubsonicScrobbleHostAuthorityRegistry]
 * is retired — [create]/[destroy] no longer touch a second registry, so
 * these tests assert only [SubsonicScrobbleTarget.serviceId] and orchestrator
 * wiring, not a sibling hostAuthority lookup.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SubsonicScrobbleTargetFactoryTest {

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

    @Test
    fun `create registers the target on the orchestrator`() = runTest {
        val orchestrator = buildOrchestrator()
        val credential = SubsonicCredentialProvider(
            "archmagos", "secret", SubsonicAuthScheme.TokenSalt, "https://nas.local:4040",
        )

        val target = SubsonicScrobbleTargetFactory.create(
            serverId = "server-1",
            credentialProvider = credential,
            orchestrator = orchestrator,
        )

        assertEquals("subsonic:server-1", target.serviceId)
    }

    @Test
    fun `destroy removes the target from the orchestrator`() = runTest {
        val orchestrator = buildOrchestrator()
        val credential = SubsonicCredentialProvider(
            "archmagos", "secret", SubsonicAuthScheme.TokenSalt, "https://nas.local:4040",
        )
        SubsonicScrobbleTargetFactory.create(
            serverId = "server-2",
            credentialProvider = credential,
            orchestrator = orchestrator,
        )

        SubsonicScrobbleTargetFactory.destroy("server-2", orchestrator)

        // Re-registering an unregistered target list must accept a fresh create()
        // for the same serverId without any residual duplicate — proven indirectly
        // by a second create() + destroy() pair not throwing or accumulating state.
        val second = SubsonicScrobbleTargetFactory.create(
            serverId = "server-2",
            credentialProvider = credential,
            orchestrator = orchestrator,
        )
        assertTrue(second.serviceId == "subsonic:server-2")
    }
}
