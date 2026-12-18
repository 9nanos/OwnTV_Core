package tv.own.owntv.core.setup

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import tv.own.owntv.core.backup.BackupContainer
import tv.own.owntv.core.backup.BackupManager
import tv.own.owntv.core.setup.SourceImporter.ImportState
import tv.own.owntv.core.setup.SourceImporter.SetupFailure
import java.io.File
import java.io.IOException

/**
 * A backup restore must never be left at Running. Before, a throw from the file probe, from a
 * restore that died part-way or from queueing the restored playlists escaped to the caller's
 * coroutine — logged there, and the wizard sat on "Restoring…" for good.
 */
class BackupRestoreFlowTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val all = BackupManager.Section.entries.toSet()
    private val state = MutableStateFlow<ImportState>(ImportState.Idle)
    private var syncsQueued = 0

    /** Reads files the way [BackupManager] does, through the real [BackupContainer]; nothing is applied. */
    private open inner class ContainerOps : BackupRestoreOps {
        override suspend fun isSealed(file: File) =
            BackupContainer.probe(file) == BackupContainer.Kind.ENCRYPTED_CONTAINER

        override suspend fun sectionsIn(file: File) = runCatching {
            BackupContainer.open(file)
            BackupManager.Inspection(sections = all, encrypted = false)
        }

        // Deliberately not wrapped in a Result: a throw that escapes import() must be handled too.
        override suspend fun import(
            file: File,
            sections: Set<BackupManager.Section>,
            password: String?,
            deviceSettings: Boolean,
        ): Result<BackupManager.ImportSummary> {
            BackupContainer.open(file, password)
            return Result.success(BackupManager.ImportSummary(items = 1))
        }
    }

    private fun flow(ops: BackupRestoreOps, syncThrows: Exception? = null) =
        BackupRestoreFlow(ops, state) {
            syncsQueued++
            syncThrows?.let { throw it }
        }

    private fun file(name: String, bytes: ByteArray) = File(folder.root, name).apply { writeBytes(bytes) }

    /** A zip local-file header cut off a few bytes in — a download or copy that stopped early. */
    private fun truncatedZip() = file("cut.own", byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x14, 0x00, 0x08))

    @Test
    fun `truncated container fails as unreadable instead of staying Running`() = runTest {
        val ok = flow(ContainerOps()).importBackup(truncatedZip(), all, deviceSettings = false)

        assertFalse(ok)
        assertEquals(ImportState.Failed(SetupFailure.BackupRead), state.value)
    }

    @Test
    fun `empty file fails as unreadable`() = runTest {
        val ok = flow(ContainerOps()).importBackup(file("empty.own", ByteArray(0)), all, deviceSettings = false)

        assertFalse(ok)
        assertEquals(ImportState.Failed(SetupFailure.BackupRead), state.value)
    }

    @Test
    fun `io error while probing the file is a failure, not a hang`() = runTest {
        val ops = object : ContainerOps() {
            override suspend fun isSealed(file: File): Boolean = throw IOException("EIO: I/O error")
        }

        val ok = flow(ops).importBackup(file("x.own", "{}".toByteArray()), all, deviceSettings = false)

        assertFalse(ok)
        assertEquals(ImportState.Failed(SetupFailure.BackupRead), state.value)
    }

    @Test
    fun `full disk mid-restore fails as restore failed`() = runTest {
        val ops = object : ContainerOps() {
            override suspend fun sectionsIn(file: File) =
                Result.success(BackupManager.Inspection(sections = all, encrypted = false))

            override suspend fun import(
                file: File,
                sections: Set<BackupManager.Section>,
                password: String?,
                deviceSettings: Boolean,
            ): Result<BackupManager.ImportSummary> = throw IOException("write failed: ENOSPC (No space left on device)")
        }

        val ok = flow(ops).importBackup(file("x.own", "{}".toByteArray()), all, deviceSettings = false)

        assertFalse(ok)
        assertEquals(ImportState.Failed(SetupFailure.Restore), state.value)
        assertEquals(0, syncsQueued)
    }

    @Test
    fun `truncated file given a password fails as restore failed`() = runTest {
        // Passes the cheap inspection, breaks when actually opened.
        val ops = object : ContainerOps() {
            override suspend fun sectionsIn(file: File) =
                Result.success(BackupManager.Inspection(sections = all, encrypted = true))
        }
        val flow = flow(ops)
        val f = truncatedZip()

        assertFalse(flow.importBackup(f, all, deviceSettings = false))
        assertTrue(state.value is ImportState.NeedPassword)

        assertFalse(flow.restoreWithPassword(f, "secret", all, deviceSettings = false))
        assertEquals(ImportState.Failed(SetupFailure.Restore), state.value)
    }

    @Test
    fun `a Result failure from the restore is still Failed Restore`() = runTest {
        val ops = object : ContainerOps() {
            override suspend fun import(
                file: File,
                sections: Set<BackupManager.Section>,
                password: String?,
                deviceSettings: Boolean,
            ): Result<BackupManager.ImportSummary> = Result.failure(IllegalStateException("Corrupt backup header"))
        }

        assertFalse(flow(ops).restoreWithPassword(file("x.own", "{}".toByteArray()), "pw", all, false))
        assertEquals(ImportState.Failed(SetupFailure.Restore), state.value)
    }

    @Test
    fun `wrong password asks again`() = runTest {
        val ops = object : ContainerOps() {
            override suspend fun import(
                file: File,
                sections: Set<BackupManager.Section>,
                password: String?,
                deviceSettings: Boolean,
            ): Result<BackupManager.ImportSummary> = Result.failure(BackupManager.WrongPasswordException())
        }
        val f = file("x.own", "{}".toByteArray())

        assertFalse(flow(ops).restoreWithPassword(f, "nope", all, false))
        assertEquals(ImportState.NeedPassword(f, retry = true, sealed = false), state.value)
    }

    @Test
    fun `io error re-probing after a wrong password is a failure, not a hang`() = runTest {
        val ops = object : ContainerOps() {
            override suspend fun isSealed(file: File): Boolean = throw IOException("EIO")
            override suspend fun import(
                file: File,
                sections: Set<BackupManager.Section>,
                password: String?,
                deviceSettings: Boolean,
            ): Result<BackupManager.ImportSummary> = Result.failure(BackupManager.WrongPasswordException())
        }

        assertFalse(flow(ops).restoreWithPassword(file("x.own", "{}".toByteArray()), "nope", all, false))
        assertEquals(ImportState.Failed(SetupFailure.Restore), state.value)
    }

    @Test
    fun `a restore that worked is not reported failed when queueing the playlist sync throws`() = runTest {
        val ok = flow(ContainerOps(), syncThrows = IllegalStateException("WorkManager is not initialized"))
            .importBackup(file("legacy.json", "{\"version\":1}".toByteArray()), all, deviceSettings = false)

        assertTrue(ok)
        assertEquals(1, syncsQueued)
        assertEquals(ImportState.Success(restoredItems = 1, passwordsOmitted = true), state.value)
    }

    @Test
    fun `cancellation thrown by the restore propagates and leaves Idle`() = runTest {
        val ops = object : ContainerOps() {
            override suspend fun import(
                file: File,
                sections: Set<BackupManager.Section>,
                password: String?,
                deviceSettings: Boolean,
            ): Result<BackupManager.ImportSummary> = throw CancellationException("user left")
        }

        assertCancels { flow(ops).importBackup(file("legacy.json", "{}".toByteArray()), all, false) }
        assertEquals(ImportState.Idle, state.value)
    }

    @Test
    fun `cancellation caught by runCatching inside BackupManager still propagates`() = runTest {
        val ops = object : ContainerOps() {
            override suspend fun sectionsIn(file: File) =
                Result.failure<BackupManager.Inspection>(CancellationException("user left"))
        }

        assertCancels { flow(ops).importBackup(file("legacy.json", "{}".toByteArray()), all, false) }
        assertEquals(ImportState.Idle, state.value)
    }

    @Test
    fun `cancellation while queueing restored playlists propagates`() = runTest {
        assertCancels {
            flow(ContainerOps(), syncThrows = CancellationException("user left"))
                .importBackup(file("legacy.json", "{}".toByteArray()), all, false)
        }
        assertEquals(ImportState.Idle, state.value)
    }

    private suspend fun assertCancels(block: suspend () -> Unit) {
        try {
            block()
            fail("expected CancellationException")
        } catch (_: CancellationException) {
        }
    }
}
