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

package com.voxmachinaaudio.player.ui.components

import android.util.Log
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.documentfile.provider.DocumentFile
import com.voxmachinaaudio.player.data.saf.OpenPrimaryVolumeTreeContract
import com.voxmachinaaudio.player.data.saf.TreeGrantResult
import com.voxmachinaaudio.player.data.saf.takeTreeGrant
import com.voxmachinaaudio.player.ui.screens.GrantedTreeStrings

/**
 * Shared SAF tree-picker launcher for grant entry points.
 *
 * Encapsulates the picker contract, [takeTreeGrant] call (read and write), display-name
 * resolution, SD-card-root-blocked toast, and `onGranted` dispatch. Callers supply
 * a callback `(uri, displayName, authority) -> Unit`; the callback is typically wired
 * to [com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel.onLibraryRootGranted]
 * so the DAO write runs on `viewModelScope` and survives dialog dismissal mid-flight.
 *
 * Returns a `() -> Unit` lambda that callers invoke to open the picker.
 *
 * Shared by both [GrantedTreeDialog] and [com.voxmachinaaudio.player.ui.screens.LibraryRootsScreen]. The DAO write is in the ViewModel (viewModelScope-owned);
 * this composable only handles OS-surface concerns (permission take, name resolution,
 * toast display).
 */
@Composable
fun rememberGrantedTreeLauncher(
    onGranted: (uri: String, displayName: String, authority: String) -> Unit,
): () -> Unit {
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(
        contract = OpenPrimaryVolumeTreeContract(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        if (takeTreeGrant(context.contentResolver, uri) == TreeGrantResult.FAILED) {
            Log.w("rememberGrantedTreeLauncher", "takePersistableUriPermission failed for $uri")
            Toast.makeText(
                context,
                GrantedTreeStrings.SNACKBAR_PERMISSION_FAILED,
                Toast.LENGTH_LONG,
            ).show()
            return@rememberLauncherForActivityResult
        }
        // A null-authority URI is pathological; do not persist.
        // A URI with no authority cannot be re-opened by a ContentResolver and
        // would produce a LibraryRootEntity with an empty authority string that
        // the SAF walker cannot reconcile. Treat identically to permission failure.
        if (uri.authority == null) {
            Log.w("rememberGrantedTreeLauncher", "URI has null authority — discarding grant for $uri")
            Toast.makeText(
                context,
                GrantedTreeStrings.SNACKBAR_PERMISSION_FAILED,
                Toast.LENGTH_LONG,
            ).show()
            return@rememberLauncherForActivityResult
        }
        val docFile = DocumentFile.fromTreeUri(context, uri)
        val resolvedName = docFile?.name
        val displayName = resolvedName
            ?: uri.lastPathSegment
            ?: GrantedTreeStrings.DEFAULT_GRANT_DISPLAY_NAME
        val authority = uri.authority!! // non-null guard above ensures this is safe
        // SD-card-root-blocked toast: ExternalStorage authority + non-primary segment
        // + unresolved display name is the actual OS-blocked-volume-root pattern.
        if (authority == "com.android.externalstorage.documents" &&
            resolvedName == null &&
            uri.lastPathSegment?.contains("primary") == false
        ) {
            Toast.makeText(
                context,
                GrantedTreeStrings.SNACKBAR_SDCARD_ROOT_BLOCKED,
                Toast.LENGTH_LONG,
            ).show()
        }
        onGranted(uri.toString(), displayName, authority)
    }
    return remember(launcher) { { launcher.launch(Unit) } }
}

/**
 * Opens the same folder picker the Library Roots screen uses. Provided once at the
 * app root, wired to the root-grant handler; rows that must ask for a folder to be
 * allowed again invoke it. The default does nothing.
 */
val LocalRegrantFolder = androidx.compose.runtime.staticCompositionLocalOf<() -> Unit> { {} }
