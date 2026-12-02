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

package com.voxmachinaaudio.player.audio.metadata

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.Log

/**
 * Android-edge utility for extracting embedded album art from audio files.
 *
 * Uses [MediaMetadataRetriever.getEmbeddedPicture]. Returns null if no art
 * is embedded or extraction fails. Run on IO dispatcher — not audio thread.
 *
 * Charter §I.6.
 */
object AlbumArtExtractor {

    private const val TAG = "AlbumArtExtractor"

    /**
     * Extract embedded album art from the audio file at [uriString].
     *
     * @return Decoded [Bitmap], or null if no art embedded or extraction fails.
     */
    fun extract(context: Context, uriString: String): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, Uri.parse(uriString))
            val artBytes = retriever.embeddedPicture ?: return null
            BitmapFactory.decodeByteArray(artBytes, 0, artBytes.size)
        } catch (e: Exception) {
            Log.w(TAG, "Album art extraction failed for $uriString: ${e.message}")
            null
        } finally {
            retriever.release()
        }
    }
}
