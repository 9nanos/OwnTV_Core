package tv.own.owntv.core.setup

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import tv.own.owntv.core.backup.BackupManager
import tv.own.owntv.core.setup.SourceImporter.ImportState
import tv.own.owntv.core.setup.SourceImporter.SetupFailure
import java.io.File

/** The three [BackupManager] calls a restore makes — a seam, so the flow is testable without a database. */
internal interface BackupRestoreOps {
    suspend fun isSealed(file: File): Boolean
    suspend fun sectionsIn(file: File): Result<BackupManager.Inspection>
    suspend fun import(
        file: File,
        sections: Set<BackupManager.Section>,
        password: String?,
        deviceSettings: Boolean,
    ): Result<BackupManager.ImportSummary>

    companion object {
        fun of(backup: BackupManager): BackupRestoreOps = object : BackupRestoreOps {
            override suspend fun isSealed(file: File) = backup.isSealed(file)
            override suspend fun sectionsIn(file: File) = backup.sectionsIn(file)
            override suspend fun import(
                file: File,
                sections: Set<BackupManager.Section>,
                password: String?,
                deviceSettings: Boolean,
            ) = backup.import(file, sections, backupPassword = password, deviceSettings = deviceSettings)
        }
    }
}

/**
 * [SourceImporter]'s backup restore: Running → NeedPassword / Success / Failed.
 *
 * **Every way out of Running is a state.** A throw anywhere in here — an I/O error while probing the
 * file, a truncated or garbage backup, a full disk mid-restore, a database or WorkManager failure —
 * used to escape to the caller's coroutine, where it was only logged, and leave the wizard on
 * "Restoring…" for good. It now ends in [ImportState.Failed]: [SetupFailure.BackupRead] while the file
 * is still being looked at, [SetupFailure.Restore] once applying it has begun. Cancellation is the
 * one exception that still propagates, with the state back at Idle like every other cancelled import.
 */
internal class BackupRestoreFlow(
    private val ops: BackupRestoreOps,
    private val state: MutableStateFlow<ImportState>,
    /** Queues a catalogue sync for restored playlists; best effort, a restore does not fail on it. */
    private val syncRestoredSources: suspend () -> Unit,
) {

    suspend fun importBackup(
        file: File,
        sections: Set<BackupManager.Section>,
        deviceSettings: Boolean,
    ): Boolean {
        state.value = ImportState.Running
        val halted = guarded(SetupFailure.BackupRead) {
            // A sealed .own reveals nothing before it is decrypted — ask for the password first.
            if (ops.isSealed(file)) {
                state.value = ImportState.NeedPassword(file, sealed = true)
                return@guarded true
            }
            val inspection = ops.sectionsIn(file).getOrElse {
                rethrowIfCancelled(it)
                Log.w(TAG, "Backup could not be read", it)
                state.value = ImportState.Failed(SetupFailure.BackupRead)
                return@guarded null
            }
            if (inspection.encrypted) {
                state.value = ImportState.NeedPassword(file)
                return@guarded true
            }
            false
        }
        // true: waiting for a password; null: failed. Either way the state already says so.
        if (halted != false) return false
        return restore(file, null, sections, deviceSettings)
    }

    suspend fun restoreWithPassword(
        file: File,
        password: String?,
        sections: Set<BackupManager.Section>,
        deviceSettings: Boolean,
    ): Boolean {
        state.value = ImportState.Running
        return restore(file, password, sections, deviceSettings)
    }

    private suspend fun restore(
        file: File,
        password: String?,
        sections: Set<BackupManager.Section>,
        deviceSettings: Boolean,
    ): Boolean = guarded(SetupFailure.Restore) {
        val result = ops.import(file, sections, password, deviceSettings)
        val summary = result.getOrElse {
            rethrowIfCancelled(it)
            if (it is BackupManager.WrongPasswordException) {
                state.value = ImportState.NeedPassword(file, retry = true, sealed = ops.isSealed(file))
            } else {
                Log.w(TAG, "Backup restore failed", it)
                state.value = ImportState.Failed(SetupFailure.Restore)
            }
            return@guarded false
        }
        if (BackupManager.Section.SOURCES in sections) {
            // The data is already in; failing here would hide a restore that worked. The playlists
            // can still be synced by hand, as they could before this step existed.
            try {
                syncRestoredSources()
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                Log.w(TAG, "Restore succeeded, queueing the playlist sync did not", e)
            }
        }
        state.value = ImportState.Success(
            restoredItems = summary.items,
            passwordsOmitted = password.isNullOrBlank(),
            skippedSources = summary.skippedSources,
            invalidLocale = summary.invalidLocale,
        )
        true
    } ?: false

    /** Runs [block]; a throw other than cancellation becomes `Failed(failure)` and null. */
    private suspend fun <T> guarded(failure: SetupFailure, block: suspend () -> T): T? =
        try {
            block()
        } catch (c: CancellationException) {
            state.value = ImportState.Idle
            throw c
        } catch (e: Exception) {
            Log.w(TAG, "Backup restore aborted", e)
            state.value = ImportState.Failed(failure)
            null
        }

    /** [BackupManager] wraps its work in `runCatching`, which also catches a cancellation. */
    private fun rethrowIfCancelled(t: Throwable) {
        if (t is CancellationException) throw t
    }

    private companion object {
        const val TAG = "SourceImporter"
    }
}
