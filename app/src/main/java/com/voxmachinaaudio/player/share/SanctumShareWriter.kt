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

package com.voxmachinaaudio.player.share

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.Normalizer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Share sink.
 *
 * Two responsibilities, kept in one file because they pair tightly:
 *  1. Listener-name normalisation pipeline (strip Cc / NFC / clamp).
 *  2. PDF write to MediaStore + `Intent.ACTION_SEND` chooser for the
 *     rendered card.
 *
 * MediaStore path: `Download/listeners-card-YYYYMMDD-HHmmss.pdf` (the plain Download folder).
 * `IS_PENDING` is flipped during write so a partial file never appears in
 * the Downloads collection. minSdk 29's `RELATIVE_PATH` is the canonical
 * placement (no `WRITE_EXTERNAL_STORAGE` permission required for own-app
 * authored documents). Returns the `content://` URI the share intent
 * attaches as `EXTRA_STREAM`.
 *
 * **Format choice (PDF over PNG)**: vector
 * text rendering means small body text stays crisp at any zoom; the Play QR
 * + gradient brushes embed as raster, every text glyph + path is vector. The
 * gear train behind the card is raster too, drawn from metal rendered once
 * at 1620 px. File size: about 2.5-3.5 MB typical.
 *
 * **Share-target compatibility caveat:** PDFs do NOT preview inline on
 * most social feeds (X, Instagram, Discord, Telegram). They attach
 * fine on iMessage / WhatsApp / Signal / email. If a future revision
 * needs feed-inline previews, restore the PNG path from git history.
 */
object SanctumShareWriter {

    const val MIME_PDF = "application/pdf"
    const val MIME_PNG = "image/png"
    // The Gallery folder of the share card (trailing slash as SHARE_DIR).
    private const val IMAGE_DIR = "Pictures/VoxMachina/"
    // Trailing slash is significant — some OEMs interpret a missing trailing
    // slash on RELATIVE_PATH as a parent-directory write rather than a
    // directory create. Keeping it explicit avoids the device-variance trap.
    // "Download/" is the primary top-level directory the Downloads collection accepts.
    private const val SHARE_DIR = "Download/"

    /**
     * R9 — listener-name pipeline.
     *
     *  1. Strip Unicode category `Cc` (controls). `Cf` (ZWJ / RLM / LRM /
     *     etc.) is preserved — load-bearing for Arabic / Hebrew / emoji-ZWJ.
     *  2. Unicode NFC normalisation.
     *  3. Clamp to [SanctumShareSnapshot.MAX_NAME_CODEPOINTS] codepoints —
     *     `codePointCount`, NOT `String.length` (UTF-16 code units diverge
     *     from codepoints on supplementary-plane input).
     *  4. Return `null` if the post-pipeline result is empty (no rendering).
     */
    fun normalizeName(input: String): String? {
        val stripped = buildString(input.length) {
            var i = 0
            while (i < input.length) {
                val cp = input.codePointAt(i)
                val type = Character.getType(cp)
                if (type != Character.CONTROL.toInt()) {
                    appendCodePoint(cp)
                }
                i += Character.charCount(cp)
            }
        }
        val nfc = Normalizer.normalize(stripped, Normalizer.Form.NFC)
        val cap = SanctumShareSnapshot.MAX_NAME_CODEPOINTS
        val clamped = if (nfc.codePointCount(0, nfc.length) <= cap) {
            nfc
        } else {
            val sb = StringBuilder()
            var count = 0
            var i = 0
            while (i < nfc.length && count < cap) {
                val cp = nfc.codePointAt(i)
                sb.appendCodePoint(cp)
                count++
                i += Character.charCount(cp)
            }
            sb.toString()
        }
        return clamped.takeIf { it.isNotEmpty() }
    }

    /**
     * Write [pdfBytes] into MediaStore.Downloads under [SHARE_DIR] and
     * return the resulting content URI. Filename embeds local wall-clock
     * for collision avoidance + listener forensics.
     *
     * Suspends; switches to [Dispatchers.IO] for the actual file IO.
     */
    suspend fun writePdfToMediaStore(context: Context, pdfBytes: ByteArray): Uri {
        val timestamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT)
            .format(Date())
        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            // minSdk 29; this branch is structurally unreachable but kept
            // defensive against a future minSdk drop.
            MediaStore.Files.getContentUri("external")
        }
        return writeToMediaStore(
            context = context,
            bytes = pdfBytes,
            filename = "listeners-card-$timestamp.pdf",
            mime = MIME_PDF,
            collection = collection,
            relativePath = SHARE_DIR,
        )
    }

    /**
     * Write [pngBytes] into `MediaStore.Images`
     * under [IMAGE_DIR] (`Pictures/VoxMachina/`) and return the content URI. No
     * chooser is opened; the file appears in the Gallery.
     */
    suspend fun writePngToMediaStore(context: Context, pngBytes: ByteArray): Uri {
        val timestamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT)
            .format(Date())
        return writeToMediaStore(
            context = context,
            bytes = pngBytes,
            filename = "vox-machina-card-$timestamp.png",
            mime = MIME_PNG,
            collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
            relativePath = IMAGE_DIR,
        )
    }

    /**
     * The one MediaStore write: insert with `IS_PENDING = 1`, stream [bytes], clear
     * the flag. A failed write deletes the pending row and rethrows. The column
     * names are `MediaColumns`' (the `Downloads` and `Images` constants are the same
     * inherited strings).
     */
    private suspend fun writeToMediaStore(
        context: Context,
        bytes: ByteArray,
        filename: String,
        mime: String,
        collection: Uri,
        relativePath: String,
    ): Uri =
        withContext(Dispatchers.IO) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, filename)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
            }

            val uri = resolver.insert(collection, values)
                ?: error("MediaStore.insert returned null for $filename")

            // If the write or IS_PENDING clear throws, the row otherwise
            // remains forever orphaned (IS_PENDING=1, invisible to Downloads
            // but consuming a MediaStore id). Catch and delete-then-rethrow.
            try {
                resolver.openOutputStream(uri).use { os ->
                    requireNotNull(os) { "openOutputStream returned null for $uri" }
                    os.write(bytes)
                    os.flush()
                }

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    values.clear()
                    values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                }
            } catch (t: Throwable) {
                try {
                    resolver.delete(uri, null, null)
                } catch (_: Throwable) {
                    // Best-effort cleanup; swallow secondary failures so the
                    // original exception surfaces to the caller.
                }
                throw t
            }

            uri
        }

    /**
     * Build the `ACTION_SEND` chooser intent attaching [pdfUri] as a PDF.
     * Caller invokes `startActivity(Intent.createChooser(intent, …))`.
     */
    fun buildShareIntent(pdfUri: Uri): Intent =
        Intent(Intent.ACTION_SEND).apply {
            type = MIME_PDF
            putExtra(Intent.EXTRA_STREAM, pdfUri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
}
