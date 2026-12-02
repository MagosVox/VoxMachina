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

import com.voxmachinaaudio.player.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONException
import org.json.JSONObject
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.format.ResolverStyle
import java.util.concurrent.TimeUnit

/**
 * Discogs `/database/search` + read-only resource (`/releases`, `/masters`,
 * `/artists`) client — `Doctrine/bounded_egress_paths.md` Path V.
 *
 * **Shape mirrors [AcoustIdApiClient] / [MusicBrainzApiClient]:**
 * thin OkHttp wrapper, all I/O on
 * [Dispatchers.IO], [org.json.JSONObject] parsing, no third-party
 * serialization dependency, process-wide [shared] singleton (construction-
 * site hoist, same rationale as [AcoustIdApiClient.shared]'s own KDoc).
 *
 * **DEFAULT auth ONLY — Consumer Key/Secret via the `Authorization`
 * HEADER, never the query string** (Path V "no request signing").
 * `Authorization: Discogs key=<key>, secret=<secret>`. **No OAuth
 * construction here** — the opt-in "Connect Discogs" OAuth 1.0a upgrade
 * (PLAINTEXT `oauth_signature`) is separate scope; this class carries no
 * `oauth_*` parameter, no token, no signer.
 *
 * **Rate-limited through [EnrichmentHostRateLimiter.Host.DISCOGS]** — every
 * call to [search]/[fetchRelease]/[fetchMaster]/[fetchArtist] funnels
 * through the single process-wide gate, classifying a 429/503
 * response via the caller's own
 * [EnrichmentHostRateLimiter.isSuspended]/[EnrichmentHostRateLimiter.recordSuspension] —
 * Discogs carries no documented `Retry-After` header of its own, so a
 * 429/503 falls back to [EnrichmentHostRateLimiter]'s own headerless
 * suspension margin exactly as [RetryAfterParser.parseMillis] already
 * degrades for any host that sends no (or an unparseable) hint. **This
 * class does NOT read `X-Discogs-Ratelimit-Remaining`** — Path V names that
 * header only as an OPTIONAL,
 * proactive-throttle refinement over the strict min-interval spacing
 * [EnrichmentHostRateLimiter.Host.DISCOGS] already enforces unconditionally;
 * this class
 * relies entirely on the 429 HTTP status classification above, which is
 * sufficient for the rate-discipline requirement. Consulting
 * `-Remaining` to throttle BEFORE a 429 is ever received is unbuilt work,
 * not a gap in what THIS class claims to do.
 *
 * **`followRedirects(false)`/`followSslRedirects(false)` — a security
 * posture, not incidental.** The
 * `Authorization` header carries the Discogs Consumer Secret (default
 * mode) or, in OAuth mode, the listener's own OAuth token/PLAINTEXT
 * signature — OkHttp's default redirect-following behavior
 * forwards sensitive request headers, INCLUDING `Authorization`, to
 * whatever host a redirect response names, which could leak that secret to
 * an unintended third party if Discogs (or anything on the network path)
 * ever answered with a 3xx. Disabling automatic redirects means any 3xx
 * response is treated as an ordinary non-2xx failure by
 * [classifyHttpFailure]/[classifyResourceHttpFailure] — never silently
 * followed with the secret still attached. Mirrors
 * [AcoustIdApiClient]'s own `followRedirects(false)` posture (that class's
 * own `client` default), applied here for the identical reason.
 *
 * **Reuses [MusicBrainzUserAgentInterceptor]** (the class inside
 * `EnrichmentUserAgentInterceptor.kt`) verbatim — same rationale as its own
 * KDoc already documents for [AcoustIdApiClient]: Discogs imposes no
 * MusicBrainz-style contact-URL requirement of its own, but there is no
 * reason for it to see a bare OkHttp-default UA when the sibling
 * hosts already see a descriptive one.
 */
