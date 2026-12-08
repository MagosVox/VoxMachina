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

package com.voxmachinaaudio.player.data.saf

import android.content.ContentResolver
import android.content.Context
import android.content.UriPermission
import android.net.Uri
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

/**
 * Test support: a [ContentResolver] whose persisted-grant table behaves like the
 * platform's (all-or-nothing take, flag-wise release, a live read of what is
 * currently persisted) and which records every take and release it is asked
 * for. [refuseTake] lets a test make the platform refuse a given flag set with
 * a [SecurityException], the way a provider that offers no write access does.
 *
 * Needs a Robolectric context (the platform [UriPermission] constructor is
 * reached by reflection).
 */
internal class RecordingGrantResolver(context: Context) : ContentResolver(context) {

    /** Every `takePersistableUriPermission` call, in order, refused or not. */
    val takeCalls = mutableListOf<Pair<Uri, Int>>()

    /** Every `releasePersistableUriPermission` call, in order. */
    val releaseCalls = mutableListOf<Pair<Uri, Int>>()

    /** Return true for a flag set the platform should refuse with a [SecurityException]. */
    var refuseTake: (Int) -> Boolean = { false }

    private val persisted = linkedMapOf<Uri, Int>()

    /** Puts a grant straight into the persisted table (a grant from an earlier session). */
    fun seed(uri: Uri, modeFlags: Int) {
        persisted[uri] = modeFlags
    }

    /** The flags currently persisted for [uri], 0 when none. */
    fun persistedFlags(uri: Uri): Int = persisted[uri] ?: 0

    override fun takePersistableUriPermission(uri: Uri, modeFlags: Int) {
        takeCalls += uri to modeFlags
        if (refuseTake(modeFlags)) throw SecurityException("refused flags $modeFlags for $uri")
        persisted[uri] = (persisted[uri] ?: 0) or modeFlags
    }

    override fun releasePersistableUriPermission(uri: Uri, modeFlags: Int) {
        releaseCalls += uri to modeFlags
        val remaining = (persisted[uri] ?: 0) and modeFlags.inv()
        if (remaining == 0) persisted.remove(uri) else persisted[uri] = remaining
    }

    override fun getPersistedUriPermissions(): List<UriPermission> =
        persisted.map { (uri, flags) ->
            ReflectionHelpers.callConstructor(
                UriPermission::class.java,
                ClassParameter.from(Uri::class.java, uri),
                ClassParameter.from(Int::class.javaPrimitiveType!!, flags),
                ClassParameter.from(Long::class.javaPrimitiveType!!, 0L),
            )
        }
}
