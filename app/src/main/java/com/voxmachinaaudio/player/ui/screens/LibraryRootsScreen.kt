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

package com.voxmachinaaudio.player.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.rooted.RootedDisplayPath
import com.voxmachinaaudio.player.ui.components.VoxScreenHeader
import com.voxmachinaaudio.player.ui.components.rememberGrantedTreeLauncher
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions


/**
 * Settings → Library Roots. Lists persisted SAF tree-URI grants and lets the
 * user add or revoke them.
 *
 * Picker choreography (permission take, name resolution, SD-card toast) is shared
 * via [rememberGrantedTreeLauncher]. The DAO write is the caller's [onGrantedTree],
 * which is wired to the ViewModel's 3-arg `onLibraryRootGranted` overload so it
 * runs on `viewModelScope` (survives Activity destruction).
 */
@Composable
fun LibraryRootsScreen(
    onBack: () -> Unit,
    onGrantedTree: (uri: String, displayName: String, authority: String) -> Unit = { _, _, _ -> },
    onRevokeTree: (treeUri: String) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val voxDims = LocalVoxDimensions.current
    val db = remember { AppDatabase.getInstance(context) }
    val dao = remember { db.libraryRootDao() }
    val roots by dao.observeAll().collectAsStateWithLifecycle(initialValue = emptyList())

    val launchPicker = rememberGrantedTreeLauncher(onGranted = onGrantedTree)

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = voxDims.horizontalPadding, vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
            VoxScreenHeader(
                title = GrantedTreeStrings.LIBRARY_ROOTS_TITLE,
                floating = true,
                onBack = onBack,
            )

            Spacer(modifier = Modifier.height(voxDims.spacerMd))

            if (roots.isEmpty()) {
                Text(
                    text = GrantedTreeStrings.ONBOARDING_BODY,
                    style = MaterialTheme.typography.bodyMedium,
                    color = DimWhite,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(modifier = Modifier.height(voxDims.spacerLg))
                FilledTonalButton(
                    onClick = launchPicker,
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = WarmWhiteAccent.copy(alpha = 0.18f),
                        contentColor = WarmWhiteAccent,
                    ),
                    shape = RoundedCornerShape(voxDims.spacerXs),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(GrantedTreeStrings.CTA_GRANT, style = MaterialTheme.typography.labelMedium)
                }
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = true),
                    verticalArrangement = Arrangement.spacedBy(voxDims.spacerSm),
                ) {
                    items(roots, key = { it.id }) { entity ->
                        LibraryRootRow(
                            entity = entity,
                            voxDims = voxDims,
                            onRemove = {
                                // The entire revoke choreography (observer unregister,
                                // DAO remove, persistable release, cascade-delete songs +
                                // dir-cache rows) lives in LibrarySyncManager.revokeLibraryRoot
                                // and runs on viewModelScope via onLibraryRootRevoked. Composable
                                // scope cancellation mid-revoke would orphan rows; viewModelScope
                                // survives Activity destruction so the choreography completes.
                                onRevokeTree(entity.treeUri)
                            },
                        )
                    }
                }

                Spacer(modifier = Modifier.height(voxDims.spacerMd))

                FilledTonalButton(
                    onClick = launchPicker,
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = WarmWhiteAccent.copy(alpha = 0.18f),
                        contentColor = WarmWhiteAccent,
                    ),
                    shape = RoundedCornerShape(voxDims.spacerXs),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(GrantedTreeStrings.CTA_GRANT, style = MaterialTheme.typography.labelMedium)
                }
            }
        }
}

@Composable
private fun LibraryRootRow(
    entity: com.voxmachinaaudio.player.data.db.LibraryRootEntity,
    voxDims: com.voxmachinaaudio.player.ui.util.VoxDimensions,
    onRemove: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = voxDims.spacerXs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = entity.displayName,
                style = MaterialTheme.typography.bodyLarge,
                color = WarmWhiteAccent,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = volumeContextOf(entity.treeUri),
                style = MaterialTheme.typography.bodySmall,
                color = DimWhite,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        IconButton(onClick = onRemove) {
            Icon(
                imageVector = Icons.Filled.Close,
                contentDescription = GrantedTreeStrings.A11Y_WITHDRAW_GRANT,
                tint = DimWhite,
            )
        }
    }
}

/**
 * Derive a human-readable breadcrumb subtitle from a persisted SAF tree-URI,
 * replacing the raw `content://com.android.externalstorage.documents/tree/primary%3AMusic`
 * noise with `<volume label> › <parent path segments>`. The title row already
 * shows the leaf folder name via [LibraryRootEntity.displayName]; this subtitle
 * carries the volume context + parent path so a deeply-granted root (e.g.
 * `primary:Music/Vinyl Rips/Jazz`) orients the listener as
 * "Internal storage › Music › Vinyl Rips" alongside the "Jazz" title.
 *
 * Parses the tree URI's authority + first path-segment-decoded `docId`:
 *   - Authority maps to volume label:
 *       - `com.android.externalstorage.documents` + `primary:` → "Internal storage"
 *       - `com.android.externalstorage.documents` + `home` (with or without colon)
 *         → "Documents" (some OEMs use `home` for user-documents area)
 *       - `com.android.externalstorage.documents` + `XXXX-XXXX:` → "Removable storage"
 *         (FAT/exFAT serial; SD card OR USB-OTG drive — the StorageVolume API can't
 *         reliably distinguish them without an OS call, so the umbrella label is honest)
 *       - `com.android.providers.downloads.documents` → "Downloads"
 *       - other authorities fall back to the authority's short-name with its first
 *         character uppercased (e.g. `com.example.foo.documents` → "Documents")
 *   - The docId path (after `:`) is split on `/`, the leaf segment is dropped
 *     (already shown as title), and the remaining parent segments are joined
 *     with ` › ` and appended after the volume label.
 *   - A top-level grant (`primary:Music`) has no parent path → subtitle is just
 *     the volume label.
 *   - A volume-root grant (`primary:`) → just the volume label.
 *   - Malformed input falls back to the raw URI so the listener can at least
 *     see what they're looking at.
 */
private fun volumeContextOf(treeUriString: String): String {
    return try {
        val uri = android.net.Uri.parse(treeUriString)
        val segments = uri.pathSegments
        if (segments.size < 2 || segments[0] != "tree") return treeUriString
        val docId = android.net.Uri.decode(segments[1])
        val (volume, path) = if (docId.contains(':')) {
            val (v, p) = docId.split(':', limit = 2)
            v to p
        } else {
            docId to ""
        }
        val volumeLabel = when (uri.authority) {
            "com.android.externalstorage.documents" -> when {
                volume == "primary" -> RootedDisplayPath.INTERNAL_LABEL
                volume == "home" -> "Documents"
                volume.matches(RootedDisplayPath.removableSerial) -> RootedDisplayPath.REMOVABLE_LABEL
                else -> "${RootedDisplayPath.EXTERNAL_PREFIX}$volume"
            }
            "com.android.providers.downloads.documents" -> "Downloads"
            "com.android.providers.media.documents" -> "Media"
            else -> uri.authority?.substringAfterLast('.')
                ?.replaceFirstChar { it.uppercase() }
                ?: "External"
        }
        // Strip the leaf segment — it's the title via displayName. The remaining
        // parent path becomes a breadcrumb under the volume label.
        val parentSegments = path.split('/').filter { it.isNotBlank() }.dropLast(1)
        if (parentSegments.isEmpty()) {
            volumeLabel
        } else {
            "$volumeLabel › ${parentSegments.joinToString(" › ")}"
        }
    } catch (_: Throwable) {
        treeUriString
    }
}
