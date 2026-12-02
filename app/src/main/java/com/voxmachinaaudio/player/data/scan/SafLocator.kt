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

package com.voxmachinaaudio.player.data.scan

import android.net.Uri

/**
 * Bundled (treeUri, parentDocId) coordinate for SAF-rooted lookups that need both
 * the granted tree URI (for [android.provider.DocumentsContract.buildChildDocumentsUriUsingTree])
 * and the parent document ID (for child-folder identification).
 *
 * One nullable parameter (`SafLocator?`) on [com.voxmachinaaudio.player.data.MediaAnnalist.extractMetadata]
 * (URI overload) and on all 10 URI-overload extractors. Cleaner than two separate
 * `treeUri: Uri?, parentDocId: String?` params: when one is null both must be, the
 * bundling enforces the invariant at the type level.
 *
 * Resolution happens at [com.voxmachinaaudio.player.data.MediaAnnalist.buildEntity]
 * before [extractMetadata] is called; null on MS-seed paths (no SAF coords).
 */
data class SafLocator(val treeUri: Uri, val parentDocId: String)
