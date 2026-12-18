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


package com.voxmachinaaudio.player.network.subsonic

import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A mock Subsonic server whose library is [total] songs served through `search3.view`
 * (the empty query pages by `songOffset`). It tells the three kinds of song request apart
 * by `songCount`: 2 and 1 are the paging probe, anything else is a sweep page. Tests set
 * the fields below before the first request; the dispatcher reads them live.
 */
internal class PagedSongsServer(
    var total: Int,
    /** Title of the song at library position [i] (0-based); ids are `s<i>`. */
    var titleOf: (Int) -> String = { "Song %06d".format(it) },
    /** Artist and album of the song at position [i]; the defaults differ widely across a library. */
    var artistOf: (Int) -> String = { "Mechanicum" },
    var albumOf: (Int) -> String = { "Litanies" },
) : Dispatcher() {

    enum class ProbeFault { NONE, HTTP_500_FIRST, HTTP_500_SECOND, AUTH_REJECTED_FIRST, DISCONNECT_FIRST, FAILED_ENVELOPE_FIRST }

    val server = MockWebServer()

    /** False: the server ignores `songOffset` and always answers the first page. */
    @Volatile var honorsOffsets: Boolean = true

    /** The most songs one answer holds, whatever the request asks (a server may send fewer). */
    @Volatile var maxPerAnswer: Int = Int.MAX_VALUE

    @Volatile var probeFault: ProbeFault = ProbeFault.NONE

    /** Positions whose song repeats the song before the previous page boundary (duplicate ids). */
    @Volatile var duplicateOfPositionOnSweep: ((Int) -> Int)? = null

    /** The sweep request at this offset waits for [releaseGate] before it answers. */
    @Volatile var gatedOffset: Int? = null
    val gateReached = CountDownLatch(1)
    private val gate = CountDownLatch(1)

    @Volatile var downloadsEnabled: Boolean = true

    val requests = CopyOnWriteArrayList<RecordedRequest>()

    fun start(): String {
        server.dispatcher = this
        server.start()
        return server.url("/").toString().removeSuffix("/")
    }

    fun releaseGate() = gate.countDown()

    fun stop() {
        gate.countDown()
        server.shutdown()
    }

    fun search3Requests(): List<RecordedRequest> = requests.filter { it.path.orEmpty().contains("search3.view") }
    /** The artist-roles check (asks for artists as well as a song): answered empty, counted apart from the song requests. */
    fun roleCheckRequests(): List<RecordedRequest> = search3Requests().filter { it.isRoleCheck() }
    fun probeRequests(): List<RecordedRequest> = search3Requests().filter { !it.isRoleCheck() && it.songCount() in 1..2 }
    fun sweepRequests(): List<RecordedRequest> = search3Requests().filter { !it.isRoleCheck() && it.songCount() > 2 }
    private fun RecordedRequest.isRoleCheck(): Boolean = (requestUrl!!.queryParameter("artistCount")?.toIntOrNull() ?: 0) > 0
    fun downloadRequests(): List<RecordedRequest> = requests.filter { it.path.orEmpty().contains("download.view") }

    fun RecordedRequest.songCount(): Int = requestUrl!!.queryParameter("songCount")?.toIntOrNull() ?: 0
    fun RecordedRequest.songOffset(): Int = requestUrl!!.queryParameter("songOffset")?.toIntOrNull() ?: 0

    override fun dispatch(request: RecordedRequest): MockResponse {
        requests += request
        val path = request.path.orEmpty()
        if (path.contains("download.view")) {
            return if (downloadsEnabled) {
                MockResponse().setResponseCode(200).setHeader("Content-Type", "audio/flac").setBody("bytes")
            } else {
                MockResponse().setResponseCode(200).setHeader("Content-Type", "application/xml").setBody(
                    """<subsonic-response status="failed" version="1.16.1"><error code="50" message="downloads are disabled"/></subsonic-response>""",
                )
            }
        }
        if (!path.contains("search3.view")) return ok(""""x":{}""")

        if (request.isRoleCheck()) return ok(""""searchResult3":{}""")
        val count = request.songCount()
        val isProbe = count in 1..2
        if (isProbe) {
            val ordinal = probeRequests().indexOf(request)
            when (probeFault) {
                ProbeFault.HTTP_500_FIRST -> if (ordinal == 0) return MockResponse().setResponseCode(500)
                ProbeFault.HTTP_500_SECOND -> if (ordinal == 1) return MockResponse().setResponseCode(500)
                // The HTTP client retries a dropped connection once, so the first few requests are dropped.
                ProbeFault.DISCONNECT_FIRST -> if (ordinal < 4) {
                    return MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
                }
                ProbeFault.AUTH_REJECTED_FIRST -> if (ordinal == 0) {
                    return MockResponse().setBody(
                        """{"subsonic-response":{"status":"failed","version":"1.16.1","error":{"code":40,"message":"Wrong username or password"}}}""",
                    )
                }
                ProbeFault.FAILED_ENVELOPE_FIRST -> if (ordinal == 0) {
                    return MockResponse().setBody(
                        """{"subsonic-response":{"status":"failed","version":"1.16.1","error":{"code":0,"message":"boom"}}}""",
                    )
                }
                ProbeFault.NONE -> Unit
            }
        } else if (gatedOffset == request.songOffset()) {
            gateReached.countDown()
            gate.await(60, TimeUnit.SECONDS)
        }

        val offset = if (honorsOffsets) request.songOffset() else 0
        val take = minOf(count, maxPerAnswer)
        val from = minOf(offset, total)
        val to = minOf(total, from + take)
        val songs = (from until to).joinToString(",") { songJson(duplicateOfPositionOnSweep?.takeIf { !isProbe }?.invoke(it) ?: it) }
        return ok(""""searchResult3":{"song":[$songs]}""")
    }

    fun songJson(position: Int): String =
        """{"id":"s$position","title":"${titleOf(position)}","album":"${albumOf(position)}","artist":"${artistOf(position)}","duration":240,"suffix":"flac","contentType":"audio/flac"}"""

    private fun ok(body: String) =
        MockResponse().setBody("""{"subsonic-response":{"status":"ok","version":"1.16.1",$body}}""")
}
