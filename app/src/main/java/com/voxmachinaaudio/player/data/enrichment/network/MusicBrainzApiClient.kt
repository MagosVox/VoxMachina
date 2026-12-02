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

package com.voxmachinaaudio.player.data.enrichment.network

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONException
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * MusicBrainz recording→release lookup client.
 * `Doctrine/bounded_egress_paths.md` Path III.
 *
 * Resolves a recording MBID (AcoustID's output) to a release MBID via
 * MusicBrainz's JSON web service (`inc=artist-credits+releases+release-groups`).
 * Picking among multiple candidate releases
 * for a "best" release-group/edition is the matching engine's concern — this
 * client returns MusicBrainz's FIRST listed release as the singular fields
 * (deterministic given a fixed API response; not a quality judgment).
 *
 * **Parses EVERY candidate release, not just
 * the first.** [MusicBrainzRecordingResult.Resolved.releaseCandidates] carries
 * the FULL `releases[]` array as [ReleaseCandidate]s, in MusicBrainz's own
 * response order — no ranking, no auto-pick (surfacing the full set is the
 * point; a human picks in the UI). The singular
 * [MusicBrainzRecordingResult.Resolved.releaseMbid]/
 * `fetchedAlbum`/`fetchedAlbumArtist`/`fetchedYear` fields
 * mirror `releaseCandidates.first()`, preserved verbatim so
 * callers that read only the singular fields keep working.
 *
 * **Field resolution rides the SAME call, not a second lookup.** `artist-credits`
 * in `inc` is the only wire-shape change it needed —
 * MusicBrainz already includes each release's own `title`/`date`/
 * `artist-credit` in a `releases+release-groups` response; the shape was
 * verified live against a real recording
 * lookup (Nirvana "Smells Like Teen Spirit",
 * `0ef2f43e-51d4-4930-9052-3820358044d5`).
 * [MusicBrainzRecordingResult.Resolved] also carries the five
 * reliably-available fetched fields ([MusicBrainzRecordingResult.Resolved.fetchedTitle] /
 * `fetchedArtist` / `fetchedAlbum` / `fetchedAlbumArtist` / `fetchedYear`),
 * parsed from the SAME response body as `releaseMbid` — no additional
 * request, no additional rate-limit budget spent.
 *
 * **`inc` also carries genres, isrcs, work-rels, artist-rels,
 * work-level-rels — same SINGLE call, no second request.**
 * [MusicBrainzRecordingResult.Resolved] also carries
 * [MusicBrainzRecordingResult.Resolved.fetchedGenre] /
 * [MusicBrainzRecordingResult.Resolved.fetchedIsrc] /
 * [MusicBrainzRecordingResult.Resolved.fetchedComposer] — all nullable,
 * honest-absence, parsed from the SAME response body. `artist-rels` is
 * REQUIRED for composer resolution (live-verified against
 * fixture `0ef2f43e-51d4-4930-9052-3820358044d5`: `work-rels`+
 * `work-level-rels` alone return only work-to-work relations, zero
 * composer; the work's own nested composer relation only carries its
 * `artist.name` payload when `artist-rels` is ALSO present). Parse rules:
 *  - GENRE: the single highest vote-`count` entry of the top-level
 *    `genres` array; null if the array is empty or absent.
 *  - ISRC: the first/primary entry of the top-level `isrcs` array
 *    (single-value, TSRC-shaped); every other entry is ignored.
 *  - COMPOSER: walk the recording's own `relations[]` for entries with
 *    `type == "performance"`; for each, walk that relation's nested
 *    `work.relations[]` for entries with `type == "composer"`, reading
 *    `artist.name`. **MusicBrainz has no recording-level "composer"
 *    relationship type at all — composer is a WORK-level relation only.**
 *    The `type == "performance"` filter's real job is to descend ONLY into
 *    performance→work relations; every other recording-level relation type
 *    `artist-rels` brings into the top-level `relations[]` array (`mix`,
 *    `producer`, `performer`, etc.) is walked past, never mistaken for a
 *    composer credit. Multiple composers join into one display string (same
 *    `", "` join idiom as [joinArtistCredit], deduplicated, order-preserving);
 *    null if none found.
 *
 * **`inc` also carries `+media` — still the SAME single call, no second
 * request.** [MusicBrainzRecordingResult.Resolved]
 * also carries the six release-grain [ReleaseCandidate] fields
 * ([ReleaseCandidate.fetchedDiscNumber]/`fetchedTrackNumber`/
 * `fetchedMediaFormat`/`fetchedBarcode`/`fetchedCountry`/`fetchedReleaseDate`)
 * and three recording-grain fields
 * ([MusicBrainzRecordingResult.Resolved.fetchedProducer]/`fetchedMixer`/
 * `fetchedEngineer`) — **NINE fields, ONE new `inc` token.**
 * Disc/track/media are **confident-match-gated** —
 * [resolveConfidentTrackPosition]'s own KDoc; barcode/country/release-date
 * ride the response FREE (no new token needed at all);
 * producer/mixer/engineer extend the SAME recording-level `relations[]` walk
 * [parseComposer] already performs, via [parseRecordingCredits].
 * **LOAD-BEARING: `inc=labels` and `inc=recordings` are HTTP 400 on
 * `/ws/2/recording`** (live-verified against musicbrainz.org) — label/catalog№
 * would need either token and are deliberately not fetched rather than pay a
 * second per-selected-release request; this class's `inc` therefore adds
 * ONLY `+media`, never `labels`/`recordings`.
 *
 * **MB-compliant User-Agent** via [MusicBrainzUserAgentInterceptor].
 * **Rate-limited through [EnrichmentHostRateLimiter.Host.MUSICBRAINZ]** — the
 * strict ~1 req/s min-interval, never bucketed.
 */
class MusicBrainzApiClient(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .addInterceptor(MusicBrainzUserAgentInterceptor())
        .followRedirects(false)
        .followSslRedirects(false)
        // Explicit, bounded
        // timeouts. See [AcoustIdApiClient]'s own matching change KDoc for
        // the full "unbounded stall holds the host mutex" rationale.
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .build(),
    private val baseUrl: String = BASE_URL,
) {

    /**
     * Resolve [recordingMbid] to a release MBID. Returns
     * [MusicBrainzRecordingResult.Resolved] with `releaseMbid = null` when
     * MusicBrainz has the recording but it carries no associated release
     * (an honest absence, not a failure — callers must not spin retries against a
     * host that answered correctly).
     */
    suspend fun lookupRecording(recordingMbid: String): MusicBrainzRecordingResult =
        withContext(Dispatchers.IO) {
            // recordingMbid is externally sourced (AcoustID's own lookup
            // output) — path-segment-encoded via addPathSegment, never raw-
            // interpolated into the URL string, so a malformed id can never
            // throw during URL construction.
            val url = baseUrl.toHttpUrl().newBuilder()
                .addPathSegment("ws")
                .addPathSegment("2")
                .addPathSegment("recording")
                .addPathSegment(recordingMbid)
                .addQueryParameter(
                    "inc",
                    "artist-credits+releases+release-groups+genres+isrcs+work-rels+artist-rels+work-level-rels+media",
                )
                .addQueryParameter("fmt", "json")
                .build()
            val request = Request.Builder().url(url).get().build()

            val response = EnrichmentHostRateLimiter.withHostThrottle(EnrichmentHostRateLimiter.Host.MUSICBRAINZ) {
                // Cancellable, not the
                // plain blocking execute() (see OkHttpCancellableCall.kt).
                client.newCall(request).executeCancellable()
            }
            response.use { r ->
                if (!r.isSuccessful) {
                    return@withContext classifyHttpFailure(r.code, r.header("Retry-After"))
                }
                val body = r.body.string()
                parseRecordingResponse(body)
            }
        }

    /**
     * Three-way HTTP classification — mirrors
     * [com.voxmachinaaudio.player.data.enrichment.network.AcoustIdApiClient]'s
     * own `classifyHttpFailure` shape. 401/403 → FEATURE-FATAL (MusicBrainz
     * needs no API key for anonymous reads today, but a User-Agent-based
     * block/ban would surface identically — the whole feature is broken
     * until that's resolved, not a per-track condition); 429/503 → RATE-
     * LIMITED (transient, honoring a server `Retry-After` when present);
     * anything else falls through to
     * [MusicBrainzRecordingResult.Error].
     *
     * **Explicit 400 branch.**
     * Defensive hygiene only — this class's own `inc` never sends `labels`/
     * `recordings` (the two tokens live-verified as HTTP-400 on
     * `/ws/2/recording`, class KDoc), so a 400 is not an expected outcome of
     * any request this client issues. Still falls to
     * [MusicBrainzRecordingResult.Error] like every other unclassified code
     * — named explicitly so a
     * future `inc` regression that DOES provoke a 400 is legible in a stack
     * trace/log as "malformed request", not lumped into the generic `else`.
     */
    private fun classifyHttpFailure(code: Int, retryAfterHeader: String?): MusicBrainzRecordingResult = when (code) {
        400 -> MusicBrainzRecordingResult.Error(code)
        401, 403 -> MusicBrainzRecordingResult.FeatureFatal("musicbrainz_http_$code")
        429, 503 -> MusicBrainzRecordingResult.RateLimited(RetryAfterParser.parseMillis(retryAfterHeader))
        else -> MusicBrainzRecordingResult.Error(code)
    }

    private fun parseRecordingResponse(body: String): MusicBrainzRecordingResult {
        val json = try {
            JSONObject(body)
        } catch (e: JSONException) {
            return MusicBrainzRecordingResult.Error(code = -1)
        }
        // The recording's OWN title/artist-credit — present regardless of
        // whether the recording resolves to any release at all.
        val fetchedTitle = json.optString("title", "").takeIf { it.isNotBlank() }
        val recordingArtistCredit = joinArtistCredit(json.optJSONArray("artist-credit"))
        // genre/ISRC/composer are ALL
        // recording-scoped (never release-scoped), parsed once here so both
        // the no-release and resolved-release branches below carry them.
        val fetchedGenre = parseGenre(json)
        val fetchedIsrc = parseIsrc(json)
        val fetchedComposer = parseComposer(json)
        // producer/mixer/engineer are recording-
        // scoped (the SAME top-level `relations[]` COMPOSER walks the
        // performance->work leg of; these three read the recording-level
        // entries directly, class KDoc). Parsed unconditionally, alongside
        // genre/ISRC/composer, so they are carried into EVERY Resolved
        // branch below — including the no-release/empty-candidates ones
        // (recording-grain fields must survive an empty `releases[]`).
        val recordingCredits = parseRecordingCredits(json)

        val releases = json.optJSONArray("releases")
        if (releases == null || releases.length() == 0) {
            // Honest absence — no release to derive album/albumArtist/year
            // from, but the recording-level title/artist are still worth
            // returning (an unresolved release must not also throw away what
            // WAS resolved).
            return MusicBrainzRecordingResult.Resolved(
                releaseMbid = null,
                fetchedTitle = fetchedTitle,
                fetchedArtist = recordingArtistCredit,
                fetchedAlbum = null,
                fetchedAlbumArtist = null,
                fetchedYear = null,
                releaseCandidates = emptyList(),
                fetchedGenre = fetchedGenre,
                fetchedIsrc = fetchedIsrc,
                fetchedComposer = fetchedComposer,
                fetchedProducer = recordingCredits.producer,
                fetchedMixer = recordingCredits.mixer,
                fetchedEngineer = recordingCredits.engineer,
            )
        }

        // Parse EVERY release in response order into a ReleaseCandidate
        // (surface candidates + assert nothing).
        // An entry that is non-object or carries no non-empty `id` is dropped
        // — an honest "not a resolvable release", never represented as a
        // ReleaseCandidate with a blank id (mirrors the single-release
        // firstReleaseId==null handling).
        val candidates = mutableListOf<ReleaseCandidate>()
        for (i in 0 until releases.length()) {
            val release = releases.optJSONObject(i) ?: continue
            val releaseId = release.optString("id").takeIf { it.isNotEmpty() } ?: continue
            val releaseArtistCredit = release.optJSONArray("artist-credit")?.let { joinArtistCredit(it) }
            // This release's parent release-group id, for the ART
            // stage's release→release-group art fallback
            // (ReleaseCandidate.releaseGroupMbid's own KDoc). Already present
            // in the response body — lookupRecording's `inc` requests
            // `release-groups`; no additional request.
            val releaseGroupMbid = release.optJSONObject("release-group")
                ?.optString("id")
                ?.takeIf { it.isNotBlank() }
            // The six release-grain fields
            // (ReleaseCandidate's own class KDoc).
            // disc/track/media are confident-match-gated over THIS release's
            // own `media[]` array; barcode/country/release-date ride the
            // response free (no gating).
            val confidentPosition = resolveConfidentTrackPosition(release.optJSONArray("media"))
            val fetchedBarcode = release.optString("barcode", "").takeIf { it.isNotBlank() }
            val fetchedCountry = release.optString("country", "").takeIf { it.isNotBlank() }
            val releaseDateRaw = release.optString("date", "")
            candidates += ReleaseCandidate(
                releaseMbid = releaseId,
                fetchedAlbum = release.optString("title", "").takeIf { it.isNotBlank() },
                // A release genuinely carrying no artist-credit of its own
                // falls back to the recording's artist-credit (reliably-available
                // fields only; not fabricating an album-artist where none was
                // fetched at all).
                fetchedAlbumArtist = releaseArtistCredit ?: recordingArtistCredit,
                fetchedYear = releaseDateRaw
                    .takeIf { it.length >= 4 }
                    ?.take(4)
                    ?.takeIf { it.all(Char::isDigit) },
                releaseGroupMbid = releaseGroupMbid,
                rank = i,
                fetchedDiscNumber = confidentPosition.discNumber,
                fetchedTrackNumber = confidentPosition.trackNumber,
                fetchedMediaFormat = confidentPosition.mediaFormat,
                fetchedBarcode = fetchedBarcode,
                fetchedCountry = fetchedCountry,
                fetchedReleaseDate = releaseDateRaw.takeIf { it.isNotBlank() },
            )
        }

        if (candidates.isEmpty()) {
            // Every releases[] entry was unresolvable (no object / no id) —
            // the same honest-absence outcome as an empty releases array.
            return MusicBrainzRecordingResult.Resolved(
                releaseMbid = null,
                fetchedTitle = fetchedTitle,
                fetchedArtist = recordingArtistCredit,
                fetchedAlbum = null,
                fetchedAlbumArtist = null,
                fetchedYear = null,
                releaseCandidates = emptyList(),
                fetchedGenre = fetchedGenre,
                fetchedIsrc = fetchedIsrc,
                fetchedComposer = fetchedComposer,
                fetchedProducer = recordingCredits.producer,
                fetchedMixer = recordingCredits.mixer,
                fetchedEngineer = recordingCredits.engineer,
            )
        }

        // The singular releaseMbid/fetchedAlbum/fetchedAlbumArtist/fetchedYear
        // fields mirror candidates.first() verbatim, so callers that read only
        // the singular fields keep their exact behavior.
        val first = candidates.first()
        return MusicBrainzRecordingResult.Resolved(
            releaseMbid = first.releaseMbid,
            fetchedTitle = fetchedTitle,
            fetchedArtist = recordingArtistCredit,
            fetchedAlbum = first.fetchedAlbum,
            fetchedAlbumArtist = first.fetchedAlbumArtist,
            fetchedYear = first.fetchedYear,
            releaseCandidates = candidates,
            fetchedGenre = fetchedGenre,
            fetchedIsrc = fetchedIsrc,
            fetchedComposer = fetchedComposer,
            fetchedProducer = recordingCredits.producer,
            fetchedMixer = recordingCredits.mixer,
            fetchedEngineer = recordingCredits.engineer,
        )
    }

    /**
     * **GENRE.** The single highest
     * vote-`count` entry of the top-level `genres` array; null if the array
     * is empty/absent, or if every entry carries a blank `name`. A tie
     * (equal `count`) resolves to whichever entry MusicBrainz listed first —
     * `>` (not `>=`) never displaces an earlier best on an equal count.
     */
    private fun parseGenre(json: JSONObject): String? {
        val genres = json.optJSONArray("genres") ?: return null
        var best: String? = null
        var bestCount = -1
        for (i in 0 until genres.length()) {
            val genre = genres.optJSONObject(i) ?: continue
            val name = genre.optString("name", "").takeIf { it.isNotBlank() } ?: continue
            val count = genre.optInt("count", 0)
            if (count > bestCount) {
                bestCount = count
                best = name
            }
        }
        return best
    }

    /**
     * **ISRC.** The first/primary entry of
     * the top-level `isrcs` array (a MusicBrainz recording's `isrcs` is a
     * bare array of ISRC strings, not objects) — single-value, mirroring
     * `TSRC`'s own single-value tag shape; every other entry is ignored.
     * Null if the array is empty/absent or its first entry is blank.
     */
    private fun parseIsrc(json: JSONObject): String? {
        val isrcs = json.optJSONArray("isrcs") ?: return null
        if (isrcs.length() == 0) return null
        return isrcs.optString(0, "").takeIf { it.isNotBlank() }
    }

    /**
     * **COMPOSER.** Walks the recording's own
     * top-level `relations[]` for entries with `type == "performance"`
     * (the recording-to-work link `work-rels` adds); for each, walks that
     * relation's nested `work.relations[]` (the work-to-artist links
     * `work-level-rels` adds) for entries with `type == "composer"`, reading
     * `artist.name`. **MusicBrainz has no recording-level "composer"
     * relationship type — composer is work-level only.** The
     * `type == "performance"` filter's job is to descend ONLY into
     * performance→work relations; every OTHER recording-level relation type
     * `artist-rels` also surfaces in the same top-level `relations[]` array
     * (`mix`, `producer`, `performer`, etc., `target-type == "artist"`) is
     * walked past and never consulted — only a work's own nested `composer`
     * relation counts (class KDoc's own "artist-rels is REQUIRED... but only
     * for the nested work-level walk" account). Multiple distinct composer
     * names join into one display string (dedup, order-preserving, `", "`-joined — the same
     * separator [joinArtistCredit] uses for multi-credit artist strings);
     * null if none found.
     */
    private fun parseComposer(json: JSONObject): String? {
        val relations = json.optJSONArray("relations") ?: return null
        val composers = LinkedHashSet<String>()
        for (i in 0 until relations.length()) {
            val relation = relations.optJSONObject(i) ?: continue
            if (relation.optString("type") != "performance") continue
            val work = relation.optJSONObject("work") ?: continue
            val workRelations = work.optJSONArray("relations") ?: continue
            for (j in 0 until workRelations.length()) {
                val workRelation = workRelations.optJSONObject(j) ?: continue
                if (workRelation.optString("type") != "composer") continue
                val name = workRelation.optJSONObject("artist")
                    ?.optString("name", "")
                    ?.takeIf { it.isNotBlank() }
                    ?: continue
                composers += name
            }
        }
        return composers.joinToString(", ").takeIf { it.isNotEmpty() }
    }

    /**
     * **Confident recording→track match.**
     * [mediaArray]
     * is ONE release's own `media[]` array (from a `+media`-extended
     * recording lookup) — MusicBrainz pre-filters every `media[].tracks[]`
     * entry it returns to THIS recording server-side (no manual title/
     * position matching needed). Aggregates the total track-entry count
     * ACROSS every media block in [mediaArray]:
     *  - exactly 1 -> confident; returns that ONE track's own disc position
     *    ([ConfidentTrackPosition.discNumber] = its parent media's
     *    `position`), track position ([ConfidentTrackPosition.trackNumber] =
     *    the track's own `position` — the reliable always-integer ordinal,
     *    never the display-label `number`, which can be non-numeric on some
     *    media formats e.g. vinyl `"A1"`), and that media's own `format`
     *    ([ConfidentTrackPosition.mediaFormat]).
     *  - 0 or >1 -> non-confident; ALL THREE null (never `tracks[0]` on an
     *    ambiguous match).
     *
     * `null`/absent `mediaArray` (no `media` key at all, or every entry
     * malformed) is the same as a 0-count aggregate — all three null.
     */
    private data class ConfidentTrackPosition(
        val discNumber: Int?,
        val trackNumber: Int?,
        val mediaFormat: String?,
    )

    private fun resolveConfidentTrackPosition(mediaArray: org.json.JSONArray?): ConfidentTrackPosition {
        if (mediaArray == null) return ConfidentTrackPosition(null, null, null)
        var matchCount = 0
        var matchedDiscNumber: Int? = null
        var matchedTrackNumber: Int? = null
        var matchedMediaFormat: String? = null
        for (i in 0 until mediaArray.length()) {
            val mediaEntry = mediaArray.optJSONObject(i) ?: continue
            val tracks = mediaEntry.optJSONArray("tracks") ?: continue
            for (j in 0 until tracks.length()) {
                val track = tracks.optJSONObject(j) ?: continue
                matchCount++
                if (matchCount == 1) {
                    matchedDiscNumber = optIntOrNull(mediaEntry, "position")
                    matchedTrackNumber = optIntOrNull(track, "position")
                    matchedMediaFormat = mediaEntry.optString("format", "").takeIf { it.isNotBlank() }
                }
            }
        }
        return if (matchCount == 1) {
            ConfidentTrackPosition(matchedDiscNumber, matchedTrackNumber, matchedMediaFormat)
        } else {
            // 0 (no match) or >1 (ambiguous) — never a guess.
            ConfidentTrackPosition(null, null, null)
        }
    }

    /** `null`-safe integer read — [JSONObject.optInt] returns `0` for both
     *  a genuinely-absent key AND a present `0` value, which would
     *  misrepresent a missing MusicBrainz `position` as position 0. Checked
     *  presence via [JSONObject.has]/[JSONObject.isNull] instead. */
    private fun optIntOrNull(obj: JSONObject, key: String): Int? =
        if (obj.has(key) && !obj.isNull(key)) obj.optInt(key) else null

    /**
     * **PRODUCER/MIXER/ENGINEER.** Walks the recording's own
     * top-level `relations[]` — the SAME array [parseComposer] walks for its
     * `type == "performance"` descent into a work — but reads the
     * RECORDING-level entries directly this time (`target-type == "artist"`,
     * `artist.name`), never descending into a nested `work`:
     *  - `type == "producer"` -> [ConfidentTrackPosition]-sibling
     *    [RecordingCredits.producer].
     *  - `type == "mix"` -> [RecordingCredits.mixer]. **Canonical MusicBrainz
     *    relation type is `"mix"`, NOT `"mixer"`** (load-
     *    bearing — a `"mixer"` string match would silently never fire).
     *  - `type` in `{engineer, recording, editor, balance, programming,
     *    sound, audio}` -> [RecordingCredits.engineer] (the "engineer"
     *    umbrella). MusicBrainz DOES
     *    carry a standalone generic `"engineer"` relation type (UUID
     *    `5dcc52af-...`, confirmed live against MetaBrainz's own Picard
     *    parser, `mbjson.py` `_ARTIST_REL_TYPES`); that
     *    bare type is likely the MOST COMMON engineer credit. The other six
     *    subtypes are additional engineer-family members alongside it, not a
     *    substitute for it.
     * Multiple distinct artists per role join into one display string (same
     * dedup, order-preserving, `", "`-joined discipline [parseComposer]
     * already uses). `mastering-engineer` is deliberately OUT
     * (MB-deprecated at recording level). Every field null when [json]'s
     * `relations[]` carries no
     * matching entry — an honest absence, never a fabricated blank.
     */
    private data class RecordingCredits(val producer: String?, val mixer: String?, val engineer: String?)

    private val ENGINEER_RELATION_TYPES =
        setOf("engineer", "recording", "editor", "balance", "programming", "sound", "audio")

    private fun parseRecordingCredits(json: JSONObject): RecordingCredits {
        val relations = json.optJSONArray("relations") ?: return RecordingCredits(null, null, null)
        val producers = LinkedHashSet<String>()
        val mixers = LinkedHashSet<String>()
        val engineers = LinkedHashSet<String>()
        for (i in 0 until relations.length()) {
            val relation = relations.optJSONObject(i) ?: continue
            if (relation.optString("target-type") != "artist") continue
            val name = relation.optJSONObject("artist")
                ?.optString("name", "")
                ?.takeIf { it.isNotBlank() }
                ?: continue
            when (relation.optString("type")) {
                "producer" -> producers += name
                "mix" -> mixers += name
                in ENGINEER_RELATION_TYPES -> engineers += name
            }
        }
        return RecordingCredits(
            producer = producers.joinToString(", ").takeIf { it.isNotEmpty() },
            mixer = mixers.joinToString(", ").takeIf { it.isNotEmpty() },
            engineer = engineers.joinToString(", ").takeIf { it.isNotEmpty() },
        )
    }

    /**
     * Join a MusicBrainz `artist-credit` array into one display string.
     * Each element carries `name` (the credited display
     * name, which may differ from the underlying artist's canonical name)
     * and `joinphrase` (the separator text that follows THIS credit before
     * the next one — e.g. `" feat. "`, `" & "` — already includes whatever
     * spacing/punctuation MusicBrainz intends, concatenated verbatim, never
     * re-inserted). Returns null for a null/empty/unparseable array — an
     * honest absence, never a fabricated blank (an empty/whitespace fetched
     * value is no data).
     */
    private fun joinArtistCredit(creditArray: org.json.JSONArray?): String? {
        if (creditArray == null || creditArray.length() == 0) return null
        val builder = StringBuilder()
        val lastIndex = creditArray.length() - 1
        for (i in 0 until creditArray.length()) {
            val credit = creditArray.optJSONObject(i) ?: continue
            builder.append(credit.optString("name", ""))
            // joinphrase is the separator FOLLOWING this credit, before the
            // next one — the LAST credit's joinphrase is trailing and must
            // never be appended, even when MB data carries a non-empty one
            // (a dangling separator like "Nirvana," that .trim() can't strip).
            if (i < lastIndex) {
                builder.append(credit.optString("joinphrase", ""))
            }
        }
        return builder.toString().trim().takeIf { it.isNotEmpty() }
    }

    companion object {
        internal const val BASE_URL = "https://musicbrainz.org"

        /** Process-wide singleton. See
         *  [AcoustIdApiClient.shared]'s own KDoc for the full construction-
         *  site-hoist rationale; identical here, mirrored verbatim.
         *  **Intentionally process-lifetime** — the backing [OkHttpClient]
         *  is never torn down; no per-worker lifecycle should be assumed. */
        val shared: MusicBrainzApiClient by lazy { MusicBrainzApiClient() }
    }
}

/** Outcome of [MusicBrainzApiClient.lookupRecording]. */
sealed class MusicBrainzRecordingResult {
    /**
     * MusicBrainz answered successfully. [releaseMbid] is null when the
     * recording carries no associated release (honest absence).
     *
     * **Fetched fields — all nullable, all parsed from the SAME
     * response as [releaseMbid], never a second call.** An honest absence
     * (field missing/blank in the MusicBrainz response) is null, never a
     * fabricated blank string. [fetchedAlbum] and [fetchedAlbumArtist] are
     * only ever non-null when [releaseMbid] is also non-null — both are
     * properties of the resolved release, not the bare recording.
     *
     * **Disc/track are release-grain** — carried on [ReleaseCandidate],
     * not here; see [MusicBrainzApiClient] class KDoc.
     */
    data class Resolved(
        val releaseMbid: String?,
        /** The recording's own `title` — present independent of whether a
         *  release resolved at all. */
        val fetchedTitle: String? = null,
        /** The recording's `artist-credit` array, joined into one display
         *  string (name + joinphrase per credit, concatenated verbatim). */
        val fetchedArtist: String? = null,
        /** The resolved release's (`releases[0]`, same selection as
         *  [releaseMbid]) own `title` — null whenever [releaseMbid] is
         *  null. */
        val fetchedAlbum: String? = null,
        /** The resolved release's `artist-credit`, joined the same way as
         *  [fetchedArtist]; falls back to [fetchedArtist] (the recording's
         *  own credit) when the release itself carries none. */
        val fetchedAlbumArtist: String? = null,
        /** The first 4 characters of the resolved release's `date`, when
         *  those 4 characters are all digits (a MusicBrainz date may be
         *  partial — `"1991"`, `"1991-09"`, `"1991-09-10"` — all yield the
         *  same year). Null when absent or malformed — never a lossy Int
         *  parse (stored as `String?`). */
        val fetchedYear: String? = null,
        /** EVERY resolvable release
         *  MusicBrainz's `releases[]` array carried for this recording, in
         *  response order — the full candidate set (class KDoc,
         *  [MusicBrainzApiClient]). Empty exactly when [releaseMbid] is
         *  null. [releaseMbid]/[fetchedAlbum]/[fetchedAlbumArtist]/
         *  [fetchedYear] above always mirror `releaseCandidates.first()` —
         *  kept for callers that read only the singular fields. */
        val releaseCandidates: List<ReleaseCandidate> = emptyList(),
        /** The recording's single
         *  highest vote-`count` genre ([MusicBrainzApiClient.parseGenre]'s own
         *  KDoc). Recording-scoped like [fetchedTitle]/[fetchedArtist] — never
         *  gated on [releaseMbid]. Null on honest absence. */
        val fetchedGenre: String? = null,
        /** The recording's primary
         *  ISRC ([MusicBrainzApiClient.parseIsrc]'s own KDoc). Recording-scoped.
         *  Null on honest absence. */
        val fetchedIsrc: String? = null,
        /** The recording's composer(s),
         *  resolved via the work-rels/artist-rels/work-level-rels walk
         *  ([MusicBrainzApiClient.parseComposer]'s own KDoc). Recording-scoped.
         *  Null on honest absence (coverage sparse by design). */
        val fetchedComposer: String? = null,
        /** **Recording-grain.**
         *  The recording's producer credit(s)
         *  ([MusicBrainzApiClient.parseRecordingCredits]'s own KDoc).
         *  Recording-scoped like [fetchedComposer] — carried through even on
         *  an unresolved/no-release recording. Null on honest absence. */
        val fetchedProducer: String? = null,
        /** **Recording-grain.** The recording's mix
         *  credit(s) (`relations[].type == "mix"`,
         *  [MusicBrainzApiClient.parseRecordingCredits]'s own KDoc).
         *  Recording-scoped. Null on honest absence. */
        val fetchedMixer: String? = null,
        /** **Recording-grain.** The recording's
         *  engineer credit(s) (the multi-subtype umbrella,
         *  [MusicBrainzApiClient.parseRecordingCredits]'s own KDoc).
         *  Recording-scoped. Null on honest absence. */
        val fetchedEngineer: String? = null,
    ) : MusicBrainzRecordingResult()

    /** Non-2xx HTTP response, or an unparseable body. [code] is the HTTP
     *  status, or `-1` for a malformed body on an otherwise successful
     *  response. */
    data class Error(val code: Int) : MusicBrainzRecordingResult()

    /**
     * **Feature-fatal.** HTTP 401/403 — see
     * [com.voxmachinaaudio.player.data.enrichment.network.AcoustIdLookupResult.FeatureFatal]'s
     * own KDoc for the shared pass-abandon posture
     * [com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchPass]
     * applies uniformly across all three network clients. [reason] is
     * diagnostic-only (log, never UI).
     */
    data class FeatureFatal(val reason: String) : MusicBrainzRecordingResult()

    /**
     * **Transient, rate-limited.** HTTP 429 or 503.
     * [retryAfterMs] is the server's own `Retry-After` hint (milliseconds),
     * or `null` when absent/unparseable.
     */
    data class RateLimited(val retryAfterMs: Long?) : MusicBrainzRecordingResult()
}
