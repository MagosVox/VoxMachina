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

package com.voxmachinaaudio.player.data.db

/**
 * Minimal in-memory fake [ServerEndpointDossierDao] — shared test fixture,
 * extracted from [com.voxmachinaaudio.player.network.stream.DossierRangeWitnessSinkTest]'s
 * own private nested fake (Rite of the Compelled Raw needs an identical fake
 * across three new test files, so this is lifted to a shared, reusable
 * fixture rather than tripled — "build generalizable, not point solutions").
 * [recordWitness] is the only method under real test in any consumer;
 * [touchExisting]/[insertIfAbsent] are unreachable via [recordWitness]'s own
 * override here and throw if called directly.
 */
internal class FakeServerEndpointDossierDao : ServerEndpointDossierDao {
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
