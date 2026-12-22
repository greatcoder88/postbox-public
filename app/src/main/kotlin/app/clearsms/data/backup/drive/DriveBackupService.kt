package app.clearsms.data.backup.drive

import android.content.Context
import android.util.AtomicFile
import androidx.work.WorkManager
import dagger.hilt.android.qualifiers.ApplicationContext
import app.clearsms.data.backup.BackupManager
import app.clearsms.data.backup.DriveBackupArchive
import app.clearsms.data.backup.DriveBackupCoordinator
import app.clearsms.data.backup.DriveHttpTransport
import app.clearsms.data.backup.DriveJsonStore
import app.clearsms.data.backup.SettingsBackupManager
import app.clearsms.data.backup.RestoreResult
import app.clearsms.data.backup.SettingsRestoreResult
import app.clearsms.data.backup.SmsRestoreProgress
import app.clearsms.data.prefs.SettingsRepository
import app.clearsms.work.OtpAutoDeleteWorker
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.IOException
import java.io.File
import java.util.UUID
import javax.inject.Inject

/** Builds a new candidate from the existing exports before publishing to Drive. */
class DriveBackupService @Inject constructor(
    @ApplicationContext private val context: Context,
    private val backupManager: BackupManager,
    private val settingsBackupManager: SettingsBackupManager,
    private val settings: SettingsRepository,
) {
    data class Account(val id: String, val email: String)

    fun account(token: String): Account {
        val user = JSONObject(DriveHttpTransport().account(token)).getJSONObject("user")
        val id = user.getString("permissionId")
        val email = user.getString("emailAddress")
        require(id.isNotBlank() && email.isNotBlank()) { "Drive account is unavailable" }
        return Account(id, email)
    }

    data class Preview(
        val messageCount: Int,
        val createdAtMs: Long,
        val messages: ByteArray,
        val settings: ByteArray,
    )

    data class RestoreOutcome(val messages: RestoreResult, val settings: SettingsRestoreResult)
    class NoBackupException : IOException("No Drive backup found")
    class InvalidBackupException : IOException("Drive backup did not pass integrity verification")
    class NoRecoveryException : IOException("Recovery copy unavailable")

    /** Reads and verifies both payloads without touching the existing database. */
    fun previewLatest(token: String): Preview {
        val transport = DriveHttpTransport()
        val latest = DriveJsonStore(transport, token).list().maxByOrNull { it.createdAtMs }
            ?: throw NoBackupException()
        val archive = File.createTempFile("drive-preview-", ".zip", context.cacheDir)
        try {
            archive.outputStream().buffered().use { transport.download(token, latest.id, 256 * 1024 * 1024, it) }
            if (latest.size != archive.length() || !latest.sha256.equals(DriveBackupCoordinator.sha256(archive), ignoreCase = true)) {
                throw InvalidBackupException()
            }
            val contents = try {
                archive.inputStream().buffered().use { DriveBackupArchive.read(it) }
            } catch (_: DriveBackupArchive.InvalidArchiveException) {
                throw InvalidBackupException()
            }
            val count = backupManager.validateFrom(contents.messages.inputStream())
            settingsBackupManager.validateFrom(contents.settings.inputStream())
            return Preview(count, latest.createdAtMs, contents.messages, contents.settings)
        } finally {
            archive.delete()
        }
    }

    fun hasRecovery(): Boolean = File(context.filesDir, "pre-drive-restore.zip").exists()

    fun previewRecovery(): Preview {
        val file = File(context.filesDir, "pre-drive-restore.zip")
        if (!file.isFile) throw NoRecoveryException()
        if (file.length() > 256L * 1024 * 1024) throw InvalidBackupException()
        val contents = try {
            file.inputStream().buffered().use { DriveBackupArchive.read(it) }
        } catch (_: DriveBackupArchive.InvalidArchiveException) {
            throw InvalidBackupException()
        }
        val count = backupManager.validateFrom(contents.messages.inputStream())
        settingsBackupManager.validateFrom(contents.settings.inputStream())
        return Preview(count, file.lastModified(), contents.messages, contents.settings)
    }

    private fun pendingFile(id: UUID): File = File(File(context.filesDir, "drive-restore-pending"), "$id.zip")

    fun savePendingRestore(id: UUID, preview: Preview) {
        backupManager.validateFrom(preview.messages.inputStream())
        settingsBackupManager.validateFrom(preview.settings.inputStream())
        val target = pendingFile(id)
        if (!target.parentFile!!.exists() && !target.parentFile!!.mkdirs()) throw IOException("Could not create restore staging directory")
        val file = AtomicFile(target)
        val output = file.startWrite()
        try {
            DriveBackupArchive.write(output, preview.messages, preview.settings)
            file.finishWrite(output)
        } catch (e: Exception) {
            file.failWrite(output)
            throw IOException("Could not stage restore", e)
        }
    }

    fun readPendingRestore(id: UUID): Preview {
        val file = pendingFile(id)
        if (!file.isFile || file.length() > 256L * 1024 * 1024) throw IOException("Restore data unavailable")
        val contents = try {
            file.inputStream().buffered().use { DriveBackupArchive.read(it) }
        } catch (_: DriveBackupArchive.InvalidArchiveException) {
            throw InvalidBackupException()
        }
        val count = backupManager.validateFrom(contents.messages.inputStream())
        settingsBackupManager.validateFrom(contents.settings.inputStream())
        return Preview(count, file.lastModified(), contents.messages, contents.settings)
    }

    fun deletePendingRestore(id: UUID) { AtomicFile(pendingFile(id)).delete() }

    /** Remove only inputs belonging to work that WorkManager confirms is terminal. */
    fun pruneFinishedPendingRestores() {
        val work = WorkManager.getInstance(context)
        pruneFinishedPendingRestores { id ->
            try { work.getWorkInfoById(id).get()?.state?.isFinished == true } catch (_: Exception) { false }
        }
    }

    internal fun pruneFinishedPendingRestores(isFinished: (UUID) -> Boolean) {
        val directory = File(context.filesDir, "drive-restore-pending")
        directory.listFiles()?.forEach { file ->
            val match = Regex("^([0-9a-fA-F-]{36})\\.zip(?:\\.bak|\\.new)?$").matchEntire(file.name) ?: return@forEach
            val id = try { UUID.fromString(match.groupValues[1]) } catch (_: IllegalArgumentException) { return@forEach }
            // Unknown IDs may still be staged before enqueue; never guess by age.
            if (isFinished(id)) deletePendingRestore(id)
        }
    }

    /** Saves a private recovery package before restoring the database and applying settings. */
    suspend fun restore(
        preview: Preview,
        preserveRecovery: Boolean = false,
        afterImport: suspend (RestoreOutcome) -> Unit = {},
        workId: UUID? = null,
        restoreSmsProvider: Boolean = false,
        onProgress: suspend (SmsRestoreProgress) -> Unit = {},
        beforeImport: suspend () -> Unit = {},
    ): RestoreOutcome = uploadLock.withLock {
        // Revalidate right before mutation; the UI may have held the preview for a while.
        backupManager.validateFrom(preview.messages.inputStream())
        settingsBackupManager.validateFrom(preview.settings.inputStream())
        if (!preserveRecovery) {
            // Clean remnants from prior interrupted recovery staging under uploadLock.
            context.cacheDir.listFiles()?.forEach { candidate ->
                if (candidate.isDirectory && candidate.name.startsWith("drive-recovery-")) {
                    val valid = try { UUID.fromString(candidate.name.removePrefix("drive-recovery-")); true } catch (_: IllegalArgumentException) { false }
                    if (valid) candidate.deleteRecursively()
                }
            }
            val temporary = File(context.cacheDir, "drive-recovery-${UUID.randomUUID()}")
            if (!temporary.mkdir()) throw IOException("Could not create recovery staging directory")
            try {
                val oldMessages = File(temporary, "messages.json")
                val oldSettings = File(temporary, "settings.json")
                oldMessages.outputStream().buffered().use { backupManager.exportTo(it) }
                oldSettings.outputStream().buffered().use { settingsBackupManager.exportTo(it) }
                val file = AtomicFile(File(context.filesDir, "pre-drive-restore.zip"))
                val output = file.startWrite()
                try {
                    // Stream JSON temp files directly into the atomic recovery ZIP.
                    // Flush without closing `output`: AtomicFile.finishWrite/failWrite own closing it.
                    val buffered = output.buffered()
                    DriveBackupArchive.write(buffered, oldMessages, oldSettings)
                    buffered.flush()
                    file.finishWrite(output)
                } catch (e: Exception) {
                    file.failWrite(output)
                    throw IOException("Could not save recovery copy", e)
                }
            } finally {
                temporary.deleteRecursively()
            }
        }
        if (preserveRecovery && !hasRecovery()) throw IOException("Recovery copy unavailable")
        beforeImport()
        // These stores are separate: if the second step fails, the recovery file is retained.
        val messageResult =
            if (restoreSmsProvider && !preserveRecovery) {
                backupManager.importFromWithSmsProvider(
                    preview.messages.inputStream(),
                    workId ?: UUID.randomUUID(),
                    onProgress = onProgress,
                )
            } else {
                backupManager.importFrom(preview.messages.inputStream())
            }
        if (messageResult.needsReview) {
            // Keep the recovery guard armed and leave settings untouched;
            // callers must not report a partial provider restore as complete.
            return@withLock RestoreOutcome(messageResult, SettingsRestoreResult(applied = 0, skipped = 0))
        }
        try {
            val settingsResult = settingsBackupManager.importFrom(preview.settings.inputStream())
            val outcome = RestoreOutcome(messageResult, settingsResult)
            afterImport(outcome)
            outcome
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            throw IOException("Messages restored but settings failed; local recovery copy retained", e)
        }
    }

    class RecoveryRequiredException : IOException("Finish or recover the interrupted restore before backing up")

    companion object {
        private val uploadLock = Mutex()
        const val RESTORE_SAFETY_PREFS = "drive_restore_safety"
        const val KEY_RESTORE_UNFINISHED = "restore_unfinished"
    }

    suspend fun upload(
        token: String,
        now: Long = System.currentTimeMillis(),
        onStage: suspend (String) -> Unit = {},
        onProgress: suspend (processed: Int, total: Int) -> Unit = { _, _ -> },
        onUploadProgress: (uploadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): DriveBackupCoordinator.Outcome = uploadLock.withLock {
        if (context.getSharedPreferences(RESTORE_SAFETY_PREFS, Context.MODE_PRIVATE).getBoolean(KEY_RESTORE_UNFINISHED, false)) throw RecoveryRequiredException()
        onStage("preparing")
        // Uploads are serialized by uploadLock. Remove remnants from a prior
        // process death without touching restore inputs or recovery copies.
        context.cacheDir.listFiles()?.forEach { candidate ->
            if (candidate.isDirectory && candidate.name.startsWith("drive-upload-")) {
                val valid = try { UUID.fromString(candidate.name.removePrefix("drive-upload-")); true } catch (_: IllegalArgumentException) { false }
                if (valid) candidate.deleteRecursively()
            }
        }
        val temporary = File(context.cacheDir, "drive-upload-${UUID.randomUUID()}")
        if (!temporary.mkdir()) throw IOException("Could not create backup staging directory")
        try {
            val messages = File(temporary, "messages.json")
            val configuration = File(temporary, "settings.json")
            val archive = File(temporary, "backup.zip")
            val cutoff = OtpAutoDeleteWorker.cutoffFor(settings.otpAutoDeletePolicy.first(), now)
            messages.outputStream().buffered().use {
                backupManager.exportTo(
                    it,
                    otpCutoffMs = cutoff,
                    preferAndroidSmsSource = true,
                    onProgress = onProgress,
                )
            }
            configuration.outputStream().buffered().use { settingsBackupManager.exportTo(it) }
            archive.outputStream().buffered().use { DriveBackupArchive.write(it, messages, configuration) }
            // Verify the exact package before upload; never remove the old backup first.
            archive.inputStream().buffered().use { DriveBackupArchive.verify(it) }
            onStage("uploading")
            val store = DriveJsonStore(DriveHttpTransport(), token)
            DriveBackupCoordinator(store).publish(
                archive,
                { uploaded, total -> onUploadProgress(uploaded, total) },
                { kotlinx.coroutines.runBlocking { onStage("verifying") } },
            )
        } finally {
            temporary.deleteRecursively()
        }
    }
}
