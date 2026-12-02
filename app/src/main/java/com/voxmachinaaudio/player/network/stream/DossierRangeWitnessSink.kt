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
import com.voxmachinaaudio.player.data.db.ServerLane
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Production, lane-agnostic factory for [NetworkInputStream.RangeWitnessSink].
 * See [NetworkInputStream]'s own `rangeWitnessSink` constructor parameter KDoc for
 * the seam this closes.
 *
 * **Generalizable, not a point solution.** Nothing here is Jellyfin-specific —
 * [lane]/[endpointClass]/[serverVersionOrBuild] are all caller-supplied, so
 * this SAME factory is the correct call for any future lane/endpoint that
 * wants Range-support attestation (Subsonic's own `stream`/`download`
 * endpoints included), not a Jellyfin-only helper. The Jellyfin lane is the
 * first CALLER, not a hardcoded assumption baked into
 * the factory itself.
 *
 * **Room writes NEVER on the stream thread.** [scope] receives the actual
 * [ServerEndpointDossierDao.recordWitness] suspend call via
 * [kotlinx.coroutines.launch] — the returned [NetworkInputStream.RangeWitnessSink]'s
 * `onRangeWitness` itself returns immediately, fulfilling
 * [NetworkInputStream]'s own "MUST NOT block or perform I/O on the calling
 * thread" contract. A caller should supply a scope whose lifetime at least
 * covers the streaming session (e.g. the same scope the stream's owning
 * session already uses for other fire-and-forget work) — a witness write
 * racing session teardown is harmless (Room simply persists a verdict for a
 * session that has already ended; [ServerEndpointDossierDao.recordWitness]'s
 * own contract is an idempotent-shaped upsert, not a per-session resource).
 *
 * **Re-attestation on `serverVersionOrBuild` change is automatic, not a
 * separate code path.** [ServerEndpointDossierDao.recordWitness]'s own KDoc:
 * "[ServerEndpointDossierEntity.serverVersionOrBuild] ... [is] overwritten to
 * the freshest witness's values on every call" — so a caller that re-reads
 * [serverVersionOrBuild] fresh on every invocation (rather than capturing it
 * once at factory-construction time) gets re-attestation for free the moment
 * the server's self-reported version changes between witnesses. [serverVersionOrBuild]
 * is therefore a `() -> String?` supplier, not a plain `String?` value,
 * specifically so a long-lived [NetworkInputStream] session (open once,
 * seek/reconnect many times) re-reads the CURRENT version on every witness
 * rather than freezing whatever the server reported at stream-open time.
 *
 * @param dao The dossier DAO to write through.
 * @param scope Coroutine scope the write is dispatched onto — never the
 *   calling (stream) thread.
 * @param serverId The enrolled server this witness belongs to.
 * @param lane Denormalized onto the row per [com.voxmachinaaudio.player.data.db.ServerEndpointDossierEntity.lane]'s
 *   own KDoc.
 * @param endpointClass The dossier row key's second half — e.g.
 *   [com.voxmachinaaudio.player.network.jellyfin.JellyfinLibrarySource.ENDPOINT_CLASS_STREAM].
 * @param serverVersionOrBuild Supplier for the server's current self-reported
 *   version/build string, re-read fresh on every witness — see class KDoc
 *   "Re-attestation". A `suspend` supplier, deliberately: it is invoked
 *   inside the [scope]-launched write coroutine (never on the stream
 *   thread), so a caller may read the dossier's own persisted auth-row
 *   version (a Room read) directly — see
 *   [com.voxmachinaaudio.player.engine.workflow.AndroidPlaybackSourceResolver]'s
 *   `buildJellyfinRangeWitnessSink`, the production wire.
 * @param clock Injectable for tests — production default is the real wall
 *   clock, mirroring the house idiom
 *   ([com.voxmachinaaudio.player.network.jellyfin.JellyfinPlaySessionReporter]'s
 *   own `clock` constructor parameter).
 */
internal fun dossierRangeWitnessSink(
    dao: ServerEndpointDossierDao,
    scope: CoroutineScope,
    serverId: String,
    lane: ServerLane,
    endpointClass: String,
    serverVersionOrBuild: suspend () -> String? = { null },
    clock: () -> Long = System::currentTimeMillis,
): NetworkInputStream.RangeWitnessSink =
    NetworkInputStream.RangeWitnessSink { rangeSupported, attestationSource ->
        scope.launch {
            dao.recordWitness(
                serverId = serverId,
                lane = lane,
                endpointClass = endpointClass,
                serverVersionOrBuild = serverVersionOrBuild(),
                rangeSupported = rangeSupported,
                attestationSource = attestationSource,
                attestedAtMs = clock(),
            )
        }
    }
