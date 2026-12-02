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

package com.voxmachinaaudio.player.data.loudness.backup

import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.scan.joinPath

/**
 * Path-keyed CSV export for external tagging tools.
 *
 * **The Engine writes the FILE, never the tags.**
 * This object produces plain text; nothing here opens or mutates a media
 * file's own tag block. Applying the values is the listener's own tagging
 * tool (Mp3tag, foobar2000, etc.) — the Engine's own
 * posture (never mutate the library files it plays) extends here by
 * construction: there is no code path in this class capable of writing to
 * anything but the export document SAF hands back.
 *
 * **Format — Mp3tag text-import compatible.** Mp3tag's "Import Tags from
 * File" convert-tool ships with a semicolon-delimited default column
 * separator and a header row naming each destination field/placeholder
 * (`%_filename%`, `%artist%`, etc.) — the two conventions this export
 * matches:
 *  - **Delimiter: semicolon (`;`).** Mp3tag's own bundled example scripts
 *    (`Actions > Import` / the "Text file - Import Tags" default action) use
 *    `;` as the field separator; comma is the alternate convention on some
 *    export tools but semicolon is Mp3tag's own default and avoids
 *    ambiguity with tag values that legitimately contain commas (e.g.
 *    `"Artist, The"`-shaped joined multi-artist fields).
 *  - **Header row names Mp3tag placeholder tokens directly** — `%_filename%`
 *    for the path-keying column (Mp3tag's own placeholder for the absolute
 *    file path, the anchor every Mp3tag import matches rows against) and
 *    `REPLAYGAIN_TRACK_GAIN`/`REPLAYGAIN_TRACK_PEAK` for the two derived
 *    columns — the literal APEv2/Vorbis/ID3 tag-frame names Mp3tag already
 *    recognizes as ReplayGain fields on direct paste/import, requiring no
 *    per-listener remapping step in Mp3tag's column-assignment dialog.
 *
 * **Raw truth + derived classic-convention fields, never conflated.**
 * [Row.integratedLufs]/[Row.truePeakDbtp] are the
 * Engine's own measured facts, unconverted. `REPLAYGAIN_TRACK_GAIN` /
 * `REPLAYGAIN_TRACK_PEAK` are DERIVED from those facts against the ratified
 * −18 LUFS target — at that target the derivation
 * coincides with the classic ReplayGain reference (class KDoc on
 * [com.voxmachinaaudio.player.audio.ReplayGainScalar.CLASSIC_RG_TO_R128_OFFSET_DB]:
 * "Classic ReplayGain tags target −18 LUFS"), so no offset constant is
 * applied here (unlike that class's own R128 −23 bridge, which exists for a
 * DIFFERENT reference point this export does not target). The derivation:
 *  - `REPLAYGAIN_TRACK_GAIN = target − integratedLufs`, formatted
 *    `"%.2f dB"` (classic convention includes the unit suffix and a leading
 *    sign via `%+.2f`... — see [formatGainDb] for the exact convention this
 *    export follows).
 *  - `REPLAYGAIN_TRACK_PEAK = 10^(truePeakDbtp / 20)`, formatted to 6
 *    decimal places (classic convention: a linear amplitude ratio in
 *    `[0, ~1]`, NOT a dB value — see [formatPeakLinear]).
 *
 * **Album-gain columns are OMITTED.** The store holds no album-level integration
 * semantics — [com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementEntity]
 * is a per-file (track) measurement only, and fabricating an album-gain
 * value from per-track values (e.g. by averaging) would be a bare claim no
 * real album-integrated R128 pass ever computed. **Revival condition:** a
 * future change that adds album-integrated measurement (scanning an
 * album's tracks as one continuous R128 integration window, per the EBU
 * R128 album-gain convention) may add `REPLAYGAIN_ALBUM_GAIN`/
 * `REPLAYGAIN_ALBUM_PEAK` columns at that time — not before.
 *
 * **Path-keyed, not songId-keyed.** [Row.path] is the listener-facing,
 * tool-portable identity (Mp3tag/foobar2000/any external tagger matches
 * files by filesystem path, never by this Engine's internal `songId`) —
 * the same device-independence rationale as the backup archive's
 * never-mirror law ([LoudnessArchive] class KDoc), applied to the export
 * surface instead of the restore surface.
 */
object LoudnessMeasurementExporter {

    /** Mirrors [LoudnessArchiveIo.RATIFIED_TARGET_LUFS] — see that
     *  constant's KDoc for why the export duplicates rather than imports an
     *  apply-gate constant (this is a side-effect-free data/export concern
     *  with no dependency on the apply seam). */
    private const val RATIFIED_TARGET_LUFS: Double = -18.0

    private const val DELIMITER = ";"

    private val HEADER = listOf(
        "%_filename%",
        "INTEGRATED_LUFS",
        "TRUE_PEAK_DBTP",
        "REPLAYGAIN_TRACK_GAIN",
        "REPLAYGAIN_TRACK_PEAK",
    ).joinToString(DELIMITER)

    /** One exportable row — a live song joined against its stored
     *  measurement (only measured songs are exportable; an unmeasured song
     *  has no LUFS/true-peak to derive from). */
    data class Row(
        val path: String,
        val integratedLufs: Double,
        val truePeakDbtp: Double,
    )

