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

package android.net

/**
 * Minimal [android.net.Uri] subclass for pure-JVM unit tests.
 *
 * Android's [Uri.parse] returns `null` under
 * `testOptions { unitTests.isReturnDefaultValues = true }` because the
 * stubbed framework method `return-default-values` produces null. This subclass
 * lives in the `android.net` package so it can access [Uri]'s package-private
 * constructor; callers in the test source root construct it via
 * `FakeUriForQuietAnnalistTests("content://...")` and read it back through the
 * normal `toString()` contract the Quiet Annalist predicate exercises.
 *
 * Only [toString] carries semantics — the rest of the abstract surface returns
 * safe defaults. Do NOT use this for tests that exercise the broader
 * [android.net.Uri] API.
 *
 * **Framework-namespace divergence (Quiet Annalist G1 Veritas — Juris P2 absorption):**
 * sibling test fakes in this codebase
 * ([com.example.voxmachinasecundus.data.saf.FakeStorageVolumeProvider],
 * [com.example.voxmachinasecundus.data.saf.FakePersistableUriPermissionProbe])
 * live in the project namespace. This fake instead sits in the framework
 * `android.net` namespace because [Uri]'s constructor is package-private and the
 * pure-JVM test config does not load Robolectric. Doctrinally tolerated as an
 * explicit framework-namespace test seam — scoped to `src/test` only, never reaches
 * the production classpath. Verified by `find app/src/main -name "FakeUri*"` returning
 * nothing at G1 close.
 *
 * Rite of the Quiet Annalist — Gate 1 (rev6) proof artifact support.
 */
internal class FakeUriForQuietAnnalistTests(private val s: String) : Uri() {
    override fun toString(): String = s
    override fun buildUpon(): Uri.Builder? = null
    override fun getAuthority(): String? = null
    override fun getEncodedAuthority(): String? = null
    override fun getEncodedFragment(): String? = null
    override fun getEncodedPath(): String? = null
    override fun getEncodedQuery(): String? = null
    override fun getEncodedSchemeSpecificPart(): String? = null
    override fun getEncodedUserInfo(): String? = null
    override fun getFragment(): String? = null
    override fun getHost(): String? = null
    override fun getLastPathSegment(): String? = null
    override fun getPath(): String? = null
    override fun getPathSegments(): MutableList<String> = mutableListOf()
    override fun getPort(): Int = -1
    override fun getQuery(): String? = null
    override fun getScheme(): String? = null
    override fun getSchemeSpecificPart(): String? = null
    override fun getUserInfo(): String? = null
    override fun isHierarchical(): Boolean = true
    override fun isRelative(): Boolean = false
    override fun describeContents(): Int = 0
    override fun writeToParcel(dest: android.os.Parcel, flags: Int) {}
}
