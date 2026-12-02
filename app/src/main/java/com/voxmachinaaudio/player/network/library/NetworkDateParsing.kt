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

package com.voxmachinaaudio.player.network.library

import java.time.DateTimeException
import java.time.Instant

/**
 * Normalizes a server-supplied ISO-8601 timestamp string into epoch
 * milliseconds.
 * It is the shared parse site for every
 * lane's [NetworkTrack.dateAddedEpochMs]/[NetworkContainer.dateAddedEpochMs]
 * population from an ISO-8601-shaped wire value: Subsonic
 * (`SubsonicSong.created`/`SubsonicAlbumRef.created`) and Jellyfin
 * (`JellyfinItem.dateCreated`). Null-tolerant by construction:
 * "a parse failure → null, never a fabricated value" discipline; a
 * malformed, empty, absent, or out-of-range [value] returns null, never
 * throws.
 *
 * Plex's `addedAt` is epoch SECONDS, not ISO-8601 — that lane converts at its
 * own mapping site (`× 1000`) rather than through this function.
 *
 * A syntactically-valid but
 * out-of-range ISO-8601 value (e.g. `"+999999999-01-01T00:00:00Z"`) makes
 * [Instant.parse] succeed and then [Instant.toEpochMilli] throw
 * [ArithmeticException] on `long` overflow — a failure mode this function's
 * own "never throws" contract must also cover, since
 * `DateTimeParseException` (a [DateTimeException] subtype) only catches
 * failures at the STRING-parse stage, not the subsequent millisecond
 * conversion. Both exception families are caught: [DateTimeException]
 * (the `DateTimeParseException` superclass, covering range failures
 * [Instant.parse] itself can raise) and [ArithmeticException] (the
 * `toEpochMilli` overflow). Neither is widened to a blanket `Throwable`
 * catch — only the two failure shapes this conversion can genuinely produce.
 */
public fun parseIso8601ToEpochMs(value: String?): Long? {
    if (value.isNullOrEmpty()) return null
    return try {
        Instant.parse(value).toEpochMilli()
    } catch (e: DateTimeException) {
        null
    } catch (e: ArithmeticException) {
        null
    }
}
