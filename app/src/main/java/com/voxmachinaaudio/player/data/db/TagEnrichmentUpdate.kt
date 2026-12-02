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
 * Accumulator record for a single song's tag-enrichment write-back.
 *
 * Consumed by [SongDao.batchUpdateTagEnrichment] to write N enriched rows in one
 * [androidx.room.Transaction], bounding [SongDao.allSongs] Flow re-emissions.
 *
 * **Five-axis atomic write discipline:** the carrier covers the tag axes the
 * walker-path enrichment writes (`albumArtist` plus the genre/composer/
 * compilation/bpm/initialKey fields) plus the staleness sentinel
 * `lastEnrichedDateModified`. The tag fields + sentinel land atomically inside
 * the `@Transaction` wrapping [SongDao.batchUpdateTagEnrichment] — a crash
 * mid-batch leaves the row eligible for re-extraction on the next sync.
 *
 * **Mirrors [ArtUpdate] shape** — same `songId: Long` primary key carrier; same
 * DAO-internal-only lifecycle (never escapes to domain layer).
 *
 * @param songId                   Room primary key of the enriched song.
 * @param albumArtist              Enriched album-artist value from the tag decoder,
 *                                 or null if absent / sentinel-filtered.
 * @param genre                    Enriched genre value, or null if absent / sentinel-filtered.
 * @param composer                 Enriched composer value, or null if absent.
 * @param compilation              Compilation flag (nullable tri-state), or null if absent.
 * @param bpm                      BPM (domain 1..999), or null if absent / out-of-domain.
 * @param initialKey               Initial musical key value, or null if absent.
 * @param albumMbid                MusicBrainz release (album-level) id, or null if absent.
 *                                 Rank 1 of the discriminator cascade. Default-null preserves
 *                                 constructor safety for the sole production call site
 *                                 ([com.voxmachinaaudio.player.data.LibrarySyncManager.enrichTagsParallel]).
 * @param albumMedia               Release-media discriminator, or null if absent. Rank 2 of
 *                                 the cascade.
 * @param albumVersion             Release-version / subtitle discriminator, or null if absent.
 *                                 Rank 3 of the cascade.
 * @param albumCatalogNumber       Catalog-number discriminator, or null if absent. Rank 4
 *                                 (weakest rung) of the cascade.
 * @param albumBarcode             Release UPC/EAN barcode, or null if absent. Rank 2 of the
 *                                 discriminator cascade.
 * @param recordLabel              Record label / publisher, display-only, or null if absent.
 * @param isrc                     International Standard Recording Code (ISRC), or null if
 *                                 absent.
 * @param releaseDate              Original-release date witness (distinct from [SongEntity.releaseYear]),
 *                                 or null if absent.
 * @param style                    Discogs-style musical style/subgenre tag, or null if absent.
 * @param country                  Release-country witness, or null if absent.
 * @param producer                 Producer credit, display-only, or null if absent.
 * @param engineer                 Engineer credit, display-only, or null if absent.
 * @param mixer                    Mixer credit, display-only, or null if absent.
 * @param codec                    The codec in FFmpeg's names, cascaded so a failed read never
 *                                 erases a stored one.
 * @param lastEnrichedDateModified The [SongEntity.dateModified] value at the time of
 *                                 enrichment. Written alongside the tag fields so the
 *                                 [SongDao.tagEnrichmentCandidates] predicate can gate
 *                                 on `lastEnrichedDateModified != dateModified` for
 *                                 idempotency.
 * @param tagsRead                 False: only [codec] and the sentinel are written; every tag
 *                                 axis stays as stored.
 */
data class TagEnrichmentUpdate(
    val songId: Long,
    val albumArtist: String?,
    val genre: String?,
    val composer: String?,
    val compilation: Boolean?,
    val bpm: Int?,
    val initialKey: String?,
    // Default-null for constructor safety (append-at-tail nullable field).
    val albumMbid: String? = null,
    val albumMedia: String? = null,
    val albumVersion: String? = null,
    val albumCatalogNumber: String? = null,
    // Default-null for constructor safety (append-at-tail nullable field).
    val albumBarcode: String? = null,
    val recordLabel: String? = null,
    // Default-null for constructor safety (append-at-tail nullable field).
    val isrc: String? = null,
    // Default-null for constructor safety (append-at-tail nullable field).
    val releaseDate: String? = null,
    val style: String? = null,
    val country: String? = null,
    val producer: String? = null,
    val engineer: String? = null,
    val mixer: String? = null,
    // The codec to store, already cascaded over the stored one
    // (`result.codec ?: candidate.codec`). Default-null per constructor-safety; the sentinel
    // stays last.
    val codec: String? = null,
    val lastEnrichedDateModified: Long,
    // False: [SongDao.batchUpdateTagEnrichment] writes only
    // [codec] and the sentinel; every tag axis stays as stored.
    val tagsRead: Boolean = true,
)