    /**
     * Collect every measured live song into export [Row]s, path-keyed via
     * [com.voxmachinaaudio.player.data.db.SongDao.loudnessAnchorScanRows]'s
     * `canonicalLocation`/`fileName` columns (joined with a path separator —
     * the same two columns the `(canonicalLocation, fileName)` unique index
     * on `songs` already treats as a file's path identity). Unmeasured songs
     * are silently excluded — there is no LUFS/true-peak to export for them
     * (this is the export surface's own denominator, distinct from the
     * coverage witness's denominator, which counts them as "not yet
     * measured" rather than omitting them).
     *
     * Sorted by [Row.path] for a reproducible file (same reproducibility
     * rationale as [LoudnessArchiveIo.collect]'s deterministic ordering).
     */
    suspend fun collectRows(db: AppDatabase): List<Row> {
        val songDao = db.songDao()
        val loudnessDao = db.loudnessMeasurementDao()
        val allMeasurements = loudnessDao.allRowsForExport().associateBy { it.songId }
        val liveSongs = songDao.loudnessAnchorScanRows()

        val rows = mutableListOf<Row>()
        for (song in liveSongs) {
            val measurement = allMeasurements[song.songId] ?: continue
            val path = joinPath(song.canonicalLocation, song.fileName)
            rows += Row(
                path = path,
                integratedLufs = measurement.integratedLufs,
                truePeakDbtp = measurement.truePeakDbtp,
            )
        }
        return rows.sortedBy { it.path }
    }

    /**
     * Render [rows] as Mp3tag-import-compatible CSV text (class KDoc: `;`
     * delimiter, header row naming Mp3tag placeholder tokens). UTF-8, `\n`
     * line endings (matching [com.voxmachinaaudio.player.ui.screens.eq]'s
     * own plain-text SAF export convention — no BOM, no CRLF).
     */
    fun renderCsv(rows: List<Row>): String = buildString {
        append(HEADER)
        append('\n')
        for (row in rows) {
            append(csvField(row.path))
            append(DELIMITER)
            append(formatRawLufs(row.integratedLufs))
            append(DELIMITER)
            append(formatRawDbtp(row.truePeakDbtp))
            append(DELIMITER)
            append(formatGainDb(deriveTrackGainDb(row.integratedLufs)))
            append(DELIMITER)
            append(formatPeakLinear(deriveTrackPeakLinear(row.truePeakDbtp)))
            append('\n')
        }
    }

    /**
     * `REPLAYGAIN_TRACK_GAIN` derivation — target minus measured, per the
     * classic ReplayGain gain-tag convention (a track quieter than target
     * needs a POSITIVE gain to reach it;
     * [com.voxmachinaaudio.player.audio.ReplayGainScalar] applies this
     * tag value with the opposite sign convention at playback, which is
     * that class's own concern, not this export's).
     */
    internal fun deriveTrackGainDb(integratedLufs: Double): Double =
        RATIFIED_TARGET_LUFS - integratedLufs

    /**
     * `REPLAYGAIN_TRACK_PEAK` derivation — `10^(dBTP / 20)` of the
     * BS.1770-5 Annex 2 true peak, linear, never a dB value; it exceeds
     * 1.0 when the true peak exceeds 0 dBTP (an inter-sample overshoot
     * above full scale). Whether the ReplayGain peak field is by convention
     * a sample peak or a true peak is not asserted here (the specification
     * was not fetched); this export
     * writes the true peak. Mirrors
     * [com.voxmachinaaudio.player.audio.ReplayGainScalar]'s own
     * `peakLinear` field shape, which this export does not import from but
     * numerically agrees with by construction: both are `10^(dBTP / 20)`.
     */
    internal fun deriveTrackPeakLinear(truePeakDbtp: Double): Double =
        Math.pow(10.0, truePeakDbtp / 20.0)

    private fun formatGainDb(gainDb: Double): String =
        String.format(java.util.Locale.ROOT, "%+.2f dB", gainDb)

    private fun formatPeakLinear(peakLinear: Double): String =
        String.format(java.util.Locale.ROOT, "%.6f", peakLinear)

    private fun formatRawLufs(integratedLufs: Double): String =
        String.format(java.util.Locale.ROOT, "%.2f", integratedLufs)

    private fun formatRawDbtp(truePeakDbtp: Double): String =
        String.format(java.util.Locale.ROOT, "%.2f", truePeakDbtp)

    /**
     * Minimal CSV field quoting — wraps in double quotes (escaping embedded
     * quotes by doubling, RFC 4180 convention Mp3tag's own CSV reader
     * accepts) whenever the field contains the delimiter, a double quote, a
     * line feed, or a bare carriage return. A bare path with no such
     * characters is left unquoted (matches Mp3tag's own example export
     * scripts, which do not universally quote every field).
     *
     * **Bare `'\r'` quoting.** A check
     * that tested only `'\n'` — a path carrying a lone carriage
     * return with no accompanying line feed (rare on Android's own
     * filesystem naming, but not structurally impossible via SAF-exposed
     * removable media or a file synced from a foreign filesystem) would
     * emit unquoted, splitting a row mid-field for any RFC 4180 line-based
     * reader (Mp3tag included) that treats a bare CR as a row terminator.
     */
    private fun csvField(value: String): String {
        val needsQuoting = value.contains(DELIMITER) || value.contains('"') || value.contains('\n') || value.contains('\r')
        if (!needsQuoting) return value
        return "\"" + value.replace("\"", "\"\"") + "\""
    }
}