class DiscogsApiClient(
    private val consumerKey: String = BuildConfig.DISCOGS_CONSUMER_KEY,
    private val consumerSecret: String = BuildConfig.DISCOGS_CONSUMER_SECRET,
    private val client: OkHttpClient = OkHttpClient.Builder()
        .addInterceptor(MusicBrainzUserAgentInterceptor())
        .followRedirects(false)
        .followSslRedirects(false)
        // Same bounded-timeout posture as AcoustIdApiClient/MusicBrainzApiClient
        // — an unbounded stall would hold the single Host.DISCOGS mutex
        // indefinitely, serializing-blocking every OTHER row targeting this
        // host behind it.
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .build(),
    private val baseUrl: String = BASE_URL,
) {

    /**
     * Search Discogs' `/database/search` for release candidates matching
     * [artist]/[album]. Requests `type=release` — the match engine targets
     * releases, never masters/artists directly (those resource endpoints
     * exist for a later resolve step against an already-chosen release
     * candidate).
     *
     * **Mandatory structured `artist=`/`release_title=` ONLY, no `q`, no
     * `year`, no `track`.** AND-stacking `q="<artist> <album> <title>"` +
     * `artist=` + `release_title=` + exact `year=` fails: Discogs requires ALL
     * of them to match a release, so real tags (reissue years,
     * `"(Remastered)"`, `"feat."`, disambiguation) returned near-universal
     * zero results (field-confirmed: ≈1 match / 800+ songs). **Inclusion is
     * decided SOLELY by this search**: [artist] and [album],
     * normalized via [DiscogsQueryNormalizer] (diacritic-preserving —
     * never [DiscogsTextSimilarity.normalize], which accent-folds and is
     * load-bearing for a SEPARATE, comparison-time concern). Everything
     * else Discogs' search response DOES carry (catalog number, year,
     * format) is a LOCAL scoring/priority input only
     * ([com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsMatchEngine.scoreCandidates]) —
     * never a server-side filter. **Both [artist] and [album] are
     * MANDATORY for a real request** — a blank album (the "album-less
     * edge") is an honest local no-match, never a request sent with
     * `release_title=` absent or empty; [DiscogsAdmissionCandidateDao]'s own
     * admission floor (artist AND title, album never required) means a song
     * can reach this call with no album tag at all, and that is treated
     * as a genuine No Match, not a rescue into
     * another search shape (a missing album is AcoustID's own leg to fill
     * first, so Discogs picks it up on the NEXT pass once it's present).
     *
     * **DEFAULT-mode auth is REQUIRED for `/database/search`** (Path V: "GET,
     * requires authentication") — a blank key/secret is FEATURE-FATAL
     * fail-fast, mirroring [AcoustIdApiClient.lookup]'s own blank-key
     * short-circuit: no request is issued, no rate-limit slot spent to learn
     * what a local check already knows.
     */
    suspend fun search(artist: String, album: String): DiscogsSearchResult =
        withContext(Dispatchers.IO) {
            if (consumerKey.isBlank() || consumerSecret.isBlank()) {
                return@withContext DiscogsSearchResult.FeatureFatal(FEATURE_FATAL_BLANK_CREDENTIALS)
            }
            val normalizedArtist = com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsQueryNormalizer.normalizeArtist(artist)
            val normalizedAlbum = com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsQueryNormalizer.normalizeAlbum(album)
            if (normalizedArtist.isBlank() || normalizedAlbum.isBlank()) {
                // The mandatory primary search requires BOTH artist=
                // and release_title= — an honest local "nothing to search
                // for" (the album-less edge, or a genuinely blank
                // artist), never a request sent with either param absent.
                return@withContext DiscogsSearchResult.NoMatch
            }
            val url = "$baseUrl/database/search".toHttpUrl().newBuilder()
                .addQueryParameter("artist", normalizedArtist)
                .addQueryParameter("release_title", normalizedAlbum)
                .addQueryParameter("type", "release")
                .build()
            val request = Request.Builder().url(url)
                .header("Authorization", authorizationHeader())
                .get()
                .build()

            val response = EnrichmentHostRateLimiter.withHostThrottle(EnrichmentHostRateLimiter.Host.DISCOGS) {
                client.newCall(request).executeCancellable()
            }
            response.use { r ->
                val body = r.body.string()
                if (!r.isSuccessful) {
                    return@withContext classifyHttpFailure(r.code, r.header("Retry-After"))
                }
                parseSearchResponse(body)
            }
        }

    /** GET `/releases/{id}` — one of the three resource endpoints Path V
     *  names ("the read-only resource endpoints release, master, artist").
     *  Resolves the
     *  fuller release record (label, catalog number, genre/style, notes)
     *  behind a search hit's `resourceUrl`/numeric id, for a later gate's
     *  resolve step to enrich a chosen candidate beyond what `/database/
     *  search`'s own summary fields already carry. */
    suspend fun fetchRelease(releaseId: Long): DiscogsResourceResult = fetchResource("releases", releaseId, ::parseReleaseResource)

    /** GET `/masters/{id}` — Path V's second resource endpoint. Used when a
     *  release candidate's `master_id` is present and a caller wants the
     *  master's own genre/style/year (the release-group-equivalent
     *  aggregate) rather than one specific pressing's. */
    suspend fun fetchMaster(masterId: Long): DiscogsResourceResult = fetchResource("masters", masterId, ::parseReleaseResource)

    /** GET `/artists/{id}` — Path V's third resource endpoint. Resolves an
     *  artist's canonical Discogs display name (disambiguating a search
     *  result's own credited name, which may carry a Discogs numeric
     *  disambiguation suffix like `"Artist (2)"`). */
    suspend fun fetchArtist(artistId: Long): DiscogsResourceResult = fetchResource("artists", artistId, ::parseArtistResource)

    private suspend fun fetchResource(
        segment: String,
        id: Long,
        parse: (JSONObject) -> DiscogsResourceResult,
    ): DiscogsResourceResult = withContext(Dispatchers.IO) {
        if (consumerKey.isBlank() || consumerSecret.isBlank()) {
            return@withContext DiscogsResourceResult.FeatureFatal(FEATURE_FATAL_BLANK_CREDENTIALS)
        }
        val url = baseUrl.toHttpUrl().newBuilder()
            .addPathSegment(segment)
            .addPathSegment(id.toString())
            .build()
        val request = Request.Builder().url(url)
            .header("Authorization", authorizationHeader())
            .get()
            .build()

        val response = EnrichmentHostRateLimiter.withHostThrottle(EnrichmentHostRateLimiter.Host.DISCOGS) {
            client.newCall(request).executeCancellable()
        }
        response.use { r ->
            val body = r.body.string()
            if (!r.isSuccessful) {
                return@withContext classifyResourceHttpFailure(r.code, r.header("Retry-After"))
            }
            val json = try {
                JSONObject(body)
            } catch (e: JSONException) {
                return@withContext DiscogsResourceResult.Error(code = -1)
            }
            parse(json)
        }
    }

    /**
     * `Authorization: Discogs key=<key>, secret=<secret>` — Path V
     * "the header, NEVER the query-string form". Never logged: any OkHttp
     * logging interceptor attached elsewhere in this codebase must redact
     * this header for Discogs requests — this
     * class attaches no logging interceptor of its own.
     */
    private fun authorizationHeader(): String = "Discogs key=$consumerKey, secret=$consumerSecret"

    private fun classifyHttpFailure(code: Int, retryAfterHeader: String?): DiscogsSearchResult = when (code) {
        401, 403 -> DiscogsSearchResult.FeatureFatal("discogs_http_$code")
        429, 503 -> DiscogsSearchResult.RateLimited(RetryAfterParser.parseMillis(retryAfterHeader))
        else -> DiscogsSearchResult.Error(code)
    }

    private fun classifyResourceHttpFailure(code: Int, retryAfterHeader: String?): DiscogsResourceResult = when (code) {
        401, 403 -> DiscogsResourceResult.FeatureFatal("discogs_http_$code")
        404 -> DiscogsResourceResult.NotFound
        429, 503 -> DiscogsResourceResult.RateLimited(RetryAfterParser.parseMillis(retryAfterHeader))
        else -> DiscogsResourceResult.Error(code)
    }

    private fun parseSearchResponse(body: String): DiscogsSearchResult {
        val json = try {
            JSONObject(body)
        } catch (e: JSONException) {
            return DiscogsSearchResult.Error(code = -1)
        }
        val results = json.optJSONArray("results")
        if (results == null || results.length() == 0) return DiscogsSearchResult.NoMatch
        val candidates = mutableListOf<DiscogsSearchCandidate>()
        for (i in 0 until results.length()) {
            val result = results.optJSONObject(i) ?: continue
            val discogsId = result.optLong("id", -1L).takeIf { it > 0 } ?: continue
            val genres = result.optJSONArray("genre")?.let(::stringList) ?: emptyList()
            val styles = result.optJSONArray("style")?.let(::stringList) ?: emptyList()
            val labels = result.optJSONArray("label")?.let(::stringList) ?: emptyList()
            candidates += DiscogsSearchCandidate(
                discogsReleaseId = discogsId,
                title = result.optString("title", "").takeIf { it.isNotBlank() },
                year = result.optString("year", "").takeIf { it.isNotBlank() },
                genres = genres,
                styles = styles,
                labels = labels,
                catalogNumber = result.optString("catno", "").takeIf { it.isNotBlank() },
                country = result.optString("country", "").takeIf { it.isNotBlank() },
                resourceUrl = result.optString("resource_url", ""),
                rank = i,
                // Already present in this SAME response,
                // zero extra calls. cover_image (the larger image) preferred
                // over thumb; both are Discogs' own i.discogs.com CDN URLs.
                imageUrl = result.optString("cover_image", "").takeIf { it.isNotBlank() }
                    ?: result.optString("thumb", "").takeIf { it.isNotBlank() },
            )
        }
        return if (candidates.isEmpty()) DiscogsSearchResult.NoMatch else DiscogsSearchResult.Matched(candidates)
    }

    private fun parseReleaseResource(json: JSONObject): DiscogsResourceResult {
        val genres = json.optJSONArray("genres")?.let(::stringList) ?: emptyList()
        val styles = json.optJSONArray("styles")?.let(::stringList) ?: emptyList()
        val labelsArray = json.optJSONArray("labels")
        val labels = mutableListOf<String>()
        var catalogNumber: String? = null
        if (labelsArray != null) {
            for (i in 0 until labelsArray.length()) {
                val label = labelsArray.optJSONObject(i) ?: continue
                label.optString("name", "").takeIf { it.isNotBlank() }?.let(labels::add)
                if (catalogNumber == null) {
                    catalogNumber = label.optString("catno", "").takeIf { it.isNotBlank() }
                }
            }
        }
        return DiscogsResourceResult.Resolved(
            title = json.optString("title", "").takeIf { it.isNotBlank() },
            year = json.optInt("year", 0).takeIf { it > 0 }?.toString(),
            genres = genres,
            styles = styles,
            labels = labels,
            catalogNumber = catalogNumber,
            tracklist = json.optJSONArray("tracklist")?.let(::parseTracklist) ?: emptyList(),
            releaseDate = parseReleasedDate(json.optString("released", "")),
            barcode = parseBarcode(json.optJSONArray("identifiers")),
            media = parseMedia(json.optJSONArray("formats")),
            extraArtists = json.optJSONArray("extraartists")?.let(::parseExtraArtists) ?: emptyList(),
        )
    }

    private fun parseArtistResource(json: JSONObject): DiscogsResourceResult = DiscogsResourceResult.Resolved(
        title = json.optString("name", "").takeIf { it.isNotBlank() },
        year = null,
        genres = emptyList(),
        styles = emptyList(),
        labels = emptyList(),
        catalogNumber = null,
        tracklist = emptyList(),
        releaseDate = null,
        barcode = null,
        media = null,
        extraArtists = emptyList(),
    )

    /**
     * Discogs' own `released` field.
     * ⚠️ **NOT reliably clean ISO** (live-verified): Discogs
     * emits `"00"` placeholders for an unknown month or day (e.g.
     * `"1987-07-00"`), and sometimes only a bare year (`"1987"`) or
     * year-month (`"1987-07"`). This parser accepts ONLY a full,
     * genuinely-complete, CALENDRICALLY-VALID `YYYY-MM-DD` — the regex
     * pre-filter alone (`MM` in `01..12`, `DD` in `01..31`) lets impossible
     * dates like `"1987-02-30"`/`"1987-04-31"` (and non-leap `"2023-02-29"`)
     * through uniformly; [RELEASED_DATE_FORMATTER]'s
     * [ResolverStyle.STRICT] resolve rejects those with real per-month/leap-
     * year day counts. Every partial/placeholder/impossible shape returns
     * `null`, NEVER a fabricated or calendrically-wrong day (engine "never
     * fabricate" doctrine). `internal` for
     * test visibility.
     */
    internal fun parseReleasedDate(raw: String): String? {
        val trimmed = raw.trim()
        if (!RELEASED_DATE_REGEX.matches(trimmed)) return null
        return try {
            LocalDate.parse(trimmed, RELEASED_DATE_FORMATTER)
            trimmed
        } catch (e: DateTimeParseException) {
            null
        }
    }

    /** `identifiers[]` type=Barcode -> the FIRST barcode value present (an
     *  honest single pick, never a fabricated combine of multiple). `null`
     *  when no `identifiers[]` entry is typed `"Barcode"` at all. */
    private fun parseBarcode(identifiers: org.json.JSONArray?): String? {
        if (identifiers == null) return null
        for (i in 0 until identifiers.length()) {
            val identifier = identifiers.optJSONObject(i) ?: continue
            if (!identifier.optString("type", "").equals("Barcode", ignoreCase = true)) continue
            val value = identifier.optString("value", "").takeIf { it.isNotBlank() }
            if (value != null) return value
        }
        return null
    }

    /**
     * `formats[]` (name + descriptions) -> MEDIA — e.g.
     * `"Vinyl (Album, Stereo)"`: one format's own
     * `descriptions[]` joined `", "` inside parens (when present), MULTIPLE
     * formats (a rare multi-format release, e.g. "CD + DVD") joined `"; "`
     * (the permanent multi-value on-disk convention). `null`
     * when `formats[]` is absent/empty or every entry lacks a usable `name`.
     */
    private fun parseMedia(formats: org.json.JSONArray?): String? {
        if (formats == null) return null
        val parts = mutableListOf<String>()
        for (i in 0 until formats.length()) {
            val format = formats.optJSONObject(i) ?: continue
            val name = format.optString("name", "").takeIf { it.isNotBlank() } ?: continue
            val descriptions = format.optJSONArray("descriptions")?.let(::stringList) ?: emptyList()
            parts += if (descriptions.isNotEmpty()) "$name (${descriptions.joinToString(", ")})" else name
        }
        return parts.takeIf { it.isNotEmpty() }?.joinToString("; ")
    }

    /**
     * `extraartists[]` -> raw [com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsExtraArtistEntry]
     * rows — raw and UNFILTERED (the curated role allow-list +
     * release/track scoping is
     * [com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsMatchEngine.normalizeCredits]'s
     * own job, one layer up, mirroring [parseTracklist]'s own "this bridge
     * deliberately does NOT filter" posture). An entry with no usable `name`
     * OR no `role` is skipped entirely — genuinely no usable credit, not a
     * row a caller could ever act on.
     */
    private fun parseExtraArtists(array: org.json.JSONArray): List<com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsExtraArtistEntry> {
        val out = mutableListOf<com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsExtraArtistEntry>()
        for (i in 0 until array.length()) {
            val row = array.optJSONObject(i) ?: continue
            val name = row.optString("name", "").takeIf { it.isNotBlank() } ?: continue
            val role = row.optString("role", "").takeIf { it.isNotBlank() } ?: continue
            val tracks = row.optString("tracks", "")
            out += com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsExtraArtistEntry(
                name = name,
                role = role,
                tracks = tracks,
            )
        }
        return out
    }

    /**
     * Parses `/releases/{id}`'s own `tracklist[]`
     * (Discogs' documented response shape: each
     * entry carries `position`/`title`/`artists[].name`, plus a `type_`
     * discriminator this bridge deliberately does NOT filter on — sub-tracks/
     * headings/index tracks all still surface here as raw rows;
     * [com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsTrackMatcher]/
     * [com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsTrackPositionParser]
     * are the layer that conservatively refuses to match against an
     * unparseable/ambiguous row, not this parse step). An entry with no
     * `position` AND no `title` is skipped entirely — genuinely no usable
     * content, not a track row at all (Discogs occasionally emits a
     * heading-only row with neither).
     */
    private fun parseTracklist(array: org.json.JSONArray): List<com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsTrackEntry> {
        val out = mutableListOf<com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsTrackEntry>()
        for (i in 0 until array.length()) {
            val row = array.optJSONObject(i) ?: continue
            val position = row.optString("position", "").takeIf { it.isNotBlank() }
            val title = row.optString("title", "").takeIf { it.isNotBlank() }
            if (position == null && title == null) continue
            val artistsArray = row.optJSONArray("artists")
            val artists = mutableListOf<String>()
            if (artistsArray != null) {
                for (j in 0 until artistsArray.length()) {
                    val artistObj = artistsArray.optJSONObject(j) ?: continue
                    artistObj.optString("name", "").takeIf { it.isNotBlank() }?.let(artists::add)
                }
            }
            out += com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsTrackEntry(
                position = position,
                title = title,
                artists = artists,
            )
        }
        return out
    }

    private fun stringList(array: org.json.JSONArray): List<String> {
        val values = mutableListOf<String>()
        for (i in 0 until array.length()) {
            array.optString(i, "").takeIf { it.isNotBlank() }?.let(values::add)
        }
        return values
    }

    companion object {
        internal const val BASE_URL = "https://api.discogs.com"

        /** Full `YYYY-MM-DD` only — [parseReleasedDate]'s own guard against
         *  Discogs' `"00"`-placeholder / year-only / year-month partials. A
         *  regex-only shape check (no calendar semantics of its own) —
         *  [RELEASED_DATE_FORMATTER] does the actual calendrical validation. */
        private val RELEASED_DATE_REGEX = Regex("^(\\d{4})-(\\d{2})-(\\d{2})$")

        /** [ResolverStyle.STRICT] `uuuu-MM-dd` formatter — [parseReleasedDate]'s
         *  own calendar-correctness gate: rejects calendrically
         *  impossible dates the regex alone can't see (`"1987-02-30"`,
         *  `"1987-04-31"`, non-leap-year `"2023-02-29"`), while still
         *  accepting genuine leap days (`"2024-02-29"`). */
        private val RELEASED_DATE_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("uuuu-MM-dd").withResolverStyle(ResolverStyle.STRICT)

        /** [DiscogsSearchResult.FeatureFatal.reason] / [DiscogsResourceResult.FeatureFatal.reason]
         *  for a blank/missing Consumer Key or Secret — mirrors
         *  [AcoustIdApiClient.FEATURE_FATAL_BLANK_API_KEY]'s own fail-fast
         *  posture. */
        internal const val FEATURE_FATAL_BLANK_CREDENTIALS = "discogs_blank_credentials"

        /** Process-wide singleton — mirrors [AcoustIdApiClient.shared] /
         *  [MusicBrainzApiClient.shared]'s own construction-site-hoist
         *  rationale verbatim. Intentionally process-lifetime — never torn
         *  down. */
        val shared: DiscogsApiClient by lazy { DiscogsApiClient() }
    }
}

