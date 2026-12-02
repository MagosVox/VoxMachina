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

package com.voxmachinaaudio.player.engine.workflow

import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.AttestationSource
import com.voxmachinaaudio.player.data.db.ServerLane
import com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry
import com.voxmachinaaudio.player.network.jellyfin.JellyfinApiClient
import com.voxmachinaaudio.player.network.jellyfin.JellyfinAuthNegotiator
import com.voxmachinaaudio.player.network.jellyfin.JellyfinCredentialProvider
import com.voxmachinaaudio.player.network.jellyfin.JellyfinCredentialShape
import com.voxmachinaaudio.player.network.jellyfin.JellyfinDeviceIdentity
import com.voxmachinaaudio.player.network.jellyfin.JellyfinLibrarySource
import com.voxmachinaaudio.player.network.stream.NetworkInputStream
import com.voxmachinaaudio.player.network.subsonic.SubsonicAuthScheme
import com.voxmachinaaudio.player.network.subsonic.SubsonicCredentialProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Behavioral pin for [AndroidPlaybackSourceResolver.buildJellyfinRangeWitnessSink]
 * (private — reached via reflection, mirroring
 * [com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacadeJellyfinTest]'s
 * own reflection-into-private-method idiom) — Native Tongues G2 Gate C
 * wave 2 (`memory/proposed/campaign_rite_of_the_second_tongue.md` §4 Gate C,
 * "dossier `recordWitness` wiring" carry). [AndroidPlaybackSourceResolver]
 * itself is not exercised end-to-end in a JVM unit test (its own KDoc:
 * `openNetworkPipeline`'s Step 6 requires the native FFmpeg decoder) — this
 * class pins the lane-resolution DECISION the wired call site depends on,
 * in isolation, with fakes for the credential registry and a bare
 * [CoroutineScope] in place of [com.voxmachinaaudio.player.network.lifecycle.NetworkApplicationModule]'s
 * own heavier `appScope`.
 *
 * Process-wide singletons reset in BOTH `@Before` AND `@After` — the house
 * lesson (`memory/MEMORY.md`).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AndroidPlaybackSourceResolverRangeWitnessSinkTest {

    private lateinit var resolver: AndroidPlaybackSourceResolver
    private lateinit var scope: CoroutineScope

    private val identity = JellyfinDeviceIdentity(deviceModel = "Pixel 8", deviceId = "device-1", versionName = "2.1.0")

    @Before
    fun setUp() {
        AppDatabase.resetForTest()
        CredentialProviderRegistry.resetForTest()
        val context = RuntimeEnvironment.getApplication()
        resolver = AndroidPlaybackSourceResolver(context)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    }

    @After
    fun tearDown() {
        AppDatabase.resetForTest()
        CredentialProviderRegistry.resetForTest()
    }

    private fun invoke(sourceServerId: String?, appScope: CoroutineScope?): NetworkInputStream.RangeWitnessSink? {
        val method = AndroidPlaybackSourceResolver::class.java.getDeclaredMethod(
            "buildJellyfinRangeWitnessSink",
            String::class.java,
            CoroutineScope::class.java,
        )
        method.isAccessible = true
        return method.invoke(resolver, sourceServerId, appScope) as NetworkInputStream.RangeWitnessSink?
    }

    private fun registerJellyfin(serverId: String) {
        val client = JellyfinApiClient("https://jellyfin.example.com", OkHttpClient())
        CredentialProviderRegistry.register(
            serverId,
            JellyfinCredentialProvider(client, identity, JellyfinCredentialShape.TokenOnly, "tok"),
        )
    }

    private fun registerSubsonic(serverId: String) {
        CredentialProviderRegistry.register(
            serverId,
            SubsonicCredentialProvider("u", "p", SubsonicAuthScheme.TokenSalt, "https://subsonic.example.com"),
        )
    }

    @Test
    fun `a null sourceServerId yields no sink`() {
        assertNull(invoke(null, scope))
    }

    @Test
    fun `a sourceServerId with no registry entry yields no sink (unenrolled or Gate C not yet landed, NT-I5)`() {
        assertNull(invoke("unregistered-server", scope))
    }

    @Test
    fun `a Subsonic-lane sourceServerId yields no sink (NT-I5 -- Subsonic byte-identical)`() {
        val serverId = "subsonic-1"
        registerSubsonic(serverId)
        assertNull(invoke(serverId, scope))
    }

    @Test
    fun `a Jellyfin-lane sourceServerId with a null appScope yields no sink (misconfigured Application)`() {
        val serverId = "jellyfin-null-scope"
        registerJellyfin(serverId)
        assertNull(invoke(serverId, null))
    }

    @Test
    fun `a Jellyfin-lane sourceServerId with a live appScope yields a real sink`() {
        val serverId = "jellyfin-1"
        registerJellyfin(serverId)
        assertNotNull(invoke(serverId, scope))
    }

    @Test
    fun `the wired sink threads the dossier auth row's negotiated server version into the witness (W-C1a Juris P0-1)`() {
        runBlocking {
            val serverId = "jellyfin-versioned"
            registerJellyfin(serverId)
            val dao = AppDatabase.getInstance(RuntimeEnvironment.getApplication()).serverEndpointDossierDao()
            // Seed the auth row exactly as JellyfinAuthNegotiator's onNegotiated
            // binding does at enroll time — the version authority P0-1's cure reads.
            dao.recordWitness(
                serverId = serverId,
                lane = ServerLane.JELLYFIN,
                endpointClass = JellyfinAuthNegotiator.ENDPOINT_CLASS_AUTH,
                serverVersionOrBuild = "10.9.7",
                rangeSupported = null,
                attestationSource = AttestationSource.LIVE_PROBE,
                attestedAtMs = 1_000L,
            )

            // A joinable scope so the sink's fire-and-forget Room write can be
            // awaited deterministically before asserting.
            val parentJob = SupervisorJob()
            val sinkScope = CoroutineScope(parentJob + Dispatchers.Unconfined)
            val sink = invoke(serverId, sinkScope)
            assertNotNull(sink)

            sink!!.onRangeWitness(true, AttestationSource.LIVE_PROBE)
            parentJob.children.toList().forEach { it.join() }

            val streamRow = dao.byKey(serverId, JellyfinLibrarySource.ENDPOINT_CLASS_STREAM)
            assertNotNull("the range witness must have written a stream dossier row", streamRow)
            assertEquals(
                "the sink must re-read the dossier auth row's negotiated version — never { null } (P0-1)",
                "10.9.7",
                streamRow!!.serverVersionOrBuild,
            )
        }
    }
}
