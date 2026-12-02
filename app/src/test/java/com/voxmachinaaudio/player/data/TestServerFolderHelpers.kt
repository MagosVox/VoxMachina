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

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

/**
 * In-memory [ServerFolderLookup] for unit tests.
 *
 * Implements the interface directly — no Android Context, no DataStore dependency.
 * Mirrors the collision-suffix logic from [ServerFolderStore] using a plain
 * [MutableList] backed by the package-internal [sanitiseFolderName] function.
 *
 * Sovereign Archive Crusade Campaign V Gate 2.
 */
internal class InMemoryServerFolderLookup : ServerFolderLookup {

    val entries = mutableListOf<ServerFolderEntry>()

    override suspend fun getFolder(sourceServerId: String): String? =
        entries.firstOrNull { it.sourceServerId == sourceServerId }?.friendlyFolder

    override suspend fun recordFolderForFirstDownload(
        sourceServerId: String,
        candidateFriendlyName: String,
    ): String {
        val existing = entries.firstOrNull { it.sourceServerId == sourceServerId }
        if (existing != null) return existing.friendlyFolder

        val sanitised = sanitiseFolderName(candidateFriendlyName)
        val collision = entries.any { it.friendlyFolder == sanitised }
        val finalFolder = if (collision) {
            val shortHex = sourceServerId.replace("-", "").take(4)
            "$sanitised [$shortHex]"
        } else {
            sanitised
        }
        entries.add(ServerFolderEntry(sourceServerId, finalFolder, candidateFriendlyName))
        return finalFolder
    }

    override fun observeAll(): Flow<Map<String, ServerFolderEntry>> =
        flowOf(entries.associateBy { it.sourceServerId })
}
