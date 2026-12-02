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

import java.io.File

/**
 * Abstracts filesystem access for testability.
 * Default impl delegates to java.io.File; test impl uses in-memory stubs.
 *
 * Directory enumeration lives in `SafFilesystemScanner`; this accessor interface serves
 * [MediaAnnalist] and [LibrarySyncManager] for narrow file-stat operations that do not
 * require directory listing.
 */
interface FileSystemAccessor {
    fun listFiles(directory: File): List<File>
    fun isDirectory(file: File): Boolean
    fun lastModified(file: File): Long
    /** Returns the canonical path for symlink-cycle detection, or absolutePath on failure. */
    fun canonicalPath(file: File): String
}

class DefaultFileSystemAccessor : FileSystemAccessor {
    override fun listFiles(directory: File): List<File> =
        directory.listFiles()?.toList() ?: emptyList()

    override fun isDirectory(file: File): Boolean = file.isDirectory

    override fun lastModified(file: File): Long = file.lastModified()

    override fun canonicalPath(file: File): String =
        runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
}