/** One `/database/search` release candidate, in Discogs' own response
 *  order — the match engine's input. **NO
 *  numeric relevance/score field** — Discogs' search endpoint returns an
 *  ORDERED list with no score of its own; [rank] is
 *  the sole ordering signal this class carries. [com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsMatchEngine]
 *  derives the actual relevance/confidence field from [rank] plus a local
 *  string-similarity heuristic against the query tags — never from this
 *  class. */
data class DiscogsSearchCandidate(
    /** Discogs' own numeric release id — the `/releases/{id}` resource key. */
    val discogsReleaseId: Long,
    /** Discogs' own composite display title, typically `"Artist - Album"` —
     *  raw, unsplit; a later gate's UI/apply layer decides how to present
     *  it. Null on an honest absence. */
    val title: String?,
    /** 4-digit release year as Discogs' search response carries it (already
     *  a string in the wire format — no lossy Int parse). Null on an honest
     *  absence. */
    val year: String?,
    /** Genre tag list, Discogs' own broad taxonomy (`"Rock"`, `"Electronic"`
     *  ...). Empty when absent. */
    val genres: List<String>,
    /** Style tag list, Discogs' own finer taxonomy (`"Ambient"`,
     *  `"Shoegaze"` ...). Empty when absent. */
    val styles: List<String>,
    /** Label name list. Empty when absent. */
    val labels: List<String>,
    /** Catalog number, when Discogs' search response carries one for this
     *  hit. Null on an honest absence. */
    val catalogNumber: String?,
    /** ISO-ish country string, Discogs' own free-text field. Null on an
     *  honest absence. */
    val country: String?,
    /** Discogs' own `resource_url` for this hit — the same target
     *  [DiscogsApiClient.fetchRelease] resolves by numeric id. */
    val resourceUrl: String,
    /** This candidate's 0-based position in Discogs' own `results[]`
     *  response order — NOT a computed quality/relevance score (mirrors
     *  [ReleaseCandidate.rank]'s own "ranking is the heresy" posture). */
    val rank: Int,
    /**
     * **Transient Discogs art preview** (an amendment to Path V).
     * Discogs' own `cover_image` field
     * (falling back to the smaller `thumb` when absent) — ZERO extra API
     * calls, this field already rides the SAME `/database/search` response
     * every other field on this class parses. Display-only, never embedded,
     * never persisted (never reaches [com.voxmachinaaudio.player.data.enrichment.EnrichmentArtCache]) —
     * see [com.voxmachinaaudio.player.ui.components.DiscogsEditionPicker]'s
     * own class KDoc for the fetch/display discipline this URL feeds. Null
     * on an honest absence (some Discogs releases carry no image at all).
     * Defaults `null` so existing construction sites (tests)
     * stay source-compatible.
     */
    val imageUrl: String? = null,
)

