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

/**
 * Pure-Kotlin helper for the ListenBrainz token validation flow.
 *
 * No Android types — suitable for unit testing without Robolectric.
 */
class ListenBrainzAuthHelper(
    private val apiClient: ListenBrainzApiClient,
) {

    /**
     * Validates [token] against the ListenBrainz API and returns a typed outcome.
     */
    suspend fun validateAndGetUsername(token: String): ValidationOutcome {
        return try {
            val result = apiClient.validateToken(token)
            if (result.valid && result.username != null) {
                ValidationOutcome.Valid(result.username)
            } else {
                ValidationOutcome.Invalid(
                    result.message ?: "Token rejected by ListenBrainz"
                )
            }
        } catch (e: Exception) {
            ValidationOutcome.Error(e)
        }
    }
}

/**
 * Outcome of a ListenBrainz token validation attempt.
 */
sealed class ValidationOutcome {
    data class Valid(val username: String) : ValidationOutcome()
    data class Invalid(val message: String) : ValidationOutcome()
    data class Error(val exception: Exception) : ValidationOutcome()
}
