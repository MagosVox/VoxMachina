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

import com.voxmachinaaudio.player.network.content.BrowseOutcome
import com.voxmachinaaudio.player.network.content.BrowseResult
import com.voxmachinaaudio.player.network.content.ContentDirectoryBrowser
import com.voxmachinaaudio.player.network.content.ContentDirectoryClient
import com.voxmachinaaudio.player.network.content.DIDLContainer
import com.voxmachinaaudio.player.network.content.DIDLItem
import com.voxmachinaaudio.player.network.content.DIDLResource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [NetworkLibrarySource.browseTracks].
 *
 * Gate 2 mandatory paths per Amendment AD:
 * 1. Pagination completes normally when numberReturned < requestedPageSize
 * 2. Pagination completes normally with Plex totalMatches=-1 (normalized to Int.MAX_VALUE)
 * 3. Pagination hard-cap hit at 500 iterations emits PartialWithError with Log.w
 * 4. Mid-loop NetworkError emits PartialWithError with items-so-far
 * 5. BrowseOutcome.Fault emits Error(isAuthRequired=false)
 * 6. BrowseOutcome.AuthRequired emits Error(isAuthRequired=true, realm populated)
 * 7. BrowseOutcome.Truncated with items emits PartialWithError
 * 8. Items without selectable resource are filtered from pagination
 * 9. allResourcesTranscoded carries through from DIDLItem to NetworkTrack
 * 10. Pagination terminates with PartialWithError when source scope is cancelled between pages
 *
 * Tests use [FakeContentDirectoryBrowser] — an interface implementation that delegates
 * [browse] to a provided lambda, isolating the pagination loop from HTTP concerns.
 * This replaces the previous subclass approach; [ContentDirectoryBrowser] is the
 * DI boundary introduced in the Gate 2 post-audit fix pass.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NetworkLibrarySourceTest {

    // -------------------------------------------------------------------------
    // Fake infrastructure
    // -------------------------------------------------------------------------

    /**
     * Test double for [ContentDirectoryBrowser] that delegates browse calls to
     * [browseImpl]. Each call receives the current (controlUrl, containerId,
     * startingIndex, requestedCount) tuple.
     */
    private class FakeContentDirectoryBrowser(
        private val browseImpl: suspend (
            controlUrl: String,
            containerId: String,
            startingIndex: Int,
            requestedCount: Int,
        ) -> BrowseOutcome,
    ) : ContentDirectoryBrowser {
        override suspend fun browse(
            controlUrl: String,
            containerId: String,
            startingIndex: Int,
            requestedCount: Int,
        ): BrowseOutcome = browseImpl(controlUrl, containerId, startingIndex, requestedCount)
    }

    private fun makeResource(
        uri: String = "http://server/track.flac",
        protocolInfo: String = "http-get:*:audio/flac:DLNA.ORG_CI=0",
    ): DIDLResource = DIDLResource(
        uri = uri,
        protocolInfo = protocolInfo,
        durationMs = 180_000L,
        sizeBytes = 20_000_000L,
        sampleRateHz = 44100,
        bitDepth = 16,
        channelCount = 2,
        bitrateKbps = 900,
    )

    private fun makeItem(
        id: String = "item1",
        title: String = "Track $id",
        allResourcesTranscoded: Boolean = false,
        resources: List<DIDLResource> = listOf(makeResource()),
    ): DIDLItem = DIDLItem(
        id = id,
        parentId = "0",
        title = title,
        artist = null,
        album = null,
        albumArtUri = null,
        resources = resources,
        allResourcesTranscoded = allResourcesTranscoded,
    )

    private fun makeContainer(id: String = "c1"): DIDLContainer = DIDLContainer(
        id = id,
        parentId = "0",
        title = "Container $id",
        childCount = null,
    )

    private fun makeSource(
        browseImpl: suspend (String, String, Int, Int) -> BrowseOutcome,
        serverId: String = "uuid-server",
        friendlyName: String = "Test Server",
        controlUrl: String = "http://server/ContentDirectory/control",
        sourceScope: CoroutineScope = CoroutineScope(SupervisorJob()),
    ): NetworkLibrarySource {
        val browser = FakeContentDirectoryBrowser(browseImpl)
        return NetworkLibrarySource(
            serverId = serverId,
            friendlyName = friendlyName,
            controlUrl = controlUrl,
            contentDirectoryClient = browser,
            scope = sourceScope,
        )
    }

    // -------------------------------------------------------------------------
    // Tests
    // -------------------------------------------------------------------------

    @Test
    fun `pagination completes normally when the declared totalMatches is reached`() = runTest {
        // Two pages: first returns 10 of 15, second returns the remaining 5 —
        // startingIndex + numberReturned reaches totalMatches = terminal (R-2).
        var callCount = 0
        val source = makeSource(
            browseImpl = { _, _, startingIndex, requestedCount ->
                callCount++
                if (startingIndex == 0) {
                    val items = (1..10).map { makeItem(id = "item$it") }
                    BrowseOutcome.Success(
                        BrowseResult(
                            items = items,
                            containers = emptyList(),
                            totalMatches = 15,
                            numberReturned = 10,
                        ),
                    )
                } else {
                    val items = (11..15).map { makeItem(id = "item$it") }
                    BrowseOutcome.Success(
                        BrowseResult(
                            items = items,
                            containers = emptyList(),
                            totalMatches = 15,
                            numberReturned = 5, // < 10 = terminal
                        ),
                    )
                }
            },
        )

        val results = source.browseTracks(containerId = "0", requestedPageSize = 10).toList()

        assertEquals(3, results.size) // Page, Page, Completed
        assertTrue(results[0] is BrowsePageResult.Page)
        assertTrue(results[1] is BrowsePageResult.Page)
        assertTrue(results[2] is BrowsePageResult.Completed)

        val completed = results[2] as BrowsePageResult.Completed
        assertEquals(15, completed.totalTracks)
        assertEquals(0, completed.totalContainers)
        assertEquals(2, callCount)
    }

    @Test
    fun `pagination with Plex totalMatches=-1 normalized to Int MAX_VALUE loops until the empty page`() = runTest {
        // Plex returns totalMatches=-1 (stored as Int.MAX_VALUE = UNKNOWN total).
        // R-2: a short-but-non-empty page with an unknown total is NOT terminal —
        // the loop continues until an empty page.
        var callCount = 0
        val source = makeSource(
            browseImpl = { _, _, startingIndex, _ ->
                callCount++
                if (startingIndex == 0) {
                    val items = (1..3).map { makeItem(id = "track$it") }
                    BrowseOutcome.Success(
                        BrowseResult(
                            items = items,
                            containers = emptyList(),
                            totalMatches = Int.MAX_VALUE, // normalized from -1
                            numberReturned = 3, // short page, total unknown — NOT terminal
                        ),
                    )
                } else {
                    // The empty page is the termination signal for unknown totals.
                    BrowseOutcome.Success(
                        BrowseResult(
                            items = emptyList(),
                            containers = emptyList(),
                            totalMatches = Int.MAX_VALUE,
                            numberReturned = 0,
                        ),
                    )
                }
            },
        )

        val results = source.browseTracks(containerId = "0", requestedPageSize = 5).toList()

        assertEquals(3, results.size) // Page, Page (empty), Completed
        assertTrue(results[0] is BrowsePageResult.Page)
        assertTrue(results[2] is BrowsePageResult.Completed)
        assertEquals(2, callCount)

        val page = results[0] as BrowsePageResult.Page
        assertEquals(3, page.tracks.size)
        val completed = results[2] as BrowsePageResult.Completed
        assertEquals(3, completed.totalTracks)
    }

    @Test
    fun `server-capped short pages continue until the declared total is reached`() = runTest {
        // R-2: a Twonky/WMP-era server caps every page at 3 items while the
        // caller requests 10, with totalMatches=9 declared. The old
        // numberReturned < requestedPageSize rule would have stopped after page
        // one with a silent two-thirds library loss.
        var callCount = 0
        val source = makeSource(
            browseImpl = { _, _, startingIndex, _ ->
                callCount++
                val items = (1..3).map { makeItem(id = "item${startingIndex + it}") }
                BrowseOutcome.Success(
                    BrowseResult(
                        items = items,
                        containers = emptyList(),
                        totalMatches = 9,
                        numberReturned = 3, // server-capped short page
                    ),
                )
            },
        )

        val results = source.browseTracks(containerId = "0", requestedPageSize = 10).toList()

        assertEquals(4, results.size) // 3 Pages + Completed
        assertTrue(results[3] is BrowsePageResult.Completed)
        assertEquals("all three capped pages must be fetched", 3, callCount)
        assertEquals(9, (results[3] as BrowsePageResult.Completed).totalTracks)
    }

    @Test
    fun `pagination hard-cap hit at 500 iterations emits PartialWithError with Log dot w`() = runTest {
        // Every Browse call returns a full page — server never terminates naturally.
        // After MAX_BROWSE_ITERATIONS, PartialWithError is emitted.
        val source = makeSource(
            browseImpl = { _, _, startingIndex, requestedCount ->
                val items = listOf(makeItem(id = "item@$startingIndex"))
                BrowseOutcome.Success(
                    BrowseResult(
                        items = items,
                        containers = emptyList(),
                        totalMatches = Int.MAX_VALUE,
                        numberReturned = requestedCount, // always full = never terminates naturally
                    ),
                )
            },
        )

        val results = source.browseTracks(containerId = "0", requestedPageSize = 1).toList()

        // 500 Page emissions + 1 PartialWithError = 501 results.
        assertEquals(501, results.size)
        val last = results.last()
        assertTrue("expected PartialWithError after cap hit", last is BrowsePageResult.PartialWithError)

        val partial = last as BrowsePageResult.PartialWithError
        // G7 glass cure: authored copy on glass (raw cap detail is Log-only).
        // Rite of the Repeated Page: the copy states the loop's OWN ceiling,
        // never what the server holds.
        assertTrue(
            "cause must be the authored ceiling sentence",
            partial.cause.contains("stopped before the server finished", ignoreCase = true),
        )
        assertFalse(
            "the cap copy must not assert what the server holds",
            partial.cause.contains("holds more", ignoreCase = true),
        )
        assertEquals(
            "must have 500 accumulated tracks (one per page)",
            500,
            partial.tracks.size,
        )
    }

    @Test
    fun `Repeated Page -- a server that ignores StartingIndex ends the loop after the second identical page, never Completed`() = runTest {
        // Rite of the Repeated Page (F-UN-1): unknown total, the same one-item
        // page for every StartingIndex. The second identical page ends the loop
        // BEFORE it is emitted or accumulated; the loop cannot know the listing
        // is whole, so it is PartialWithError, never Completed.
        var callCount = 0
        val source = makeSource(
            browseImpl = { _, _, _, _ ->
                callCount++
                BrowseOutcome.Success(
                    BrowseResult(
                        items = listOf(makeItem(id = "same-item")),
                        containers = listOf(makeContainer(id = "same-container")),
                        totalMatches = Int.MAX_VALUE, // unknown -- the totalMatches arm never fires
                        numberReturned = 2,
                    ),
                )
            },
        )

        val results = source.browseTracks(containerId = "0", requestedPageSize = 10).toList()

        assertEquals("exactly two Browse calls: the page, and the repeat that ends it", 2, callCount)
        assertEquals("one Page, then the terminal", 2, results.size)
        assertTrue(results[0] is BrowsePageResult.Page)
        val partial = results[1] as BrowsePageResult.PartialWithError
        assertEquals("the repeat is never accumulated", 1, partial.tracks.size)
        assertEquals(1, partial.containers.size)
        assertTrue(partial.cause.contains("the same entries twice", ignoreCase = true))
        assertTrue(results.none { it is BrowsePageResult.Completed })
    }

    @Test
    fun `Repeated Page -- a repeated FIRST page with nothing yet gathered is an Error, not an empty partial`() = runTest {
        // All items unselectable (no resources) so nothing accumulates; the
        // raw DIDL ids still compare, and with nothing gathered the terminal
        // is the loop's existing nothing-gathered idiom: Error.
        val source = makeSource(
            browseImpl = { _, _, _, _ ->
                BrowseOutcome.Success(
                    BrowseResult(
                        items = listOf(makeItem(id = "unselectable", resources = emptyList())),
                        containers = emptyList(),
                        totalMatches = Int.MAX_VALUE,
                        numberReturned = 1,
                    ),
                )
            },
        )

        val results = source.browseTracks(containerId = "0", requestedPageSize = 10).toList()

        assertEquals(2, results.size)
        assertTrue(results[0] is BrowsePageResult.Page)
        val error = results[1] as BrowsePageResult.Error
        assertFalse(error.isAuthRequired)
        assertTrue(error.cause.contains("the same entries twice", ignoreCase = true))
    }

    @Test
    fun `mid-loop NetworkError emits PartialWithError with items-so-far`() = runTest {
        // First page succeeds, second page returns NetworkError.
        val source = makeSource(
            browseImpl = { _, _, startingIndex, requestedCount ->
                if (startingIndex == 0) {
                    val items = (1..5).map { makeItem(id = "item$it") }
                    BrowseOutcome.Success(
                        BrowseResult(
                            items = items,
                            containers = emptyList(),
                            totalMatches = 100,
                            numberReturned = requestedCount,
                        ),
                    )
                } else {
                    BrowseOutcome.NetworkError(
                        message = "Connection reset by peer",
                        httpCode = null,
                    )
                }
            },
        )

        val results = source.browseTracks(containerId = "0", requestedPageSize = 5).toList()

        assertEquals(2, results.size) // Page (page 1), PartialWithError
        assertTrue(results[0] is BrowsePageResult.Page)
        assertTrue(results[1] is BrowsePageResult.PartialWithError)

        val partial = results[1] as BrowsePageResult.PartialWithError
        assertEquals(5, partial.tracks.size) // items-so-far from page 1
        // G7 glass cure: raw exception text is Log-only; glass gets the
        // authored null-httpCode NetworkError copy from userVisibleCopy().
        assertTrue(
            "cause must be the authored unreachable/timed-out sentence",
            partial.cause.contains("unreachable or timed out", ignoreCase = true),
        )
        assertTrue(
            "raw exception text must NOT reach glass",
            !partial.cause.contains("Connection reset", ignoreCase = true),
        )
    }

    @Test
    fun `BrowseOutcome Fault emits Error isAuthRequired=false`() = runTest {
        val source = makeSource(
            browseImpl = { _, _, _, _ ->
                BrowseOutcome.Fault(
                    faultString = "720 Cannot process the request",
                    faultCode = "s:Client",
                )
            },
        )

        val results = source.browseTracks(containerId = "0").toList()

        assertEquals(1, results.size)
        assertTrue(results[0] is BrowsePageResult.Error)

        val error = results[0] as BrowsePageResult.Error
        assertFalse(error.isAuthRequired)
        // G7 glass cure: no <UPnPError> code present, so the raw faultString is
        // Log-only and glass gets the authored fallback sentence.
        assertTrue(
            "cause must be the authored fallback sentence",
            error.cause.contains("could not recover from", ignoreCase = true),
        )
        assertTrue(
            "raw faultString must NOT reach glass",
            !error.cause.contains("Cannot process the request", ignoreCase = true),
        )
    }

    @Test
    fun `BrowseOutcome AuthRequired emits Error isAuthRequired=true realm populated`() = runTest {
        val source = makeSource(
            browseImpl = { _, _, _, _ ->
                BrowseOutcome.AuthRequired(realm = "MyNAS")
            },
        )

        val results = source.browseTracks(containerId = "0").toList()

        assertEquals(1, results.size)
        assertTrue(results[0] is BrowsePageResult.Error)

        val error = results[0] as BrowsePageResult.Error
        assertTrue(error.isAuthRequired)
        assertEquals("MyNAS", error.realm)
    }

    @Test
    fun `BrowseOutcome Truncated with items emits PartialWithError`() = runTest {
        val partialItems = listOf(makeItem(id = "partial1"), makeItem(id = "partial2"))
        val source = makeSource(
            browseImpl = { _, _, _, _ ->
                BrowseOutcome.Truncated(
                    result = BrowseResult(
                        items = partialItems,
                        containers = emptyList(),
                        totalMatches = 50,
                        numberReturned = 2,
                    ),
                    cause = "SAXException: unexpected EOF",
                )
            },
        )

        val results = source.browseTracks(containerId = "0").toList()

        assertEquals(1, results.size)
        assertTrue(results[0] is BrowsePageResult.PartialWithError)

        val partial = results[0] as BrowsePageResult.PartialWithError
        assertEquals(2, partial.tracks.size)
        // G7 glass cure: authored Truncated copy on glass; raw SAX detail Log-only.
        assertTrue(
            "cause must be the authored couldn't-be-loaded sentence",
            partial.cause.contains("couldn't be loaded", ignoreCase = true),
        )
    }

    @Test
    fun `items without selectable resource are filtered from pagination`() = runTest {
        // Item with empty resources list — selectResource returns null, must be filtered.
        val itemWithResources = makeItem(id = "good")
        val itemWithNoResources = DIDLItem(
            id = "noRes",
            parentId = "0",
            title = "No Resources",
            artist = null,
            album = null,
            albumArtUri = null,
            resources = emptyList(), // no resources -> selectResource returns null
            allResourcesTranscoded = false,
        )

        val source = makeSource(
            browseImpl = { _, _, _, _ ->
                BrowseOutcome.Success(
                    BrowseResult(
                        items = listOf(itemWithResources, itemWithNoResources),
                        containers = emptyList(),
                        totalMatches = 2,
                        numberReturned = 2, // total reached = terminal (R-2)
                    ),
                )
            },
        )

        val results = source.browseTracks(containerId = "0").toList()

        assertEquals(2, results.size) // Page + Completed
        val page = results[0] as BrowsePageResult.Page
        // Only itemWithResources survives — itemWithNoResources filtered silently.
        assertEquals(1, page.tracks.size)
        assertEquals("good", page.tracks[0].id)
    }

    @Test
    fun `allResourcesTranscoded carries through from DIDLItem to NetworkTrack`() = runTest {
        val transcodedResource = makeResource(
            protocolInfo = "http-get:*:audio/mpeg:DLNA.ORG_CI=1",
        )
        val transcodedItem = makeItem(
            id = "transcoded",
            allResourcesTranscoded = true,
            resources = listOf(transcodedResource),
        )
        val nativeItem = makeItem(
            id = "native",
            allResourcesTranscoded = false,
            resources = listOf(makeResource()),
        )

        val source = makeSource(
            browseImpl = { _, _, _, _ ->
                BrowseOutcome.Success(
                    BrowseResult(
                        items = listOf(transcodedItem, nativeItem),
                        containers = emptyList(),
                        totalMatches = 2,
                        numberReturned = 2, // total reached = terminal (R-2)
                    ),
                )
            },
        )

        val results = source.browseTracks(containerId = "0").toList()

        val page = results[0] as BrowsePageResult.Page
        assertEquals(2, page.tracks.size)

        val transcoded = page.tracks.first { it.id == "transcoded" }
        val native = page.tracks.first { it.id == "native" }

        assertTrue(
            "allResourcesTranscoded must be true for transcoded item",
            (transcoded.advertised as Advertised.Didl).allResourcesTranscoded,
        )
        assertFalse(
            "allResourcesTranscoded must be false for native item",
            (native.advertised as Advertised.Didl).allResourcesTranscoded,
        )
    }

    @Test
    fun `DIDL sampleFrequency and bitsPerSample carry onto Advertised Didl and arm the numeric witness`() = runTest {
        // Rite of the Unbrokered Byte Gate C (§1.7 / §9 item 9): DidlLiteHandler has
        // parsed @sampleFrequency/@bitsPerSample since Campaign I, but the values were
        // dropped at the DIDLItem -> NetworkTrack hop, leaving the numeric contradiction
        // witness (TranscodingDetector.advertisedFormatContradictsDecoded, resolver
        // Step 6-ter) permanently dead for DLNA. This pins the full carriage:
        // DIDLResource -> Advertised.Didl -> OneFilePlaybackRequest.advertisedBitDepth/
        // advertisedSamplingRate, and proves the witness FIRES on a contradicting decode.
        val source = makeSource(
            browseImpl = { _, _, _, _ ->
                BrowseOutcome.Success(
                    BrowseResult(
                        items = listOf(makeItem(id = "hires", resources = listOf(makeResource()))),
                        containers = emptyList(),
                        totalMatches = 1,
                        numberReturned = 1,
                    ),
                )
            },
        )

        val page = source.browseTracks(containerId = "0").toList()[0] as BrowsePageResult.Page
        val advertised = page.tracks[0].advertised as Advertised.Didl
        assertEquals("DIDL @sampleFrequency must survive the adapter hop", 44100, advertised.sampleRateHz)
        assertEquals("DIDL @bitsPerSample must survive the adapter hop", 16, advertised.bitDepth)

        val request = page.tracks[0].toPlaybackRequest(source)
        assertEquals("advertisedBitDepth must reach the playback request", 16, request.advertisedBitDepth)
        assertEquals("advertisedSamplingRate must reach the playback request", 44100, request.advertisedSamplingRate)

        // The witness these values feed (Step 6-ter) fires on a CORROBORATED
        // transforming decode — both dimensions contradicting, e.g. a server
        // that resampled-and-requantized 16/44.1 to 24/96 output (corroboration
        // gate per Regent ruling 2026-09-01, Unbrokered Byte §12 ruling 3; a
        // lone single-dimension contradiction admits and is inscribed via
        // advertisedFormatLoneMismatch instead) — and stays silent on
        // agreement (absence-of-contradiction is not a refusal).
        assertTrue(
            "numeric witness must fire for a DLNA catalog claim contradicting decode truth on both dimensions",
            com.voxmachinaaudio.player.audio.source.network.TranscodingDetector
                .advertisedFormatContradictsDecoded(
                    advertisedBitDepth = request.advertisedBitDepth,
                    advertisedSamplingRate = request.advertisedSamplingRate,
                    decodedBitDepth = 24,
                    decodedSampleRateHz = 96000,
                ),
        )
        assertTrue(
            "a lone bitDepth contradiction on the same DLNA claim admits but is inscribed",
            com.voxmachinaaudio.player.audio.source.network.TranscodingDetector
                .advertisedFormatLoneMismatch(
                    advertisedBitDepth = request.advertisedBitDepth,
                    advertisedSamplingRate = request.advertisedSamplingRate,
                    decodedBitDepth = 24,
                    decodedSampleRateHz = 44100,
                ) != null,
        )
        assertFalse(
            "numeric witness must stay silent when decode truth matches the DLNA claim",
            com.voxmachinaaudio.player.audio.source.network.TranscodingDetector
                .advertisedFormatContradictsDecoded(
                    advertisedBitDepth = request.advertisedBitDepth,
                    advertisedSamplingRate = request.advertisedSamplingRate,
                    decodedBitDepth = 16,
                    decodedSampleRateHz = 44100,
                ),
        )
    }

    @Test
    fun `DIDL resource without numeric attributes maps to null claims -- absence is never evidence`() = runTest {
        // Companion to the carriage test above: a <res> element with no
        // @sampleFrequency/@bitsPerSample (nulls at the DIDL layer) must map to null
        // claims so the numeric witness's confidence gate never fires (no fabricated
        // evidence — charter.A1 / the witness's own absence-is-not-refusal law).
        val bareResource = DIDLResource(
            uri = "http://server/track.flac",
            protocolInfo = "http-get:*:audio/flac:DLNA.ORG_CI=0",
            durationMs = null,
            sizeBytes = null,
            sampleRateHz = null,
            bitDepth = null,
            channelCount = null,
            bitrateKbps = null,
        )
        val source = makeSource(
            browseImpl = { _, _, _, _ ->
                BrowseOutcome.Success(
                    BrowseResult(
                        items = listOf(makeItem(id = "bare", resources = listOf(bareResource))),
                        containers = emptyList(),
                        totalMatches = 1,
                        numberReturned = 1,
                    ),
                )
            },
        )

        val page = source.browseTracks(containerId = "0").toList()[0] as BrowsePageResult.Page
        val advertised = page.tracks[0].advertised as Advertised.Didl
        assertEquals(null, advertised.sampleRateHz)
        assertEquals(null, advertised.bitDepth)
        val request = page.tracks[0].toPlaybackRequest(source)
        assertEquals(null, request.advertisedBitDepth)
        assertEquals(null, request.advertisedSamplingRate)
    }

    @Test
    fun `mapped track uri is the best-of-advertised raw resource -- force-raw pin at the DLNA construction site`() = runTest {
        // Rite of the Unbrokered Byte Gate C (§9 item 6): DLNA's raw lever is
        // best-of-advertised resource selection (ContentDirectoryClient.selectResource,
        // §XI.C.2) — pinned HERE at the construction site: an item advertising both a
        // CI=1 (server-transcoded) MP3 rendition and a CI=0 FLAC original must map its
        // NetworkTrack.uri to the FLAC resource's uri, never the transcoded one.
        val transcodedMp3 = makeResource(
            uri = "http://server/track-transcoded.mp3",
            protocolInfo = "http-get:*:audio/mpeg:DLNA.ORG_CI=1",
        )
        val rawFlac = makeResource(
            uri = "http://server/track-original.flac",
            protocolInfo = "http-get:*:audio/flac:DLNA.ORG_CI=0",
        )
        val source = makeSource(
            browseImpl = { _, _, _, _ ->
                BrowseOutcome.Success(
                    BrowseResult(
                        items = listOf(makeItem(id = "dual", resources = listOf(transcodedMp3, rawFlac))),
                        containers = emptyList(),
                        totalMatches = 1,
                        numberReturned = 1,
                    ),
                )
            },
        )

        val page = source.browseTracks(containerId = "0").toList()[0] as BrowsePageResult.Page
        assertEquals(
            "the raw (CI=0 FLAC) resource must be the selected fetch",
            "http://server/track-original.flac",
            page.tracks[0].uri,
        )
    }

    @Test
    fun `pagination terminates with PartialWithError when source scope is cancelled between pages`() =
        runTest(UnconfinedTestDispatcher()) {
            // Source scope is separate and independently cancellable.
            val sourceScope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
            var pageCount = 0

            // Browser returns infinite full pages — natural termination never fires.
            val source = makeSource(
                browseImpl = { _, _, startingIndex, requestedCount ->
                    pageCount++
                    val items = (1..requestedCount).map { makeItem(id = "item${startingIndex + it}") }
                    BrowseOutcome.Success(
                        BrowseResult(
                            items = items,
                            containers = emptyList(),
                            totalMatches = Int.MAX_VALUE,
                            numberReturned = requestedCount, // always full
                        ),
                    )
                },
                sourceScope = sourceScope,
            )

            val collected = mutableListOf<BrowsePageResult>()
            val collectJob: Job = launch {
                source.browseTracks(containerId = "0", requestedPageSize = 5).collect { result ->
                    collected.add(result)
                    // Cancel the source scope after 2 successful pages.
                    if (collected.count { it is BrowsePageResult.Page } == 2) {
                        sourceScope.cancel()
                    }
                }
            }

            advanceUntilIdle()

            // collectJob terminates because the flow emits a terminal result and returns.
            assertTrue("collect job must be complete", collectJob.isCompleted)

            // Two Page emissions + one terminal PartialWithError.
            val pages = collected.filterIsInstance<BrowsePageResult.Page>()
            val partials = collected.filterIsInstance<BrowsePageResult.PartialWithError>()
            assertEquals("expected exactly 2 Page results before cancellation", 2, pages.size)
            assertEquals("expected exactly 1 PartialWithError after cancellation", 1, partials.size)

            val partial = partials[0]
            // G7 glass cure: plain-language unavailability sentence on glass.
            assertTrue(
                "PartialWithError cause must be the authored unavailability sentence",
                partial.cause.contains("became unavailable", ignoreCase = true),
            )
            // 2 pages × 5 items = 10 accumulated tracks.
            assertEquals("accumulated tracks must equal pages × page size", 10, partial.tracks.size)
        }

    // -------------------------------------------------------------------------
    // Rite of the Ordered Hand G1 — §4.1 ruling F2: DLNA WITHHOLDS both
    // albumArtist and dateAddedEpochMs, for both tracks and containers. No
    // honest DIDL-Lite wire field exists for either at this rite's scope
    // (DidlLiteHandler's `upnp:artist@role` parse and any CDS "date added"
    // equivalent are both out of scope — see NetworkTrack/NetworkContainer
    // KDoc "albumArtist"/"dateAddedEpochMs").
    // -------------------------------------------------------------------------

    @Test
    fun `DLNA-mapped NetworkTrack withholds albumArtist and dateAddedEpochMs`() = runTest {
        val source = makeSource(
            browseImpl = { _, _, _, _ ->
                BrowseOutcome.Success(
                    BrowseResult(
                        items = listOf(makeItem(id = "item1")),
                        containers = emptyList(),
                        totalMatches = 1,
                        numberReturned = 1,
                    ),
                )
            },
        )

        val results = source.browseTracks(containerId = "0", requestedPageSize = 10).toList()

        val page = results.filterIsInstance<BrowsePageResult.Page>().single()
        val track = page.tracks.single()
        assertEquals(null, track.albumArtist)
        assertEquals(null, track.dateAddedEpochMs)
    }

    @Test
    fun `DLNA-mapped NetworkContainer withholds albumArtist and dateAddedEpochMs`() = runTest {
        val source = makeSource(
            browseImpl = { _, _, _, _ ->
                BrowseOutcome.Success(
                    BrowseResult(
                        items = emptyList(),
                        containers = listOf(makeContainer(id = "c1")),
                        totalMatches = 1,
                        numberReturned = 1,
                    ),
                )
            },
        )

        val results = source.browseTracks(containerId = "0", requestedPageSize = 10).toList()

        val page = results.filterIsInstance<BrowsePageResult.Page>().single()
        val container = page.containers.single()
        assertEquals(null, container.albumArtist)
        assertEquals(null, container.dateAddedEpochMs)
    }

    /**
     * TA1 (what tested): [NetworkLibrarySource.supportsPlaylists] returns `false` (the
     *   interface default -- this class declares no override, per ruling R1a).
     * TA2 (user-observable): the DLNA lane never shows a "Server Playlists" folder -- a
     *   hide-when-unsupported default, not a broken/empty one.
     * TA3 (semantics): campaign doc §5 NG-I2, R1a (`ContentDirectoryClient` implements no
     *   `BrowseMetadata`, `:65-66`).
     */
    @Test
    fun `supportsPlaylists is false, the interface default -- R1a`() {
        val source = makeSource(browseImpl = { _, _, _, _ -> BrowseOutcome.Fault(faultString = "unused", faultCode = null) })
        assertFalse(source.supportsPlaylists())
    }

    /**
     * TA1 (what tested): [NetworkLibrarySource.isPlaylistsContainer] returns `false` for a
     *   non-`"playlists"` containerId, but `true` for the literal `"playlists"` -- Named
     *   Garland G1 cure wave 4 (Reductor P1): this class declares no override, so it now
     *   inherits [LibrarySource.isPlaylistsContainer]'s own default, the bare-literal
     *   exact-equality test `containerId == "playlists"` (mirroring [isSearchContainer]'s
     *   own zero-override interface-default shape).
     * TA2 (user-observable): the predicate is INERT for this lane in practice -- DLNA's
     *   [supportsPlaylists] is `false` (R1a), so [NetworkLibrarySource.browseTracks] never
     *   emits a `"playlists"` containerId a listener could tap into, meaning the empty-state
     *   copy fork and the C14 root-sort pin-first reorder (both of which gate on
     *   [supportsPlaylists] before consulting this predicate) never actually ask this lane
     *   the question this test answers `true` to.
     * TA3 (semantics): Named Garland G1 cure wave 4 (Reductor P1);
     *   [com.voxmachinaaudio.player.network.library.LibrarySource.isPlaylistsContainer], R1a.
     */
    @Test
    fun `isPlaylistsContainer inherits the interface's literal default, inert here since supportsPlaylists is false -- R1a`() {
        val source = makeSource(browseImpl = { _, _, _, _ -> BrowseOutcome.Fault(faultString = "unused", faultCode = null) })
        assertFalse(source.isPlaylistsContainer("0"))
        assertTrue(source.isPlaylistsContainer("playlists"))
        assertFalse(source.supportsPlaylists())
    }
}
