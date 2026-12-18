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

/**
 * Keeps one instance of each equal artist, album, album artist and advertised-source value across
 * the tracks of one sweep, so a library's many tracks per album and per artist share those values
 * instead of each holding its own parsed copy.
 */
internal class RepeatedValueCanon {
    private val seen = HashMap<Any, Any>()

    @Suppress("UNCHECKED_CAST")
    private fun <T : Any> of(value: T?): T? = value?.let { seen.getOrPut(it) { it } as T }

    fun track(track: NetworkTrack): NetworkTrack = track.copy(
        artist = of(track.artist),
        album = of(track.album),
        albumArtist = of(track.albumArtist),
        advertised = of(track.advertised)!!,
    )
}
