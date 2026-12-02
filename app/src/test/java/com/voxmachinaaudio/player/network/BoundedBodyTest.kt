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

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

/**
 * Unit tests for [BoundedBody] (Risen Wire robustness wave, R-1).
 *
 * The at-cap / over-cap boundary is exercised with small synthetic ceilings —
 * the production ceilings ([BoundedBody.XML_BODY_CEILING_BYTES] /
 * [BoundedBody.ART_BODY_CEILING_BYTES]) are pinned as constants; the mechanism
 * (request(ceiling + 1) breach detection) is ceiling-agnostic.
 */
class BoundedBodyTest {

    private val plainText = "text/plain; charset=utf-8".toMediaType()

    @Test
    fun `readString at exactly the ceiling succeeds`() {
        val content = "x".repeat(1024)
        val body = content.toResponseBody(plainText)
        assertEquals(content, BoundedBody.readString(body, ceilingBytes = 1024L))
    }

    @Test
    fun `readString one byte over the ceiling throws the typed ceiling exception`() {
        val body = "x".repeat(1025).toResponseBody(plainText)
        try {
            BoundedBody.readString(body, ceilingBytes = 1024L)
            fail("Expected BodySizeCeilingException")
        } catch (e: BoundedBody.BodySizeCeilingException) {
            assertEquals(1024L, e.ceilingBytes)
        }
    }

    @Test
    fun `readBytes at exactly the ceiling succeeds`() {
        val content = ByteArray(2048) { (it % 251).toByte() }
        val body = content.toResponseBody("application/octet-stream".toMediaType())
        assertArrayEquals(content, BoundedBody.readBytes(body, ceilingBytes = 2048L))
    }

    @Test
    fun `readBytes over the ceiling throws the typed ceiling exception`() {
        val body = ByteArray(4096).toResponseBody("application/octet-stream".toMediaType())
        try {
            BoundedBody.readBytes(body, ceilingBytes = 2048L)
            fail("Expected BodySizeCeilingException")
        } catch (e: BoundedBody.BodySizeCeilingException) {
            assertEquals(2048L, e.ceilingBytes)
        }
    }

    @Test
    fun `readString strips a leading UTF-8 BOM -- clean XML prolog downstream`() {
        val body = "﻿<?xml version=\"1.0\"?><root/>".toResponseBody(plainText)
        assertEquals(
            "<?xml version=\"1.0\"?><root/>",
            BoundedBody.readString(body, ceilingBytes = 1024L),
        )
    }

    @Test
    fun `production ceilings are pinned`() {
        assertEquals(8L * 1024 * 1024, BoundedBody.XML_BODY_CEILING_BYTES)
        assertEquals(20L * 1024 * 1024, BoundedBody.ART_BODY_CEILING_BYTES)
    }
}
