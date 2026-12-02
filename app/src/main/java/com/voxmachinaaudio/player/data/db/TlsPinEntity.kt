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

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * One row per enrolled server that has ever survived a TOFU (Trust-On-First-
 * Use) pin decision — the durable half of the trust ladder's TLS trust split.
 * `MIGRATION_36_37` creates this table.
 *
 * **Keyed `serverId`, not `hostAuthority`.** [ServerEnrollmentEntity.serverId]
 * is the stable identity every sibling native-tongue table joins against
 * (class KDoc precedent: [ServerEndpointDossierEntity]); [hostAuthority] can
 * change under [ServerEnrollmentDao.updateHostAuthority] (a DDNS re-resolve,
 * an admin moving the box) without the pinned certificate identity changing
 * at all — keying by `serverId` means an authority-string edit never
 * orphans a pin.
 *
 * **Dual-mouth servers.** Two `serverId` rows CAN
 * share one `hostAuthority` (a single physical box exposing both a Subsonic
 * and a Jellyfin mouth); this table always carries one INDEPENDENT row per
 * `serverId` regardless. The trust-ladder's in-memory mirror
 * ([com.voxmachinaaudio.player.network.trust.TlsTrustLadderRegistry])
 * keys itself by `(bareHost, port)` — NOT by `hostAuthority`/host alone (keying
 * by bare host alone would silently collapse two DIFFERENT physical endpoints
 * at different ports on the same box, e.g. Subsonic on `:4533` and Jellyfin
 * on `:8096`, judging the second server's handshake against the first's
 * pin). Two rows on THIS table therefore resolve to ONE mirror entry only
 * when their `hostAuthority`s share BOTH host and port — a genuine single
 * physical TLS endpoint fronting two lanes (e.g. a reverse proxy) — in which
 * case the mirror keeps the pin value from whichever `serverId` first
 * claimed the slot (first-registration-wins bookkeeping; the pin VALUE is
 * identical either way since both rows describe the same certificate). Two
 * `serverId` rows at DIFFERENT ports never collide at the mirror at all —
 * this table itself takes no position on any of that and simply stores
 * whatever it is told to store, one row per `serverId`.
 *
 * **No row exists until first TOFU accept.** There is no "unknown,
 * pre-created" row — [TlsPinDao.recordOrConfirmPin] is an upsert that both
 * creates the row on first accept (rung 3, enroll-dialog explicit accept)
 * and updates it on every subsequent settings/enroll re-confirm (rung 4's
 * cure path — a Docker cert-regen or genuine key rotation the user
 * explicitly re-trusts). A `serverId` with no row here has never completed a
 * TOFU accept; the trust ladder's rung 3 (typed refusal, "no pin") is what a
 * network caller sees for it.
 *
 * **[spkiSha256] is the LEAF certificate's SPKI-SHA256, not a chain hash**
 * (leaf, not chain — the leaf IS the chain for self-signed). See
 * [com.voxmachinaaudio.player.network.trust.TlsFingerprint] for the
 * exact computation this column's value must match.
 *
 * **[firstSeenAtMs] never changes across a re-confirm.** It is the audit
 * trail answer to "when was this server first TOFU-pinned at all", even if
 * [spkiSha256] itself later rotates under an explicit re-confirm — the
 * SAME row is amended in place ([spkiSha256] updated,
 * [lastConfirmedAtMs] bumped), not replaced with a fresh row.
 * [lastConfirmedAtMs] is bumped on EVERY [TlsPinDao.recordOrConfirmPin] call
 * for this `serverId`, including a re-confirm of an unchanged fingerprint —
 * a future settings "re-verify trust" affordance reads
 * this column to show "last verified" freshness.
 *
 * [spkiSha256] is a public-key-derived fingerprint, not a secret —
 * see [com.voxmachinaaudio.player.network.trust.TlsFingerprint]'s own
 * KDoc for the "fingerprints are not credentials" distinction this
 * column's persistence relies on. No column on this table is
 * credential-bearing.
 */
@Entity(tableName = "tls_pin")
data class TlsPinEntity(
    @PrimaryKey val serverId: String,
    val spkiSha256: String,
    val firstSeenAtMs: Long,
    val lastConfirmedAtMs: Long,
)
