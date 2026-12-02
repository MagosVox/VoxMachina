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
 * How a [ServerEndpointDossierEntity] row's [ServerEndpointDossierEntity.rangeSupported]
 * verdict was obtained.
 *
 * `NetworkInputStream` probes an endpoint's HTTP
 * `Range` support at open time; [LIVE_PROBE] means a real `206`/`416`
 * response was witnessed on the wire. Some servers/proxies never return an
 * unambiguous signal (a bare `200` on a ranged request is legally either
 * "range ignored" or "range unsupported" — RFC 7233 does not force the
 * server's hand), in which case the stream falls back to treating the
 * endpoint as unsupported and stamps [INFERRED_200_FALLBACK] rather than
 * fabricating a [LIVE_PROBE] verdict it never actually witnessed.
 *
 * **Also used for the downloads-enabled verdict.** This enum is reused
 * unmodified for the `(serverId, "subsonic-download")` dossier row's
 * downloads-enabled verdict (see [ServerEndpointDossierEntity]'s own
 * [ServerEndpointDossierEntity.rangeSupported] KDoc) — [LIVE_PROBE] there
 * means an actual, unambiguous HTTP response was witnessed on the wire (an
 * explicit 403, or a Subsonic protocol-envelope response on the
 * `download.view` endpoint), never a network-weather ambiguity. The two rows
 * differ only in what `true`/`false` mean, not in how the verdict was
 * obtained.
 */
enum class AttestationSource {
    LIVE_PROBE,
    INFERRED_200_FALLBACK,
}