/** Outcome of [DiscogsApiClient.search]. */
sealed class DiscogsSearchResult {
    /** At least one candidate release — [candidates] in Discogs' own
     *  response order, unranked by this class. */
    data class Matched(val candidates: List<DiscogsSearchCandidate>) : DiscogsSearchResult()

    /** Discogs answered successfully with zero results, OR no usable text
     *  key existed locally to search with at all — both an honest, genuine
     *  "no match" (not a transient failure). */
    data object NoMatch : DiscogsSearchResult()

    /** Non-2xx HTTP response, or an unparseable body. [code] is the HTTP
     *  status, or `-1` for a malformed body on an otherwise successful
     *  response. */
    data class Error(val code: Int) : DiscogsSearchResult()

    /** Feature-fatal — a blank/missing Consumer Key or Secret (never even
     *  sent), or a 401/403. Mirrors [AcoustIdLookupResult.FeatureFatal]'s
     *  own whole-pass-abandon posture — [reason] is diagnostic-only. */
    data class FeatureFatal(val reason: String) : DiscogsSearchResult()

    /** Transient, rate-limited — HTTP 429/503. [retryAfterMs] is a parsed
     *  `Retry-After` hint (Discogs documents none of its own; almost always
     *  `null` in practice, which [EnrichmentHostRateLimiter.recordSuspension]'s
     *  own headerless fallback margin already handles). */
    data class RateLimited(val retryAfterMs: Long?) : DiscogsSearchResult()
}

