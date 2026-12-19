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

package com.voxmachinaaudio.player.ui.screens

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import com.voxmachinaaudio.player.data.LibraryViewMode
import com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry
import com.voxmachinaaudio.player.network.subsonic.SubsonicApiClient
import com.voxmachinaaudio.player.network.subsonic.SubsonicAuthScheme
import com.voxmachinaaudio.player.network.subsonic.SubsonicCredentialProvider
import com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Drives the real server-browse screen over a real Subsonic source and a mock web server:
 * in Albums, a typed and submitted query reaches the wire as a search3 request asking for
 * albums only at offset zero, and the albums it returns are shown as rows.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ContentDirectoryBrowseScreenSubsonicWireTest {

    @get:Rule
    val rule = createComposeRule()

    private lateinit var server: MockWebServer
    private val serverId = "wire-server"
    private val requests = CopyOnWriteArrayList<RecordedRequest>()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                val path = request.path.orEmpty()
                val body = when {
                    path.contains("search3.view") ->
                        """"searchResult3":{"album":[{"id":"w1","name":"Wire Psalms","artist":"Mechanicum","songCount":3,"duration":100}]}"""
                    path.contains("getAlbumList2.view") -> """"albumList2":{"album":[]}"""
                    else -> """"x":{}"""
                }
                return MockResponse().setBody("""{"subsonic-response":{"status":"ok","version":"1.16.1",$body}}""")
            }
        }
        server.start()
        val host = server.url("/").toString().removeSuffix("/")
        CredentialProviderRegistry.register(
            serverId,
            SubsonicCredentialProvider("archmagos", "secret", SubsonicAuthScheme.TokenSalt, host),
        )
    }

    @After
    fun tearDown() {
        CredentialProviderRegistry.resetForTest()
        server.shutdown()
    }

    @Test
    fun `an Albums search from the screen asks the server for albums only and shows the rows`() {
        val host = server.url("/").toString().removeSuffix("/")
        val source = SubsonicLibrarySource(SubsonicApiClient(host, OkHttpClient()), serverId, "Wire Server")
        rule.setContent {
            ContentDirectoryBrowseScreen(
                source = source,
                rootContainerId = "0",
                onBack = {},
                onNetworkTrackTap = { _, _, _, _ -> },
                initialViewMode = LibraryViewMode.ALBUMS,
                heldViewMode = null,
                onViewHeld = {},
                onViewChosen = {},
            )
        }
        rule.waitForIdle()

        rule.onNode(hasSetTextAction()).performTextInput("psalm")
        rule.onNodeWithContentDescription("Search").performClick()
        rule.waitUntil(timeoutMillis = 15_000) {
            rule.onAllNodes(androidx.compose.ui.test.hasText("Wire Psalms")).fetchSemanticsNodes().isNotEmpty()
        }

        val search = requests.firstOrNull { it.path.orEmpty().contains("search3.view") }
        assertNotNull("no search3 request reached the wire: ${requests.map { it.path }}", search)
        val url = search!!.requestUrl!!
        assertEquals("psalm", url.queryParameter("query"))
        assertEquals("500", url.queryParameter("albumCount"))
        assertEquals("0", url.queryParameter("albumOffset"))
        assertEquals("0", url.queryParameter("songCount"))
        assertEquals("0", url.queryParameter("artistCount"))
        rule.onNodeWithText("Wire Psalms").assertIsDisplayed()
    }
}
