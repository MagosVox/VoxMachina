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

package com.voxmachinaaudio.player.audio.scrobble.listenbrainz

import java.io.IOException

/**
 * Thrown by [ListenBrainzApiClient.executeSubmit] when the server returns HTTP 401.
 *
 * Extends [IOException] to stay compatible with OkHttp-derived exception convention
 * (mirroring [LastFmApiException] for Last.fm error 9) and so the existing
 * [ListenBrainzTarget.nowPlaying] `catch (e: Exception)` boundary swallows it safely
 * on the Now Playing path without needing a new catch site there.
 *
 * The worker catches this type explicitly and returns [androidx.work.ListenableWorker.Result.failure]
 * to halt indefinite retries — an expired token will not self-heal via retry.
 */
class ListenBrainzAuthException(message: String) : IOException(message)

/**
 * Thrown by [ListenBrainzApiClient.executeSubmit] when the server returns HTTP 429.
 *
 * This exception is a discriminator only — it carries no parsed retry-after delay
 * because WorkManager's [androidx.work.BackoffPolicy.EXPONENTIAL] declared at enqueue
 * governs effective retry timing and there is no native WorkManager API to honor a
 * caller-supplied delay on [androidx.work.ListenableWorker.Result.retry].
 *
 * The worker catches this type explicitly and returns [androidx.work.ListenableWorker.Result.retry]
 * so it is distinguishable from 5xx failures in the catch table.
 */
class ListenBrainzRateLimitException(message: String) : IOException(message)
