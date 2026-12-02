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

package com.voxmachinaaudio.player.network

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-structural pin — Native Tongues G2, Gate A ("The Divided Trust"),
 * R-G2-3: [TlsTrustLadder][com.voxmachinaaudio.player.network.trust.TlsTrustLadder]
 * must be the sole `SSLSocketFactory`/`X509TrustManager` pair installed on
 * `httpClient`, so every derived client (`descriptionClient`,
 * `streamingClient`, `downloadClient`, the Coil `artClient`) inherits the
 * ladder automatically.
 *
 * Behavioral coverage of the ladder's own decision logic lives in
 * [com.voxmachinaaudio.player.network.trust.TlsTrustLadderTest] and
 * [com.voxmachinaaudio.player.network.trust.TlsTrustLadderMockWebServerTest];
 * this pin exists because "the base client's TLS wiring was quietly
 * reverted to the JDK/Android default `SSLSocketFactory`" is not otherwise
 * observable from any behavioral test running against zero enrollments
 * (NT-I5 makes such a regression byte-identical in every OTHER respect) —
 * same rationale as [VoxNetworkModuleRedactingLoggerSourceGrepTest]'s own
 * class KDoc.
 */
class VoxNetworkModuleTlsTrustLadderSourceGrepTest {

    private fun readSource(): String {
        val rel = "src/main/java/com/voxmachinaaudio/player/network/VoxNetworkModule.kt"
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (f in listOf(File(dir, "app/$rel"), File(dir, rel))) if (f.exists()) return f.readText()
            dir = dir.parentFile
        }
        throw IllegalStateException("source not found: $rel")
    }

    @Test
    fun `VoxNetworkModule imports TlsTrustLadder`() {
        val src = readSource()
        assertTrue(
            "VoxNetworkModule.kt must import com.voxmachinaaudio.player.network.trust.TlsTrustLadder",
            src.contains("import com.voxmachinaaudio.player.network.trust.TlsTrustLadder"),
        )
    }

    @Test
    fun `httpClient builds its SSLSocketFactory from TlsTrustLadder-buildSslSocketFactory and wires it via sslSocketFactory`() {
        val src = readSource()
        val httpClientIdx = src.indexOf("val httpClient: OkHttpClient by lazy {")
        assertTrue("httpClient val must be present", httpClientIdx >= 0)
        val body = src.substring(httpClientIdx, minOf(src.length, httpClientIdx + 1500))

        assertTrue(
            "httpClient must obtain its socket factory from TlsTrustLadder.buildSslSocketFactory()",
            body.contains("TlsTrustLadder.buildSslSocketFactory()"),
        )
        assertTrue(
            "httpClient must install the resulting pair via .sslSocketFactory(...)",
            Regex("""\.sslSocketFactory\(\s*tlsSocketFactory\s*,\s*tlsTrustManager\s*\)""").containsMatchIn(body),
        )
    }

    @Test
    fun `httpClient wires TofuHostnameVerifier alongside the sslSocketFactory (cure wave, Noosphericus P1)`() {
        val src = readSource()
        assertTrue(
            "VoxNetworkModule.kt must import com.voxmachinaaudio.player.network.trust.TofuHostnameVerifier",
            src.contains("import com.voxmachinaaudio.player.network.trust.TofuHostnameVerifier"),
        )
        val httpClientIdx = src.indexOf("val httpClient: OkHttpClient by lazy {")
        assertTrue("httpClient val must be present", httpClientIdx >= 0)
        val body = src.substring(httpClientIdx, minOf(src.length, httpClientIdx + 1500))
        assertTrue(
            "httpClient must install TofuHostnameVerifier via .hostnameVerifier(...)",
            body.contains(".hostnameVerifier(TofuHostnameVerifier())"),
        )
    }
}
