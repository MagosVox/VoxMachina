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

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.storage.StorageManager
import android.util.Log
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts

/**
 * SAF tree-picker contract that launches the picker pre-positioned at the
 * primary external storage volume root, via
 * `StorageManager.primaryStorageVolume.createOpenDocumentTreeIntent()` (API 24+).
 *
 * Why this and not [ActivityResultContracts.OpenDocumentTree] with an
 * `EXTRA_INITIAL_URI` hint: passing a hand-rolled document URI as the hint
 * (e.g. `primary:Music`) can poison DocumentsUI's navigation cache on some
 * pickers, leaving the user inside a folder they can't enumerate or accept.
 * The volume's own `createOpenDocumentTreeIntent()` is built by the platform
 * with its internal extras set correctly and lands the picker reliably at
 * the volume root.
 *
 * Falls through to the stock [ActivityResultContracts.OpenDocumentTree] on
 * the impossibly-rare case of [StorageManager] being unavailable or below
 * API 24.
 *
 * Pure SAF-domain plumbing (StorageManager + ActivityResultContract); no UI responsibility.
 */
internal class OpenPrimaryVolumeTreeContract : ActivityResultContract<Unit, Uri?>() {

    private val fallback = ActivityResultContracts.OpenDocumentTree()

    override fun createIntent(context: Context, input: Unit): Intent {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val sm = context.getSystemService(Context.STORAGE_SERVICE) as? StorageManager
            val vol = sm?.primaryStorageVolume
            if (vol != null) return vol.createOpenDocumentTreeIntent()
        }
        return fallback.createIntent(context, null)
    }

    // Log unexpected non-OK resultCodes too (OEM picker crash returns vendor codes):
    // a vendor resultCode (e.g. 3, -2) must not land silently as a null return
    // with no trace of what the picker did.
    override fun parseResult(resultCode: Int, intent: Intent?): Uri? {
        if (resultCode == android.app.Activity.RESULT_OK) {
            val data = intent?.data
            if (data == null) {
                // RESULT_OK with null data is an unexpected OS
                // contract violation — log it so diagnostics can surface OEM picker
                // regressions.
                Log.w(TAG, "parseResult: RESULT_OK but intent.data is null — picker returned no URI")
            }
            return data
        }
        if (resultCode != android.app.Activity.RESULT_CANCELED) {
            Log.w(TAG, "parseResult: unexpected resultCode=$resultCode from SAF picker")
        }
        return null
    }

    companion object {
        private const val TAG = "OpenPrimaryVolumeTreeContract"
    }
}
