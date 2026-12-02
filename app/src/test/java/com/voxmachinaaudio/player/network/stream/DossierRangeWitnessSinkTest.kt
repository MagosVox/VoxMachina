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

package com.voxmachinaaudio.player.network.stream

import com.voxmachinaaudio.player.data.db.AttestationSource
import com.voxmachinaaudio.player.data.db.ServerEndpointDossierDao
import com.voxmachinaaudio.player.data.db.ServerEndpointDossierEntity
import com.voxmachinaaudio.player.data.db.ServerLane
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Unit tests for [dossierRangeWitnessSink] — the production factory closing
 * the [NetworkInputStream.RangeWitnessSink] seam onto a real
 * [ServerEndpointDossierDao]. See [NetworkInputStreamRangeWitnessTest] for
 * seam-placement coverage; this file exercises the factory's own scope
 * hand-off and re-attestation-on-version-change behavior.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DossierRangeWitnessSinkTest {

    /** Minimal in-memory fake — the only method under test is [recordWitness]. */
    private class FakeServerEndpointDossierDao : ServerEndpointDossierDao {
        val recordedCalls = mutableListOf<ServerEndpointDossierEntity>()

        override suspend fun recordWitness(
            serverId: String,
            lane: ServerLane,
            endpointClass: String,
            serverVersionOrBuild: String?,
            rangeSupported: Boolean?,
            attestationSource: AttestationSource,
            attestedAtMs: Long,
            negotiatedScheme: String?,
        ) {
            recordedCalls.add(
                ServerEndpointDossierEntity(
                    serverId = serverId,
                    lane = lane,
                    endpointClass = endpointClass,
                    serverVersionOrBuild = serverVersionOrBuild,
                    rangeSupported = rangeSupported,
                    attestationSource = attestationSource,
                    lastAttestedAtMs = attestedAtMs,
                    witnessCount = recordedCalls.count { it.serverId == serverId && it.endpointClass == endpointClass } + 1,
                    negotiatedScheme = negotiatedScheme,
                ),
            )
        }

        override suspend fun touchExisting(
            serverId: String,
            endpointClass: String,
            lane: ServerLane,
            serverVersionOrBuild: String?,
            rangeSupported: Boolean?,
            attestationSource: AttestationSource,
            attestedAtMs: Long,
            negotiatedScheme: String?,
        ): Int = throw UnsupportedOperationException("not used by this fake — recordWitness is overridden directly")

        override suspend fun insertIfAbsent(entity: ServerEndpointDossierEntity) =
            throw UnsupportedOperationException("not used by this fake — recordWitness is overridden directly")

        override suspend fun byKey(serverId: String, endpointClass: String): ServerEndpointDossierEntity? =
            recordedCalls.lastOrNull { it.serverId == serverId && it.endpointClass == endpointClass }

        override suspend fun allForServer(serverId: String): List<ServerEndpointDossierEntity> =
            recordedCalls.filter { it.serverId == serverId }

        override suspend fun deleteForServer(serverId: String) {
            recordedCalls.removeAll { it.serverId == serverId }
        }

        override suspend fun deleteForEndpoint(serverId: String, endpointClass: String) {
            recordedCalls.removeAll { it.serverId == serverId && it.endpointClass == endpointClass }
        }
    }

    @Test
    fun `onRangeWitness hands off to the scope -- dao is untouched until the coroutine runs`() = runTest(
        UnconfinedTestDispatcher(),
    ) {
        val dao = FakeServerEndpointDossierDao()
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
        val sink = dossierRangeWitnessSink(
            dao = dao,
            scope = scope,
            serverId = "jf-1",
            lane = ServerLane.JELLYFIN,
            endpointClass = "jellyfin-stream",
            serverVersionOrBuild = { "10.11.0" },
            clock = { 1_000L },
        )

        sink.onRangeWitness(true, AttestationSource.LIVE_PROBE)
        advanceUntilIdle()

        assertEquals(1, dao.recordedCalls.size)
        val row = dao.recordedCalls[0]
        assertEquals("jf-1", row.serverId)
        assertEquals(ServerLane.JELLYFIN, row.lane)
        assertEquals("jellyfin-stream", row.endpointClass)
        assertEquals("10.11.0", row.serverVersionOrBuild)
        assertEquals(true, row.rangeSupported)
        assertEquals(AttestationSource.LIVE_PROBE, row.attestationSource)
        assertEquals(1_000L, row.lastAttestedAtMs)
        assertNull(
            "negotiatedScheme is a Subsonic-auth-only column -- never written by a Range witness",
            row.negotiatedScheme,
        )

        scope.cancel()
    }

    @Test
    fun `serverVersionOrBuild is re-read fresh on every witness -- re-attestation on version change`() = runTest(
        UnconfinedTestDispatcher(),
    ) {
        val dao = FakeServerEndpointDossierDao()
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
        var currentVersion = "10.10.0"
        val sink = dossierRangeWitnessSink(
            dao = dao,
            scope = scope,
            serverId = "jf-1",
            lane = ServerLane.JELLYFIN,
            endpointClass = "jellyfin-stream",
            serverVersionOrBuild = { currentVersion },
        )

        sink.onRangeWitness(true, AttestationSource.LIVE_PROBE)
        advanceUntilIdle()
        assertEquals("10.10.0", dao.recordedCalls[0].serverVersionOrBuild)

        // Server was upgraded between witnesses (a routine Docker image bump) --
        // the NEXT witness must carry the FRESH version, never the value
        // captured at factory-construction time.
        currentVersion = "10.11.0"
        sink.onRangeWitness(false, AttestationSource.INFERRED_200_FALLBACK)
        advanceUntilIdle()

        assertEquals(2, dao.recordedCalls.size)
        assertEquals("10.11.0", dao.recordedCalls[1].serverVersionOrBuild)

        scope.cancel()
    }

    @Test
    fun `default serverVersionOrBuild supplier is null -- a caller with no version signal is honest, not a crash`() = runTest(
        UnconfinedTestDispatcher(),
    ) {
        val dao = FakeServerEndpointDossierDao()
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
        val sink = dossierRangeWitnessSink(
            dao = dao,
            scope = scope,
            serverId = "jf-1",
            lane = ServerLane.JELLYFIN,
            endpointClass = "jellyfin-stream",
        )

        sink.onRangeWitness(true, AttestationSource.LIVE_PROBE)
        advanceUntilIdle()

        assertNull(dao.recordedCalls[0].serverVersionOrBuild)

        scope.cancel()
    }
}