/** Outcome of [DiscogsApiClient.fetchRelease] / [DiscogsApiClient.fetchMaster] /
 *  [DiscogsApiClient.fetchArtist]. */
sealed class DiscogsResourceResult {
    /** Resolved resource fields — [title] is the release/master title or
     *  the artist's canonical name depending on which fetch* method
     *  produced this result. */
    data class Resolved(
        val title: String?,
        val year: String?,
        val genres: List<String>,
        val styles: List<String>,
        val labels: List<String>,
        val catalogNumber: String?,
        /** The release's own `tracklist[]`,
         *  raw and unmatched (matching against a specific song is
         *  [com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsTrackMatcher]'s
         *  own job, one layer up). Empty for an artist-resource resolve (no
         *  tracklist concept) or a release/master with no tracklist field. */
        val tracklist: List<com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsTrackEntry> = emptyList(),
        /**
         * Discogs' own `released` field, [DiscogsApiClient.parseReleasedDate]-
         * guarded — `null` on any partial/placeholder shape (never a
         * fabricated day), `null` for an artist resolve (no release-date
         * concept there). Append-at-tail (positional-
         * constructor discipline) — defaults `null` so existing
         * construction sites (tests, [parseArtistResource]) stay
         * source-compatible.
         */
        val releaseDate: String? = null,
        /** `identifiers[]` type=Barcode -> the first barcode value present.
         *  `null` on an honest absence. */
        val barcode: String? = null,
        /** `formats[]` name+descriptions, joined per the multi-value
         *  convention (see [DiscogsApiClient.parseMedia]). `null` on an
         *  honest absence. */
        val media: String? = null,
        /** `extraartists[]`, RAW and unfiltered — [DiscogsApiClient.parseExtraArtists]'s
         *  own KDoc: the curated role allow-list + release/track scoping
         *  is [com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsMatchEngine.normalizeCredits]'s
         *  own job, one layer up. Empty for an artist resolve. */
        val extraArtists: List<com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsExtraArtistEntry> = emptyList(),
    ) : DiscogsResourceResult()

    /** The resource id does not exist on Discogs (HTTP 404) — an honest
     *  absence, never retried. */
    data object NotFound : DiscogsResourceResult()

    /** Non-2xx HTTP response, or an unparseable body. */
    data class Error(val code: Int) : DiscogsResourceResult()

    /** Feature-fatal — mirrors [DiscogsSearchResult.FeatureFatal]. */
    data class FeatureFatal(val reason: String) : DiscogsResourceResult()

    /** Transient, rate-limited — mirrors [DiscogsSearchResult.RateLimited]. */
    data class RateLimited(val retryAfterMs: Long?) : DiscogsResourceResult()
}
