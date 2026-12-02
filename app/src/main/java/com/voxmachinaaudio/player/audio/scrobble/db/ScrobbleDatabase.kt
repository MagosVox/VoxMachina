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

package com.voxmachinaaudio.player.audio.scrobble.db

import android.content.Context
import androidx.annotation.VisibleForTesting
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Room database for the offline scrobble queue. Android-edge (Charter §I.6).
 *
 * Separate from AppDatabase — the scrobble queue has no dependency on the
 * library cache and must survive library resets. Sibling migration chain
 * (own version counter, starting at 1) — NEVER the AppDatabase chain.
 *
 * [MIGRATION_1_2] is a real, purely-additive `ALTER TABLE ADD COLUMN` hop:
 * pending rows survive the schema bump. [fallbackToDestructiveMigration]
 * remains registered as the FALLBACK for any OTHER, unlisted schema hop
 * (downgrade, corruption), where destructive migration is an acceptable
 * loss; a real migration costs nothing and native-lane scrobble rows are
 * worth preserving across a column add.
 */
@Database(entities = [PendingScrobbleEntity::class], version = 2, exportSchema = false)
abstract class ScrobbleDatabase : RoomDatabase() {

    abstract fun scrobbleDao(): ScrobbleDao

    companion object {
        @Volatile
        private var instance: ScrobbleDatabase? = null

        /**
         * Adds [PendingScrobbleEntity.nativeSongId],
         * [PendingScrobbleEntity.deadLetteredAtMs], and
         * [PendingScrobbleEntity.sourceServerId] — all nullable, no `DEFAULT`
         * clause needed, every pre-existing row reads `NULL` for all three
         * post-migration. Touches no other column, drops nothing, copies no data
         * through a temp table — an in-place `ALTER TABLE` only. See
         * [ScrobbleDatabase] class KDoc for why this hop is real rather than
         * destructive-fallback.
         *
         * ⛔ FORWARD TRIPWIRE (house convention, mirrors AppDatabase): while v2
         * is UNSHIPPED, further schema changes amend this migration's body IN
         * PLACE — do not open a new hop for pre-release churn. Once v2 ships in
         * a release, [MIGRATION_1_2] is SEALED: any further schema change opens
         * `MIGRATION_2_3` instead of touching this body.
         */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE pending_scrobbles ADD COLUMN nativeSongId TEXT")
                db.execSQL("ALTER TABLE pending_scrobbles ADD COLUMN deadLetteredAtMs INTEGER")
                db.execSQL("ALTER TABLE pending_scrobbles ADD COLUMN sourceServerId TEXT")
            }
        }

        fun getInstance(context: Context): ScrobbleDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    ScrobbleDatabase::class.java,
                    "vox_scrobble",
                )
                    .addMigrations(MIGRATION_1_2)
                    .fallbackToDestructiveMigration(dropAllTables = true)
                    .build()
                    .also { instance = it }
            }

        /**
         * Test-only teardown seam. [getInstance] is a process-lifetime singleton
         * by design (production never tears it down), but a Robolectric test
         * that exercises
         * [com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade]'s
         * reattachment path initializes it against a real, file-backed
         * `vox_scrobble` database — the same cross-test-class
         * singleton-survives-the-Robolectric-reset hazard
         * [com.voxmachinaaudio.player.data.db.AppDatabase.resetForTest]'s
         * own KDoc documents for its sibling singleton. Test-only: no production
         * call site exists or should ever be added.
         */
        @VisibleForTesting
        internal fun resetForTest() {
            synchronized(this) {
                instance?.close()
                instance = null
            }
        }
    }
}
