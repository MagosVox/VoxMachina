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

package com.voxmachinaaudio.player.network.jellyfin

import com.voxmachinaaudio.player.data.LibraryViewMode
import com.voxmachinaaudio.player.data.db.NetworkTrackWitnessDao
import com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry
import com.voxmachinaaudio.player.network.library.BrowsePageResult
import com.voxmachinaaudio.player.network.library.BrowseSort
import com.voxmachinaaudio.player.network.library.NetworkContainer
import com.voxmachinaaudio.player.network.library.NetworkTrack
import com.voxmachinaaudio.player.network.library.ViewOffer
import kotlinx.coroutines.flow.toList
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

/**
 * A [JellyfinLibrarySource] over a [JellyfinLibraryServer], with its credential registered.
 * Roots, artist pages and search ids are always taken from what the source itself offers and
 * emits (its view offers, its rows, its search id), never spelled out here.
 */
internal class JellyfinSourceHarness(
    val serverId: String = "jellyfin-views-server",
    witnessDao: NetworkTrackWitnessDao? = null,
    http: OkHttpClient = OkHttpClient(),
) {
    val fake = JellyfinLibraryServer()
    val source: JellyfinLibrarySource
    private val http: OkHttpClient

    init {
        val host = fake.start()
        this.http = http
        val client = JellyfinApiClient(host, http)
        source = JellyfinLibrarySource(client, serverId, "Test Jellyfin Server", witnessDao = witnessDao)
        CredentialProviderRegistry.register(
            serverId,
            JellyfinCredentialProvider(
                client,
                JellyfinDeviceIdentity(deviceModel = "Pixel", deviceId = "device-1", versionName = "1.0"),
                JellyfinCredentialShape.TokenOnly,
                initialToken = "tok-1",
            ),
        )
    }

    /** Stops the server; fails when any request combined `searchTerm` with `Ids`, which a 12.x server answers wrongly. */
    fun stop() {
        try {
            fake.release()
            assertTrue("a request combined searchTerm with Ids: ${fake.searchesWithIds().map { it.path }}", fake.searchesWithIds().isEmpty())
        } finally {
            CredentialProviderRegistry.resetForTest()
            fake.stop()
            http.dispatcher.executorService.shutdown()
            http.connectionPool.evictAll()
        }
    }

    /** The root container id this source offers for [view]; fails if the view is not live. */
    fun root(view: LibraryViewMode): String =
        (source.browseViews().value[view] as? ViewOffer.Live)?.rootContainerId
            ?: error("$view is not live: ${source.browseViews().value[view]}")

    suspend fun collect(
        containerId: String,
        pageSize: Int = 500,
        sort: BrowseSort = BrowseSort.ServerDefault,
    ): List<BrowsePageResult> = source.browseTracks(containerId, pageSize, sort).toList()

    /** The id of the row titled [title] on the listing [containerId]. */
    suspend fun rowId(containerId: String, title: String, pageSize: Int = 500): String =
        collect(containerId, pageSize).containers().firstOrNull { it.title == title }?.id
            ?: error("no row titled $title on $containerId")
}

/** Every container row the flow emitted, in order, from its pages only. */
internal fun List<BrowsePageResult>.pageContainers(): List<NetworkContainer> =
    filterIsInstance<BrowsePageResult.Page>().flatMap { it.containers }

/** Every track the flow emitted, in order, from its pages only. */
internal fun List<BrowsePageResult>.pageTracks(): List<NetworkTrack> =
    filterIsInstance<BrowsePageResult.Page>().flatMap { it.tracks }

/** The container rows a collector holding this flow would end with: the pages, replaced by a partial result if one ends the flow. */
internal fun List<BrowsePageResult>.containers(): List<NetworkContainer> =
    (last() as? BrowsePageResult.PartialWithError)?.containers ?: pageContainers()

/** The tracks a collector holding this flow would end with. */
internal fun List<BrowsePageResult>.tracks(): List<NetworkTrack> =
    (last() as? BrowsePageResult.PartialWithError)?.tracks ?: pageTracks()

/** Asserts the flow has exactly one terminal result and that it is the last element; returns it. */
internal fun List<BrowsePageResult>.oneTerminal(): BrowsePageResult {
    val terminals = filter { it !is BrowsePageResult.Page }
    assertEquals("exactly one terminal in $this", 1, terminals.size)
    assertTrue("the terminal is last", last() === terminals.single())
    return terminals.single()
}

internal fun List<BrowsePageResult>.completed(): BrowsePageResult.Completed = oneTerminal() as BrowsePageResult.Completed

internal fun List<BrowsePageResult>.partial(): BrowsePageResult.PartialWithError = oneTerminal() as BrowsePageResult.PartialWithError
