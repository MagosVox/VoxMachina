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

package com.voxmachinaaudio.player.data

import android.database.MatrixCursor
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Path-level proof artifact for Site 8b — the MediaStore cursor-read pattern in
 * [LibrarySyncManager.queryMediaStoreSongs] for `releaseYear`, `bitDepth`,
 * `sampleRate`. Required by Logis Veritas Gate 1 [P0] closure.
 *
 * The cursor-read guard pattern at [LibrarySyncManager.readNullablePositiveInt]
 * is exercised against an in-memory [MatrixCursor] so the three branches the
 * production path takes are all covered with a real [android.database.Cursor]:
 *
 *   1. `columnIndex == -1` (column absent from projection): reads as null.
 *   2. `columnIndex >= 0` but stored value `<= 0` (MediaStore "absent" sentinel):
 *      reads as null via the `takeIf { it > 0 }` guard.
 *   3. `columnIndex >= 0` with positive value: reads as the integer.
 *
 * TA1: Constructs MatrixCursor instances reflecting realistic projection scenarios
 *      (column present + positive value, present + zero, present + negative,
 *      absent), drives [LibrarySyncManager.readNullablePositiveInt], and asserts
 *      the expected null-or-value outcome at each branch.
 *
 * TA2: Users on devices where MediaStore does not expose `bits_per_sample` /
 *      `samplerate` (API 29-30 always; API 31-35 most OEMs) see Bit Depth and
 *      Sample Rate facets auto-hide in the Discerning Sieve dialog because
 *      every track has null fidelity values. Users on devices that do expose
 *      the columns see correct integer values populate the facets. Users with
 *      tracks where MediaStore stores YEAR=0 (tag absent) see those tracks land
 *      in the "Older" decade bucket via null, not in a spurious "year 0" bucket.
 *
 * TA3: Preserves [charter.§I.1] honor-or-refuse posture — no path through the
 *      guard fabricates a value when the column is absent or the stored value
 *      is non-positive. Null is the only return when truth is unavailable.
 *
 * Rite of the Discerning Sieve — Gate 1 close (Logis [P0] artifact closure).
 */
@RunWith(AndroidJUnit4::class)
class CursorReadGuardsTest {

    /**
     * Branch (a) — column absent: `getColumnIndex` returns -1, guard returns null.
     */
    @Test
    fun column_absent_returns_null() {
        // Cursor with only "_id" column; no "year" projection.
        val cursor = MatrixCursor(arrayOf("_id"))
        cursor.addRow(arrayOf(42L))
        cursor.moveToFirst()

        val yearCol = cursor.getColumnIndex("year")
        assertEquals("YEAR column should be absent", -1, yearCol)
        assertNull(LibrarySyncManager.readNullablePositiveInt(cursor, yearCol))
    }

    /**
     * Branch (b) — column present, stored value 0: guard returns null.
     */
    @Test
    fun column_present_value_zero_returns_null() {
        val cursor = MatrixCursor(arrayOf("_id", "year"))
        cursor.addRow(arrayOf(42L, 0))
        cursor.moveToFirst()

        val yearCol = cursor.getColumnIndex("year")
        assertEquals(1, yearCol)
        assertNull(LibrarySyncManager.readNullablePositiveInt(cursor, yearCol))
    }

    /**
     * Branch (b) — column present, stored value negative (some MediaStore impls
     * use -1 for absent integer fields): guard returns null.
     */
    @Test
    fun column_present_value_negative_returns_null() {
        val cursor = MatrixCursor(arrayOf("_id", "year"))
        cursor.addRow(arrayOf(42L, -1))
        cursor.moveToFirst()

        val yearCol = cursor.getColumnIndex("year")
        assertNull(LibrarySyncManager.readNullablePositiveInt(cursor, yearCol))
    }

    /**
     * Branch (c) — column present, stored value positive: guard returns that value.
     */
    @Test
    fun column_present_value_positive_returns_value() {
        val cursor = MatrixCursor(arrayOf("_id", "year"))
        cursor.addRow(arrayOf(42L, 1985))
        cursor.moveToFirst()

        val yearCol = cursor.getColumnIndex("year")
        assertEquals(1985, LibrarySyncManager.readNullablePositiveInt(cursor, yearCol))
    }

    /**
     * Branch (c) boundary — value exactly 1 (smallest positive): not filtered.
     * Guards against off-by-one drift where a future maintainer changes
     * `it > 0` to `it >= 2` or similar.
     */
    @Test
    fun column_present_value_one_returns_one() {
        val cursor = MatrixCursor(arrayOf("_id", "bit_depth"))
        cursor.addRow(arrayOf(42L, 1))
        cursor.moveToFirst()

        val bitsCol = cursor.getColumnIndex("bit_depth")
        assertEquals(1, LibrarySyncManager.readNullablePositiveInt(cursor, bitsCol))
    }

    /**
     * Realistic fidelity scenario — typical FLAC track on a device that exposes
     * the fidelity columns: 24-bit / 96000 Hz / 1985 release.
     */
    @Test
    fun realistic_flac_track_all_three_columns_populated() {
        val cursor = MatrixCursor(arrayOf("_id", "year", "bits_per_sample", "samplerate"))
        cursor.addRow(arrayOf(42L, 1985, 24, 96000))
        cursor.moveToFirst()

        val yearCol = cursor.getColumnIndex("year")
        val bitsCol = cursor.getColumnIndex("bits_per_sample")
        val rateCol = cursor.getColumnIndex("samplerate")

        assertEquals(1985, LibrarySyncManager.readNullablePositiveInt(cursor, yearCol))
        assertEquals(24, LibrarySyncManager.readNullablePositiveInt(cursor, bitsCol))
        assertEquals(96000, LibrarySyncManager.readNullablePositiveInt(cursor, rateCol))
    }

    /**
     * Realistic API 30 scenario — fidelity columns absent from projection,
     * YEAR present with valid value: only releaseYear populates, fidelity nulls.
     */
    @Test
    fun realistic_api_30_scenario_year_only() {
        // PROJECTION on API 30 omits bits_per_sample / samplerate per the API 31+ gate.
        val cursor = MatrixCursor(arrayOf("_id", "year"))
        cursor.addRow(arrayOf(42L, 2003))
        cursor.moveToFirst()

        val yearCol = cursor.getColumnIndex("year")
        val bitsCol = cursor.getColumnIndex("bits_per_sample")
        val rateCol = cursor.getColumnIndex("samplerate")

        assertEquals(2003, LibrarySyncManager.readNullablePositiveInt(cursor, yearCol))
        assertNull(LibrarySyncManager.readNullablePositiveInt(cursor, bitsCol))
        assertNull(LibrarySyncManager.readNullablePositiveInt(cursor, rateCol))
    }
}
