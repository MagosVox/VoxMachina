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

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-structural pin — Native Tongues Gate A, R-G1-2: the stock
 * `HttpLoggingInterceptor` must never return to [VoxNetworkModule].
 *
 * Behavioral coverage of the redaction LOGIC lives in
 * [RedactingHttpLoggerTest]; this pin exists because the absence of the
 * unredacted stock interceptor is not otherwise observable — a regression
 * that reintroduces `HttpLoggingInterceptor(BASIC)` alongside or instead of
 * [RedactingHttpLogger] would compile and run fine, silently reopening the
 * URL-in-logcat hazard once query-carried auth (R-G1-1) exists.
 */
class VoxNetworkModuleRedactingLoggerSourceGrepTest {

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
    fun `VoxNetworkModule does not import the stock HttpLoggingInterceptor`() {
        val src = readSource()
        assertFalse(
            "VoxNetworkModule.kt must not import okhttp3.logging.HttpLoggingInterceptor " +
                "-- it has no query-param redaction facility and must not sit on the " +
                "shared httpClient (R-G1-2).",
            src.contains("import okhttp3.logging.HttpLoggingInterceptor"),
        )
    }

    @Test
    fun `httpClient registers RedactingHttpLogger under the DEBUG gate`() {
        val src = readSource()
        assertTrue(
            "httpClient must register RedactingHttpLogger (DEBUG-gated) -- the " +
                "redacting replacement for the stock interceptor.",
            Regex("""BuildConfig\.DEBUG[\s\S]{0,500}addInterceptor\(RedactingHttpLogger\(\)\)""").containsMatchIn(src),
        )
    }
}
