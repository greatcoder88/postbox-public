package app.clearsms.ui.settings

import android.os.Bundle
import android.content.Intent
import android.accounts.AccountManager
import android.app.Activity
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material3.HorizontalDivider
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.IconButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.Icon
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.PhoneAndroid
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material.icons.outlined.DateRange
import androidx.compose.material.icons.outlined.Message
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.outlined.CloudUpload
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.SettingsBackupRestore
import androidx.compose.material.icons.outlined.AccountCircle
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import java.text.NumberFormat
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.core.view.WindowCompat
import androidx.core.app.NotificationManagerCompat
import android.app.NotificationManager
import android.os.Build
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.ExistingWorkPolicy
import androidx.work.workDataOf
import app.clearsms.R
import app.clearsms.data.backup.DriveHttpTransport
import app.clearsms.data.backup.drive.DriveAuthorization
import app.clearsms.data.backup.drive.DriveBackupService
import app.clearsms.data.prefs.SettingsRepository
import app.clearsms.domain.model.ThemeMode
import app.clearsms.ui.common.UiPrefs
import app.clearsms.ui.theme.ClearSmsTheme
import app.clearsms.work.DriveBackupWorker
import app.clearsms.work.DriveBackupNotifications
import app.clearsms.work.DriveRestoreWorker
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.common.api.ApiException
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date
import javax.inject.Inject

@Composable
private fun DriveSectionHeading(title: String, icon: ImageVector) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Surface(shape = CircleShape, color = MaterialTheme.colorScheme.secondaryContainer, modifier = Modifier.size(40.dp)) {
            Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSecondaryContainer, modifier = Modifier.padding(9.dp))
        }
        Text(title, style = MaterialTheme.typography.titleMedium)
    }
}

private data class RestoreUiOutcome(
    val messages: Int,
    val settings: Int,
    val skipped: Int,
    val defaulted: Int,
    val providerInserted: Int = 0,
    val smsDeferred: Int = 0,
    val unknownDirection: Int = 0,
    val needsReview: Boolean = false,
    val providerAssignedSim: Int = 0,
    val deferredDuplicate: Int = 0,
    val deferredDeleted: Int = 0,
    val deferredConflict: Int = 0,
    val roomOnly: Int = 0,
)

/** In-progress integrated Drive backup screen. */
@AndroidEntryPoint
class DriveBackupActivity : ComponentActivity() {
    @Inject lateinit var backup: DriveBackupService
    @Inject lateinit var settings: SettingsRepository
    @Inject lateinit var uiPrefs: UiPrefs
    private var connected by mutableStateOf(false)
    private var accountEmail by mutableStateOf("")
    private var busy by mutableStateOf(false)
    private var busyLabel by mutableStateOf("")
    private var backupRunning by mutableStateOf(false)
    private var backupStage by mutableStateOf("")
    private var automaticRunning by mutableStateOf(false)
    private var automaticStage by mutableStateOf("")
    private var notificationsDisabled by mutableStateOf(false)
    private var status by mutableStateOf("")
    private var schedule by mutableStateOf(0L)
    private var lastBackup by mutableStateOf(0L)
    private var preview by mutableStateOf<DriveBackupService.Preview?>(null)
    private var recoveryPreview by mutableStateOf(false)
    private var hasRecovery by mutableStateOf(false)
    private var restoreStatus by mutableStateOf("")
    private var restoreOutcome by mutableStateOf<RestoreUiOutcome?>(null)
    private var lastRestoreOutcome by mutableStateOf<RestoreUiOutcome?>(null)
    private var restoreCompletedAt by mutableStateOf(0L)
    private var completedFromRecovery by mutableStateOf(false)
    private var restoreBusy by mutableStateOf(false)
    private var restoreRunning by mutableStateOf(false)
    private var restoreStage by mutableStateOf("")
    private var restoreProgressCurrent by mutableStateOf(0)
    private var restoreProgressTotal by mutableStateOf(0)
    private var restoreProgressAdded by mutableStateOf(0)
    private var restoreProgressSkipped by mutableStateOf(0)
    private var backupProgressCurrent by mutableStateOf(0)
    private var backupProgressTotal by mutableStateOf(0)
    private var backupBytesCurrent by mutableStateOf(0L)
    private var backupBytesTotal by mutableStateOf(0L)
    private var backupUploading by mutableStateOf(false)
    private var automaticProgressCurrent by mutableStateOf(0)
    private var automaticProgressTotal by mutableStateOf(0)
    private var automaticBytesCurrent by mutableStateOf(0L)
    private var automaticBytesTotal by mutableStateOf(0L)
    private var restoreNeedsRecovery by mutableStateOf(false)
    private var restoreAuthPending by mutableStateOf(false)
    private var scheduleStatus by mutableStateOf("")
    private var scheduleAuthPending by mutableStateOf(false)
    private var accountFeedbackActive by mutableStateOf(false)
    private var accountFeedbackSwitch by mutableStateOf(false)
    private var accountFeedback by mutableStateOf("")
    private var accountFeedbackError by mutableStateOf(false)
    private var afterAuth: (() -> Unit)? = null
    private var afterAccountChoice: (() -> Unit)? = null
    private var preserveConnectionOnFailure = false
    private var requestedAccountEmail: String? = null
    private var pendingAction: String? = null
    private var pendingScheduleDays = 0L
    private var waitingFor: String? = null

    private val accountPicker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val next = afterAccountChoice
        afterAccountChoice = null
        waitingFor = null
        busy = false
        val email = result.data?.getStringExtra(AccountManager.KEY_ACCOUNT_NAME)
        if (result.resultCode == Activity.RESULT_OK && !email.isNullOrBlank() && next != null) {
            authorize(email, next)
        } else if (accountFeedbackActive) {
            accountFeedbackActive = false
            accountFeedback = getString(if (accountFeedbackSwitch && connected) R.string.drive_switch_cancelled else R.string.drive_check_cancelled)
            accountFeedbackSwitch = false
        } else if (restoreAuthPending) {
            restoreAuthPending = false
            restoreStatus = getString(R.string.drive_check_cancelled)
        } else if (scheduleAuthPending) {
            scheduleAuthPending = false
            scheduleStatus = getString(R.string.drive_check_cancelled)
        }
        if (result.resultCode != Activity.RESULT_OK || email.isNullOrBlank() || next == null) pendingAction = null
    }

    private val authorization = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        waitingFor = null
        try {
            val auth = DriveAuthorization.resultFromIntent(this, result.data)
            acceptAuthorization(auth)
        } catch (e: Exception) {
            fail(e, "consent")
        }
    }

    @OptIn(ExperimentalLayoutApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        lifecycleScope.launch(Dispatchers.IO) { backup.pruneFinishedPendingRestores() }
        val prefs = getSharedPreferences(DriveBackupWorker.PREFS, MODE_PRIVATE)
        connected = prefs.getBoolean("connected", false)
        accountEmail = prefs.getString("account_email", "") ?: ""
        schedule = prefs.getLong("schedule_days", 0L)
        lastBackup = prefs.getLong(DriveBackupWorker.KEY_LAST_SUCCESS, 0L)
        status = when (prefs.getString(DriveBackupWorker.KEY_LAST_ERROR, "")) {
            "sign_in" -> getString(R.string.drive_backup_signin_needed)
            "upload" -> getString(R.string.drive_backup_error_upload)
            "cleanup" -> getString(R.string.drive_backup_error_cleanup)
            "restore_recovery" -> getString(R.string.drive_restore_blocked_backup)
            else -> getString(R.string.drive_backup_ready)
        }
        restorePendingAuthorization(savedInstanceState)
        hasRecovery = backup.hasRecovery()
        val safetyPrefs = getSharedPreferences(DriveBackupService.RESTORE_SAFETY_PREFS, MODE_PRIVATE)
        restoreNeedsRecovery = safetyPrefs.getBoolean(DriveBackupService.KEY_RESTORE_UNFINISHED, false)
        if (restoreNeedsRecovery) {
            status = getString(R.string.drive_restore_blocked_backup)
            val savedReason = safetyPrefs.getString(DriveRestoreWorker.KEY_ERROR_REASON, null)
            val base = getString(R.string.drive_backup_partial)
            restoreStatus = if (!savedReason.isNullOrBlank()) "$base ($savedReason)" else base
        }
        WorkManager.getInstance(this).getWorkInfosForUniqueWorkLiveData(DriveBackupWorker.MANUAL_WORK_NAME)
            .observe(this) { infos ->
                val work = infos.lastOrNull() ?: return@observe
                backupRunning = work.state == WorkInfo.State.RUNNING || work.state == WorkInfo.State.ENQUEUED || work.state == WorkInfo.State.BLOCKED
                val rawStage = work.progress.getString(DriveBackupWorker.KEY_STAGE)
                backupUploading = work.state == WorkInfo.State.RUNNING && rawStage == "uploading"
                backupProgressCurrent = if (work.state == WorkInfo.State.RUNNING && rawStage == "preparing") work.progress.getInt(DriveBackupWorker.KEY_PROGRESS_CURRENT, 0) else 0
                backupProgressTotal = if (work.state == WorkInfo.State.RUNNING && rawStage == "preparing") work.progress.getInt(DriveBackupWorker.KEY_PROGRESS_TOTAL, 0) else 0
                backupBytesCurrent = if (backupUploading) work.progress.getLong(DriveBackupWorker.KEY_BYTES_CURRENT, 0L) else 0L
                backupBytesTotal = if (backupUploading) work.progress.getLong(DriveBackupWorker.KEY_BYTES_TOTAL, 0L) else 0L
                backupStage = when {
                    work.state == WorkInfo.State.ENQUEUED || work.state == WorkInfo.State.BLOCKED -> getString(R.string.drive_stage_waiting)
                    work.state == WorkInfo.State.RUNNING -> when (rawStage) {
                        "connecting" -> getString(R.string.drive_stage_connecting)
                        "preparing" -> getString(R.string.drive_progress_backup_preparing)
                        "uploading" -> getString(R.string.drive_progress_backup_uploading)
                        "verifying" -> getString(R.string.drive_stage_verifying)
                        else -> getString(R.string.drive_stage_starting)
                    }
                    else -> ""
                }
                if (work.state == WorkInfo.State.SUCCEEDED || work.state == WorkInfo.State.FAILED) {
                    lastBackup = prefs.getLong(DriveBackupWorker.KEY_LAST_SUCCESS, 0L)
                    connected = prefs.getBoolean("connected", false)
                    status = if (restoreNeedsRecovery) getString(R.string.drive_restore_blocked_backup) else when (prefs.getString(DriveBackupWorker.KEY_LAST_ERROR, "")) {
                        "sign_in" -> getString(R.string.drive_backup_signin_needed)
                        "cleanup" -> getString(R.string.drive_backup_cleanup_warning)
                        "upload" -> getString(R.string.drive_manual_backup_failed)
                        "restore_recovery" -> getString(R.string.drive_restore_blocked_backup)
                        else -> if (work.state == WorkInfo.State.SUCCEEDED) getString(R.string.drive_backup_saved) else getString(R.string.drive_backup_failed)
                    }
                }
            }
        WorkManager.getInstance(this).getWorkInfosForUniqueWorkLiveData(DriveBackupWorker.WORK_NAME)
            .observe(this) { infos ->
                val work = infos.lastOrNull()
                automaticRunning = work?.state == WorkInfo.State.RUNNING
                if (automaticRunning) {
                    val rawAutoStage = work?.progress?.getString(DriveBackupWorker.KEY_STAGE)
                    automaticProgressCurrent = if (rawAutoStage == "preparing") work?.progress?.getInt(DriveBackupWorker.KEY_PROGRESS_CURRENT, 0) ?: 0 else 0
                    automaticProgressTotal = if (rawAutoStage == "preparing") work?.progress?.getInt(DriveBackupWorker.KEY_PROGRESS_TOTAL, 0) ?: 0 else 0
                    automaticBytesCurrent = if (rawAutoStage == "uploading") work?.progress?.getLong(DriveBackupWorker.KEY_BYTES_CURRENT, 0L) ?: 0L else 0L
                    automaticBytesTotal = if (rawAutoStage == "uploading") work?.progress?.getLong(DriveBackupWorker.KEY_BYTES_TOTAL, 0L) ?: 0L else 0L
                    automaticStage = when (rawAutoStage) {
                        "connecting" -> getString(R.string.drive_stage_connecting)
                        "preparing" -> getString(R.string.drive_progress_backup_preparing)
                        "uploading" -> getString(R.string.drive_progress_backup_uploading)
                        "verifying" -> getString(R.string.drive_stage_verifying)
                        else -> getString(R.string.drive_stage_starting)
                    }
                } else if (!backupRunning) {
                    automaticProgressCurrent = 0
                    automaticProgressTotal = 0
                    automaticBytesCurrent = 0L
                    automaticBytesTotal = 0L
                    lastBackup = prefs.getLong(DriveBackupWorker.KEY_LAST_SUCCESS, 0L)
                    connected = prefs.getBoolean("connected", false)
                    status = if (restoreNeedsRecovery) getString(R.string.drive_restore_blocked_backup) else when (prefs.getString(DriveBackupWorker.KEY_LAST_ERROR, "")) {
                        "sign_in" -> getString(R.string.drive_backup_signin_needed)
                        "upload" -> getString(R.string.drive_backup_error_upload)
                        "cleanup" -> getString(R.string.drive_backup_cleanup_warning)
                        "restore_recovery" -> getString(R.string.drive_restore_blocked_backup)
                        else -> if (lastBackup > 0) getString(R.string.drive_backup_saved) else getString(R.string.drive_backup_ready)
                    }
                }
            }
        WorkManager.getInstance(this).getWorkInfosForUniqueWorkLiveData(DriveRestoreWorker.WORK_NAME)
            .observe(this) { infos ->
                val pendingId = prefs.getString("last_started_restore_id", null)
                val matching = infos.firstOrNull { it.id.toString() == pendingId }
                val active = infos.firstOrNull { !it.state.isFinished }
                if (pendingId != null && matching == null && active == null) {
                    if (!busy) {
                        restoreRunning = false
                        val saved = getSharedPreferences(DriveBackupService.RESTORE_SAFETY_PREFS, MODE_PRIVATE)
                        if (!restoreNeedsRecovery && saved.getString("completed_id", null) == pendingId) {
                            val result = RestoreUiOutcome(
                                messages = saved.getInt(DriveRestoreWorker.KEY_MESSAGES, 0),
                                settings = saved.getInt(DriveRestoreWorker.KEY_SETTINGS, 0),
                                skipped = saved.getInt(DriveRestoreWorker.KEY_SKIPPED, 0),
                                defaulted = saved.getInt(DriveRestoreWorker.KEY_DEFAULTED, 0),
                                providerInserted = saved.getInt(DriveRestoreWorker.KEY_PROVIDER_INSERTED, 0),
                                smsDeferred = saved.getInt(DriveRestoreWorker.KEY_SMS_DEFERRED, 0),
                                unknownDirection = saved.getInt(DriveRestoreWorker.KEY_UNKNOWN_DIRECTION, 0),
                                needsReview = saved.getBoolean(DriveRestoreWorker.KEY_NEEDS_REVIEW, false),
                                providerAssignedSim = saved.getInt(DriveRestoreWorker.KEY_PROVIDER_ASSIGNED_SIM, 0),
                                deferredDuplicate = saved.getInt(DriveRestoreWorker.KEY_DEFERRED_DUPLICATE, 0),
                                deferredDeleted = saved.getInt(DriveRestoreWorker.KEY_DEFERRED_DELETED, 0),
                                deferredConflict = saved.getInt(DriveRestoreWorker.KEY_DEFERRED_CONFLICT, 0),
                                roomOnly = saved.getInt(DriveRestoreWorker.KEY_ROOM_ONLY, 0),
                            )
                            lastRestoreOutcome = result
                            restoreCompletedAt = saved.getLong(DriveRestoreWorker.KEY_COMPLETED_AT, 0L)
                            completedFromRecovery = saved.getBoolean(DriveRestoreWorker.KEY_COMPLETED_FROM_RECOVERY, false)
                            val baseSummary =
                                if (result.providerInserted > 0 || result.smsDeferred > 0 || result.providerAssignedSim > 0) {
                                    getString(
                                        R.string.drive_restore_summary_provider,
                                        result.messages,
                                        result.providerInserted,
                                        result.smsDeferred,
                                        result.unknownDirection,
                                        result.settings,
                                    )
                                } else {
                                    getString(R.string.drive_restore_summary, result.messages, result.settings)
                                }
                            restoreStatus =
                                if (result.providerAssignedSim > 0) {
                                    "$baseSummary ${getString(R.string.drive_restore_provider_sim_note, result.providerAssignedSim)}"
                                } else {
                                    baseSummary
                                }
                        } else {
                            val savedReason = saved.getString(DriveRestoreWorker.KEY_ERROR_REASON, null)
                            val base = getString(if (restoreNeedsRecovery) R.string.drive_backup_partial else R.string.drive_restore_not_started)
                            restoreStatus = if (restoreNeedsRecovery && !savedReason.isNullOrBlank()) "$base ($savedReason)" else base
                        }
                    }
                    return@observe
                }
                val work = matching ?: active ?: infos.lastOrNull() ?: return@observe
                restoreRunning = work.state == WorkInfo.State.RUNNING || work.state == WorkInfo.State.ENQUEUED || work.state == WorkInfo.State.BLOCKED
                if (restoreRunning) {
                    val current = work.progress.getInt(DriveRestoreWorker.KEY_PROGRESS_CURRENT, 0)
                    val total = work.progress.getInt(DriveRestoreWorker.KEY_PROGRESS_TOTAL, 0)
                    val added = work.progress.getInt(DriveRestoreWorker.KEY_PROVIDER_INSERTED, 0)
                    val deferred = work.progress.getInt(DriveRestoreWorker.KEY_SMS_DEFERRED, 0)
                    restoreProgressCurrent = current
                    restoreProgressTotal = total
                    restoreProgressAdded = added
                    restoreProgressSkipped = deferred
                    restoreStage =
                        when {
                            work.state == WorkInfo.State.RUNNING ->
                                getString(R.string.drive_stage_restoring_background)
                            else ->
                                getString(R.string.drive_restore_waiting)
                        }
                    restoreStatus = restoreStage
                } else if (work.state == WorkInfo.State.SUCCEEDED || work.state == WorkInfo.State.FAILED || work.state == WorkInfo.State.CANCELLED) {
                    restoreProgressCurrent = 0
                    restoreProgressTotal = 0
                    restoreProgressAdded = 0
                    restoreProgressSkipped = 0
                    hasRecovery = backup.hasRecovery()
                    restoreNeedsRecovery = getSharedPreferences(DriveBackupService.RESTORE_SAFETY_PREFS, MODE_PRIVATE).getBoolean(DriveBackupService.KEY_RESTORE_UNFINISHED, false)
                    val output = work.outputData
                    if (work.state == WorkInfo.State.SUCCEEDED) {
                        if (status == getString(R.string.drive_restore_blocked_backup)) status = getString(if (lastBackup > 0) R.string.drive_backup_saved else R.string.drive_backup_ready)
                        val result = RestoreUiOutcome(
                            messages = output.getInt(DriveRestoreWorker.KEY_MESSAGES, 0),
                            settings = output.getInt(DriveRestoreWorker.KEY_SETTINGS, 0),
                            skipped = output.getInt(DriveRestoreWorker.KEY_SKIPPED, 0),
                            defaulted = output.getInt(DriveRestoreWorker.KEY_DEFAULTED, 0),
                            providerInserted = output.getInt(DriveRestoreWorker.KEY_PROVIDER_INSERTED, 0),
                            smsDeferred = output.getInt(DriveRestoreWorker.KEY_SMS_DEFERRED, 0),
                            unknownDirection = output.getInt(DriveRestoreWorker.KEY_UNKNOWN_DIRECTION, 0),
                            needsReview = output.getBoolean(DriveRestoreWorker.KEY_NEEDS_REVIEW, false),
                            providerAssignedSim = output.getInt(DriveRestoreWorker.KEY_PROVIDER_ASSIGNED_SIM, 0),
                            deferredDuplicate = output.getInt(DriveRestoreWorker.KEY_DEFERRED_DUPLICATE, 0),
                            deferredDeleted = output.getInt(DriveRestoreWorker.KEY_DEFERRED_DELETED, 0),
                            deferredConflict = output.getInt(DriveRestoreWorker.KEY_DEFERRED_CONFLICT, 0),
                            roomOnly = output.getInt(DriveRestoreWorker.KEY_ROOM_ONLY, 0),
                        )
                        lastRestoreOutcome = result
                        val restorePrefs = getSharedPreferences(DriveBackupService.RESTORE_SAFETY_PREFS, MODE_PRIVATE)
                        restoreCompletedAt = if (restorePrefs.getString("completed_id", null) == work.id.toString()) restorePrefs.getLong(DriveRestoreWorker.KEY_COMPLETED_AT, 0L) else 0L
                        completedFromRecovery = restorePrefs.getBoolean(DriveRestoreWorker.KEY_COMPLETED_FROM_RECOVERY, false)
                        val baseSummary =
                            if (result.providerInserted > 0 || result.smsDeferred > 0 || result.providerAssignedSim > 0) {
                                getString(
                                    R.string.drive_restore_summary_provider,
                                    result.messages,
                                    result.providerInserted,
                                    result.smsDeferred,
                                    result.unknownDirection,
                                    result.settings,
                                )
                            } else {
                                getString(R.string.drive_restore_summary, result.messages, result.settings)
                            }
                        restoreStatus =
                            if (result.providerAssignedSim > 0) {
                                "$baseSummary ${getString(R.string.drive_restore_provider_sim_note, result.providerAssignedSim)}"
                            } else {
                                baseSummary
                            }
                        if (prefs.getString("last_seen_restore_id", null) != work.id.toString()) restoreOutcome = result
                    } else {
                        lastRestoreOutcome = null
                        val needsReview = output.getBoolean(DriveRestoreWorker.KEY_NEEDS_REVIEW, false)
                        val unresolved = output.getBoolean(DriveRestoreWorker.KEY_RECOVERY_REQUIRED, false) || restoreNeedsRecovery
                        val errorReason = output.getString(DriveRestoreWorker.KEY_ERROR_REASON)
                            ?: getSharedPreferences(DriveBackupService.RESTORE_SAFETY_PREFS, MODE_PRIVATE)
                                .getString(DriveRestoreWorker.KEY_ERROR_REASON, null)
                        restoreStatus =
                            when {
                                needsReview -> getString(
                                    R.string.drive_restore_needs_review,
                                    output.getInt(DriveRestoreWorker.KEY_MESSAGES, 0),
                                    output.getInt(DriveRestoreWorker.KEY_PROVIDER_INSERTED, 0),
                                    output.getInt(DriveRestoreWorker.KEY_SMS_DEFERRED, 0),
                                )
                                unresolved && !errorReason.isNullOrBlank() ->
                                    "${getString(R.string.drive_backup_partial)} ($errorReason)"
                                unresolved -> getString(R.string.drive_backup_partial)
                                !errorReason.isNullOrBlank() ->
                                    "${getString(R.string.drive_restore_not_started)} ($errorReason)"
                                else -> getString(R.string.drive_restore_not_started)
                            }
                        if (unresolved) status = getString(R.string.drive_restore_blocked_backup)
                    }
                    prefs.edit().putString("last_seen_restore_id", work.id.toString()).apply()
                    lifecycleScope.launch(Dispatchers.IO) { backup.deletePendingRestore(work.id) }
                }
            }
        setContent {
            val themeMode by settings.theme.collectAsStateWithLifecycle(initialValue = ThemeMode.SYSTEM)
            val dynamicColor by uiPrefs.dynamicColor.collectAsStateWithLifecycle(initialValue = true)
            var page by rememberSaveable { mutableStateOf("overview") }
            var draftSchedule by rememberSaveable { mutableStateOf(schedule) }
            val goBack = {
                when {
                    page == "overview" -> finish()
                    page == "restore" && preview != null -> preview = null
                    page == "restore" && restoreOutcome != null -> restoreOutcome = null
                    else -> page = "overview"
                }
            }
            BackHandler { goBack() }
            ClearSmsTheme(themeMode = themeMode, dynamicColor = dynamicColor) {
                val lightBars = MaterialTheme.colorScheme.background.luminance() > 0.5f
                SideEffect {
                    WindowCompat.getInsetsController(window, window.decorView).apply {
                        isAppearanceLightStatusBars = lightBars
                        isAppearanceLightNavigationBars = lightBars
                    }
                }
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    key(page) {
                        BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding()) {
                        Column(
                            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).defaultMinSize(minHeight = maxHeight).padding(horizontal = 20.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            val title = when {
                                page == "account" -> R.string.drive_account_page_title
                                page == "schedule" -> R.string.drive_backup_schedule
                                page == "restore" && (restoreRunning || restoreBusy || (restoreAuthPending && busy)) -> R.string.drive_mock_restoring_title
                                page == "restore" && restoreOutcome != null -> R.string.drive_restore_result_title
                                page == "restore" && preview != null -> if (recoveryPreview) R.string.drive_ux_review_recovery else R.string.drive_ux_review_drive
                                page == "restore" -> R.string.drive_ux_review_drive
                                else -> R.string.drive_backup_title
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                IconButton(onClick = goBack) {
                                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.drive_mock_back))
                                }
                                Text(stringResource(title), style = MaterialTheme.typography.headlineSmall)
                            }
                            if (page == "overview") {
                                ElevatedCard(
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(24.dp),
                                    colors = CardDefaults.elevatedCardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                                ) {
                                Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                                        Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
                                            Surface(
                                                shape = RoundedCornerShape(14.dp),
                                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                                modifier = Modifier.size(48.dp),
                                            ) {
                                                Box(contentAlignment = Alignment.Center) {
                                                    Image(painterResource(R.drawable.ic_google_drive_official), contentDescription = null, modifier = Modifier.size(28.dp))
                                                }
                                            }
                                            Column(Modifier.weight(1f)) {
                                                Text(stringResource(if (lastBackup > 0) R.string.drive_mock_last_backup else R.string.drive_overview), style = MaterialTheme.typography.titleMedium)
                                                if (lastBackup > 0) {
                                                    val kind = getSharedPreferences(DriveBackupWorker.PREFS, MODE_PRIVATE).getString(DriveBackupWorker.KEY_LAST_KIND, null)
                                                    val whenText = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(lastBackup))
                                                    val origin = when (kind) { "manual" -> stringResource(R.string.drive_mock_manual_backup); "automatic" -> stringResource(R.string.drive_mock_automatic_backup); else -> "" }
                                                    Text(if (origin.isNotBlank()) "$whenText · $origin" else whenText, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                                } else Text(stringResource(R.string.drive_never_backed_up), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                            }
                                        }
                                        if (!connected) Text(stringResource(R.string.drive_connect_first), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        val isBackupActive = backupRunning || automaticRunning || (busy && !restoreBusy && !restoreAuthPending && !scheduleAuthPending && !accountFeedbackActive)
                                        val backupMessage = if (backupRunning) backupStage else if (automaticRunning) automaticStage else if (isBackupActive) busyLabel else if (!connected && status == getString(R.string.drive_backup_ready)) "" else status
                                        if (isBackupActive) {
                                            val curBytes = if (backupRunning) backupBytesCurrent else if (automaticRunning) automaticBytesCurrent else 0L
                                            val totBytes = if (backupRunning) backupBytesTotal else if (automaticRunning) automaticBytesTotal else 0L
                                            val uploadingBytes = totBytes > 0L
                                            val uploadComplete = uploadingBytes && curBytes >= totBytes
                                            val cur = if (uploadingBytes) ((curBytes * 100L) / totBytes).toInt().coerceIn(0, 100) else if (backupRunning) backupProgressCurrent else if (automaticRunning) automaticProgressCurrent else 0
                                            val tot = if (uploadingBytes) 100 else if (backupRunning) backupProgressTotal else if (automaticRunning) automaticProgressTotal else 0
                                            val numberFormat = NumberFormat.getIntegerInstance()
                                            val detailLine = when {
                                                uploadComplete -> stringResource(
                                                    R.string.drive_progress_bytes_uploaded,
                                                    android.text.format.Formatter.formatShortFileSize(this@DriveBackupActivity, curBytes),
                                                    android.text.format.Formatter.formatShortFileSize(this@DriveBackupActivity, totBytes),
                                                )
                                                uploadingBytes -> stringResource(
                                                    R.string.drive_progress_bytes_count,
                                                    android.text.format.Formatter.formatShortFileSize(this@DriveBackupActivity, curBytes),
                                                    android.text.format.Formatter.formatShortFileSize(this@DriveBackupActivity, totBytes),
                                                )
                                                tot > 0 -> stringResource(R.string.drive_progress_messages_count, numberFormat.format(cur), numberFormat.format(tot))
                                                else -> null
                                            }
                                            DriveProgressCard(
                                                title = if (uploadComplete) stringResource(R.string.drive_stage_upload_waiting) else backupMessage.ifBlank { stringResource(R.string.drive_stage_starting) },
                                                current = cur,
                                                total = tot,
                                                primaryDetail = detailLine,
                                                secondaryDetail = null,
                                                footnote = if (backupRunning || automaticRunning) stringResource(R.string.drive_progress_leave_note) else null,
                                            )
                                        } else if (backupMessage.isNotBlank() && backupMessage != getString(R.string.drive_backup_ready) && backupMessage != getString(R.string.drive_backup_saved)) {
                                            Text(backupMessage, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodyMedium)
                                        }
                                        Button(
                                            onClick = {
                                                val shouldUpload = connected
                                                pendingAction = if (shouldUpload) "upload" else "connect"
                                                authorize { if (shouldUpload) upload() }
                                            },
                                            enabled = !busy && !backupRunning && !automaticRunning && !restoreRunning && !restoreNeedsRecovery,
                                            shape = RoundedCornerShape(16.dp),
                                            modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = 48.dp),
                                        ) {
                                            if (connected) {
                                                Icon(Icons.Outlined.CloudUpload, contentDescription = null)
                                                Spacer(Modifier.width(10.dp))
                                            }
                                            Text(stringResource(if (connected) R.string.drive_backup_now else R.string.drive_backup_connect))
                                        }
                                }
                                }
                                Spacer(Modifier.height(4.dp))
                                ElevatedCard(
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(20.dp),
                                    colors = CardDefaults.elevatedCardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                                ) {
                                    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                                        val canChange = !busy && !backupRunning && !automaticRunning && !restoreRunning
                                        val scheduleLabel = stringResource(when (schedule) { 1L -> R.string.drive_backup_daily; 7L -> R.string.drive_backup_weekly; else -> R.string.drive_backup_manual })
                                        DriveOverviewRow(Icons.Outlined.Schedule, stringResource(R.string.drive_b_schedule), scheduleLabel, canChange) {
                                            draftSchedule = schedule; scheduleStatus = ""; page = "schedule"
                                        }
                                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant, modifier = Modifier.padding(horizontal = 16.dp))
                                        val restoreDescription = when {
                                            restoreRunning -> stringResource(R.string.drive_ux_restore_running)
                                            restoreBusy || restoreAuthPending -> busyLabel
                                            restoreNeedsRecovery -> stringResource(R.string.drive_ux_restore_attention)
                                            lastRestoreOutcome != null && restoreCompletedAt > 0 -> stringResource(R.string.drive_ux_last_restored, DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(restoreCompletedAt)))
                                            restoreStatus.isNotBlank() -> restoreStatus
                                            else -> stringResource(R.string.drive_b_find_backup)
                                        }
                                        DriveOverviewRow(Icons.Outlined.SettingsBackupRestore, stringResource(R.string.drive_b_restore), restoreDescription, true) {
                                            preview = null
                                            restoreOutcome = null
                                            page = "restore"
                                        }
                                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant, modifier = Modifier.padding(horizontal = 16.dp))
                                        DriveOverviewRow(Icons.Outlined.Security, stringResource(R.string.drive_b_recovery), stringResource(if (hasRecovery) R.string.drive_b_recovery_ready else R.string.drive_b_recovery_none), hasRecovery && canChange) {
                                            page = "restore"; preview = null; restoreOutcome = null; loadRecovery()
                                        }
                                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant, modifier = Modifier.padding(horizontal = 16.dp))
                                        DriveOverviewRow(Icons.Outlined.AccountCircle, stringResource(R.string.drive_b_account), if (accountEmail.isNotBlank()) accountEmail else stringResource(R.string.drive_connect_first), true) { page = "account" }
                                    }
                                }
                            }
                            if (page == "schedule") {
                                Text(stringResource(R.string.drive_b_schedule_intro), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                ElevatedCard(
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(20.dp),
                                    colors = CardDefaults.elevatedCardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                                ) {
                                    Column(Modifier.fillMaxWidth().padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        listOf(0L to R.string.drive_backup_manual, 1L to R.string.drive_backup_daily, 7L to R.string.drive_backup_weekly).forEach { (days, label) ->
                                            val isSelected = draftSchedule == days
                                            Surface(
                                                modifier =
                                                    Modifier
                                                        .fillMaxWidth()
                                                        .defaultMinSize(minHeight = 56.dp)
                                                        .clip(RoundedCornerShape(14.dp))
                                                        .selectable(selected = isSelected, enabled = !busy, role = Role.RadioButton, onClick = { draftSchedule = days }),
                                                shape = RoundedCornerShape(14.dp),
                                                color = if (isSelected) MaterialTheme.colorScheme.primary.copy(alpha = 0.14f) else Color.Transparent,
                                                border = if (isSelected) androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.primary) else null,
                                            ) {
                                                Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                                                    RadioButton(selected = isSelected, onClick = null, enabled = !busy)
                                                    Spacer(Modifier.width(12.dp))
                                                    Text(stringResource(label), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
                                                }
                                            }
                                        }
                                    }
                                }
                                Text(stringResource(R.string.drive_schedule_explanation), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                if (scheduleAuthPending && busy) { Text(busyLabel); LinearProgressIndicator(modifier = Modifier.fillMaxWidth()) }
                                else if (scheduleStatus.isNotBlank()) Text(scheduleStatus, color = MaterialTheme.colorScheme.error)
                                Spacer(Modifier.height(12.dp))
                                Button(
                                    onClick = {
                                        if (draftSchedule == schedule) page = "overview"
                                        else if (draftSchedule == 0L) { updateSchedule(0L); page = "overview" }
                                        else startSchedule(draftSchedule) { page = "overview" }
                                    },
                                    enabled = !busy && !backupRunning && !automaticRunning && !restoreRunning,
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = 48.dp),
                                ) { Text(stringResource(R.string.drive_b_save)) }
                                TextButton(onClick = { page = "overview" }, enabled = !busy, modifier = Modifier.align(Alignment.CenterHorizontally)) { Text(stringResource(R.string.drive_backup_cancel)) }
                            }
                            if (page == "restore") {
                                val item = preview
                                val outcome = restoreOutcome
                                when {
                                    restoreRunning || restoreBusy || (restoreAuthPending && busy) -> {
                                        Spacer(Modifier.height(32.dp))
                                        Icon(Icons.Outlined.CloudDownload, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(48.dp).align(Alignment.CenterHorizontally))
                                        Spacer(Modifier.height(4.dp))
                                        val numberFormat = NumberFormat.getIntegerInstance()
                                        val isDeterminate = restoreRunning && !restoreBusy && restoreProgressTotal > 0
                                        DriveProgressCard(
                                            title = if (restoreRunning && !restoreBusy) restoreStage else busyLabel,
                                            current = if (isDeterminate) restoreProgressCurrent else 0,
                                            total = if (isDeterminate) restoreProgressTotal else 0,
                                            primaryDetail = if (isDeterminate) stringResource(R.string.drive_progress_messages_count, numberFormat.format(restoreProgressCurrent), numberFormat.format(restoreProgressTotal)) else null,
                                            secondaryDetail = if (isDeterminate) stringResource(R.string.drive_progress_restore_detail, numberFormat.format(restoreProgressAdded), numberFormat.format(restoreProgressSkipped)) else null,
                                            footnote = if (restoreRunning && !restoreBusy) stringResource(R.string.drive_restore_can_leave) else null,
                                        )
                                    }
                                    item != null -> {
                                        Row(Modifier.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                                            if (recoveryPreview) Icon(Icons.Outlined.PhoneAndroid, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(32.dp)) else Image(painterResource(R.drawable.ic_google_drive_official), contentDescription = null, modifier = Modifier.size(32.dp))
                                            Text(stringResource(if (recoveryPreview) R.string.drive_mock_recovery_found else R.string.drive_mock_backup_found), style = MaterialTheme.typography.titleMedium)
                                        }
                                        ElevatedCard(
                                            modifier = Modifier.fillMaxWidth(),
                                            shape = RoundedCornerShape(24.dp),
                                            colors = CardDefaults.elevatedCardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
                                        ) {
                                            Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                                                    Icon(Icons.Outlined.DateRange, contentDescription = null)
                                                    Text(DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(item.createdAtMs)), style = MaterialTheme.typography.bodyLarge)
                                                }
                                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                                                    Icon(Icons.Outlined.Message, contentDescription = null)
                                                    Text(pluralStringResource(R.plurals.drive_ux_message_count, item.messageCount, item.messageCount), style = MaterialTheme.typography.bodyLarge)
                                                }
                                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                                                    Icon(Icons.Outlined.Settings, contentDescription = null)
                                                    Text(stringResource(R.string.drive_mock_messages_settings), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                                }
                                            }
                                        }
                                        val darkWarning = MaterialTheme.colorScheme.background.luminance() < 0.5f
                                        val warningBackground = if (darkWarning) Color(0xFF3B3024) else Color(0xFFFFF0DB)
                                        val warningForeground = if (darkWarning) Color(0xFFFFE0B7) else Color(0xFF5A3900)
                                        Surface(shape = MaterialTheme.shapes.medium, color = warningBackground, modifier = Modifier.fillMaxWidth()) {
                                            Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                                Icon(Icons.Outlined.Warning, contentDescription = null, tint = warningForeground)
                                                Text(stringResource(if (recoveryPreview) R.string.drive_ux_recovery_warning else R.string.drive_ux_drive_warning), color = warningForeground, style = MaterialTheme.typography.bodyMedium)
                                            }
                                        }
                                        Text(stringResource(if (recoveryPreview) R.string.drive_review_recovery_note else R.string.drive_review_drive_note), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        Spacer(Modifier.weight(1f))
                                        Button(onClick = { preview = null; restoreOutcome = null; restore(item, recoveryPreview) }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(if (recoveryPreview) R.string.drive_b_restore_copy else R.string.drive_mock_restore_button)) }
                                        TextButton(onClick = { preview = null }, modifier = Modifier.align(Alignment.CenterHorizontally)) { Text(stringResource(R.string.drive_backup_cancel)) }
                                    }
                                    outcome != null -> {
                                        Spacer(Modifier.height(28.dp))
                                        Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primary, modifier = Modifier.size(56.dp).align(Alignment.CenterHorizontally)) { Icon(Icons.Filled.Check, contentDescription = null, tint = MaterialTheme.colorScheme.onPrimary, modifier = Modifier.padding(14.dp)) }
                                        Text(pluralStringResource(R.plurals.drive_ux_restored_count, outcome.messages, outcome.messages), style = MaterialTheme.typography.titleLarge, modifier = Modifier.align(Alignment.CenterHorizontally))
                                        Text(pluralStringResource(R.plurals.drive_ux_settings_applied_count, outcome.settings, outcome.settings), style = MaterialTheme.typography.bodyLarge)
                                        if (outcome.providerInserted > 0) {
                                            Text(stringResource(R.string.drive_restore_added_to_store, outcome.providerInserted), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                        if (outcome.roomOnly > 0) {
                                            Text(stringResource(R.string.drive_restore_room_only_note, outcome.roomOnly), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                        if (outcome.providerAssignedSim > 0) {
                                            Text(stringResource(R.string.drive_restore_provider_sim_note, outcome.providerAssignedSim), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                        if (outcome.smsDeferred > 0) {
                                            val darkWarn = MaterialTheme.colorScheme.background.luminance() < 0.5f
                                            val warnBg = if (darkWarn) Color(0xFF3B3024) else Color(0xFFFFF0DB)
                                            val warnFg = if (darkWarn) Color(0xFFFFE0B7) else Color(0xFF5A3900)
                                            val reasons = deferredReasonsText(outcome)
                                            Surface(shape = MaterialTheme.shapes.medium, color = warnBg, modifier = Modifier.fillMaxWidth()) {
                                                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                                                        Icon(Icons.Outlined.Warning, contentDescription = null, tint = warnFg)
                                                        Text(stringResource(R.string.drive_restore_deferred_title, outcome.smsDeferred), color = warnFg, style = MaterialTheme.typography.titleSmall)
                                                    }
                                                    if (reasons.isNotBlank()) {
                                                        Text(reasons, color = warnFg, style = MaterialTheme.typography.bodyMedium)
                                                    }
                                                    Text(stringResource(R.string.drive_restore_deferred_note), color = warnFg, style = MaterialTheme.typography.bodySmall)
                                                }
                                            }
                                        }
                                        Text(stringResource(R.string.drive_ux_saved_inside), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        if (outcome.skipped > 0 || outcome.defaulted > 0) Text(stringResource(R.string.drive_ux_restore_issues, outcome.skipped, outcome.defaulted), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                                        Button(
                                            onClick = { restoreOutcome = null; page = "overview" },
                                            shape = RoundedCornerShape(16.dp),
                                            modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = 48.dp),
                                        ) { Text(stringResource(R.string.drive_mock_done)) }
                                    }
                                    else -> {
                                        ElevatedCard(
                                            modifier = Modifier.fillMaxWidth(),
                                            shape = RoundedCornerShape(24.dp),
                                            colors = CardDefaults.elevatedCardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                                        ) {
                                            Column(
                                                modifier = Modifier.fillMaxWidth().padding(24.dp),
                                                horizontalAlignment = Alignment.CenterHorizontally,
                                                verticalArrangement = Arrangement.spacedBy(16.dp),
                                            ) {
                                                Surface(
                                                    shape = RoundedCornerShape(20.dp),
                                                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                                    modifier = Modifier.size(64.dp),
                                                ) {
                                                    Box(contentAlignment = Alignment.Center) {
                                                        Image(painterResource(R.drawable.ic_google_drive_official), contentDescription = null, modifier = Modifier.size(36.dp))
                                                    }
                                                }
                                                Text(
                                                    stringResource(R.string.drive_ux_review_intro),
                                                    style = MaterialTheme.typography.bodyLarge,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                                )
                                                Button(
                                                    onClick = { startRestorePreview() },
                                                    enabled = !busy && !backupRunning && !automaticRunning && !restoreRunning && !restoreNeedsRecovery,
                                                    shape = RoundedCornerShape(16.dp),
                                                    modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = 48.dp),
                                                ) {
                                                    Icon(Icons.Outlined.CloudDownload, contentDescription = null, modifier = Modifier.size(20.dp))
                                                    Spacer(Modifier.width(8.dp))
                                                    Text(stringResource(R.string.drive_ux_find_backup), style = MaterialTheme.typography.titleSmall)
                                                }
                                            }
                                        }
                                        if (restoreNeedsRecovery) {
                                            Text(
                                                restoreStatus.ifBlank { stringResource(R.string.drive_backup_partial) },
                                                color = MaterialTheme.colorScheme.error,
                                                style = MaterialTheme.typography.bodyMedium,
                                            )
                                        }
                                        else if (restoreStatus.isNotBlank() && lastRestoreOutcome == null) Text(restoreStatus, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                                        val previous = lastRestoreOutcome
                                        if (previous != null && !restoreNeedsRecovery) {
                                            HorizontalDivider(modifier = Modifier.padding(top = 8.dp))
                                            val completedLabel = if (restoreCompletedAt > 0) stringResource(R.string.drive_ux_completed_at, DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(restoreCompletedAt))) else stringResource(R.string.drive_ux_restore_completed)
                                            Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 10.dp), horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.Top) {
                                                Icon(Icons.Outlined.CheckCircle, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                                    Text(stringResource(R.string.drive_ux_previous_restore), style = MaterialTheme.typography.titleMedium)
                                                    Text(completedLabel, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                                    Text(pluralStringResource(R.plurals.drive_ux_restored_count, previous.messages, previous.messages), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                                    Text(pluralStringResource(R.plurals.drive_ux_settings_applied_count, previous.settings, previous.settings), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                                    if (previous.providerInserted > 0) {
                                                        Text(stringResource(R.string.drive_restore_added_to_store, previous.providerInserted), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                                    }
                                                    if (previous.roomOnly > 0) {
                                                        Text(stringResource(R.string.drive_restore_room_only_note, previous.roomOnly), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                                    }
                                                    if (previous.smsDeferred > 0) {
                                                        val reasons = deferredReasonsText(previous)
                                                        val detail = if (reasons.isNotBlank()) " — $reasons" else ""
                                                        Text("${stringResource(R.string.drive_restore_deferred_title, previous.smsDeferred)}$detail", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                                    }
                                                    if (previous.providerAssignedSim > 0) {
                                                        Text(stringResource(R.string.drive_restore_provider_sim_note, previous.providerAssignedSim), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                                    }
                                                    if (previous.skipped > 0 || previous.defaulted > 0) Text(stringResource(R.string.drive_ux_restore_issues, previous.skipped, previous.defaulted), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                                                }
                                            }
                                        }
                                        if (hasRecovery) {
                                            HorizontalDivider()
                                            DriveOverviewRow(
                                                Icons.Outlined.Security,
                                                stringResource(if (restoreNeedsRecovery) R.string.drive_ux_recover_required else if (restoreCompletedAt > 0 && !completedFromRecovery) R.string.drive_ux_undo_restore else R.string.drive_ux_local_copy),
                                                stringResource(R.string.drive_b_recovery_ready),
                                                !busy && !backupRunning && !automaticRunning && !restoreRunning,
                                            ) { loadRecovery() }
                                        }
                                    }
                                }
                            }
                            if (page == "account") {
                                ElevatedCard(
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(24.dp),
                                    colors = CardDefaults.elevatedCardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                                ) {
                                    Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                        DriveSectionHeading(stringResource(R.string.drive_account_section), Icons.Outlined.AccountCircle)
                                        if (accountEmail.isNotBlank()) Text(stringResource(R.string.drive_current_account, accountEmail), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        Button(
                                            onClick = { checkConnection() },
                                            enabled = !busy && !backupRunning && !automaticRunning && !restoreRunning,
                                            shape = RoundedCornerShape(16.dp),
                                            modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = 48.dp),
                                        ) { Text(stringResource(if (connected) R.string.drive_backup_verify else R.string.drive_backup_connect)) }
                                        if (accountFeedbackActive && busy) {
                                            Text(stringResource(R.string.drive_check_progress), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                                        } else if (accountFeedback.isNotBlank()) Text(accountFeedback, color = if (accountFeedbackError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                                        if (connected) {
                                            Text(stringResource(R.string.drive_change_account_note), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                            OutlinedButton(
                                                onClick = { switchAccount() },
                                                enabled = !busy && !backupRunning && !automaticRunning && !restoreRunning,
                                                shape = RoundedCornerShape(16.dp),
                                                border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                                                modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = 48.dp),
                                            ) { Text(stringResource(R.string.drive_change_account), color = MaterialTheme.colorScheme.onSurface) }
                                            TextButton(
                                                onClick = { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://myaccount.google.com/permissions"))) },
                                                enabled = !busy && !backupRunning && !automaticRunning,
                                                modifier = Modifier.align(Alignment.CenterHorizontally),
                                            ) { Text(stringResource(R.string.drive_backup_manage_access)) }
                                        }
                                        if (notificationsDisabled) Text(stringResource(R.string.drive_notifications_disabled), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                                        Text(stringResource(R.string.drive_backup_privacy), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                            }
                        }
                        }
                    }
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("drive_pending_action", pendingAction)
        outState.putString("drive_waiting_for", waitingFor)
        outState.putString("drive_requested_email", requestedAccountEmail)
        outState.putLong("drive_pending_schedule", pendingScheduleDays)
        outState.putBoolean("drive_preserve_connection", preserveConnectionOnFailure)
        outState.putBoolean("drive_account_feedback", accountFeedbackActive)
        outState.putBoolean("drive_account_switch", accountFeedbackSwitch)
        super.onSaveInstanceState(outState)
    }

    private fun restorePendingAuthorization(state: Bundle?) {
        val saved = state ?: return
        val action = saved.getString("drive_pending_action") ?: return
        val phase = saved.getString("drive_waiting_for")
        pendingScheduleDays = saved.getLong("drive_pending_schedule", 0L)
        if (phase != "picker" && phase != "consent") {
            // There is no external result to recover. Let the user retry explicitly.
            val message = getString(R.string.drive_auth_interrupted)
            when (action) {
                "preview" -> restoreStatus = message
                "schedule" -> scheduleStatus = message
                "check", "switch" -> { accountFeedback = message; accountFeedbackError = true }
                else -> status = message
            }
            return
        }
        pendingAction = action
        waitingFor = phase
        requestedAccountEmail = saved.getString("drive_requested_email")
        preserveConnectionOnFailure = saved.getBoolean("drive_preserve_connection", false)
        accountFeedbackActive = saved.getBoolean("drive_account_feedback", false)
        accountFeedbackSwitch = saved.getBoolean("drive_account_switch", false)
        restoreAuthPending = action == "preview"
        scheduleAuthPending = action == "schedule"
        busy = true
        busyLabel = getString(R.string.drive_stage_connecting)
        val next: () -> Unit = {
            when (action) {
                "upload" -> upload()
                "preview" -> { restoreAuthPending = false; loadPreview() }
                "schedule" -> { scheduleAuthPending = false; updateSchedule(pendingScheduleDays) }
                else -> Unit
            }
        }
        if (phase == "picker") afterAccountChoice = next else afterAuth = next
    }

    override fun onResume() {
        super.onResume()
        val appAllowed = NotificationManagerCompat.from(this).areNotificationsEnabled()
        val channelAllowed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            listOf(DriveBackupNotifications.CHANNEL_ID, DriveBackupNotifications.ALERT_CHANNEL_ID).all { id ->
                val channel = manager.getNotificationChannel(id)
                channel == null || channel.importance != NotificationManager.IMPORTANCE_NONE
            }
        } else true
        notificationsDisabled = !appAllowed || !channelAllowed
    }

    private fun checkConnection() {
        if (busy || backupRunning || automaticRunning || restoreRunning) return
        accountFeedback = ""
        accountFeedbackError = false
        accountFeedbackActive = true
        accountFeedbackSwitch = false
        pendingAction = "check"
        authorize { }
    }

    private fun switchAccount() {
        if (busy || backupRunning || automaticRunning || restoreRunning) return
        accountFeedback = ""
        accountFeedbackError = false
        accountFeedbackActive = true
        accountFeedbackSwitch = true
        pendingAction = "switch"
        chooseAccount { }
    }

    private fun chooseAccount(next: () -> Unit) {
        if (busy || backupRunning || automaticRunning || restoreRunning) return
        afterAccountChoice = next
        busy = true
        busyLabel = getString(R.string.drive_stage_connecting)
        try {
            waitingFor = "picker"
            accountPicker.launch(AccountManager.newChooseAccountIntent(null, null, arrayOf("com.google"), null, null, null, null))
        } catch (e: Exception) {
            waitingFor = null
            pendingAction = null
            afterAccountChoice = null
            busy = false
            if (restoreAuthPending) {
                restoreAuthPending = false
                restoreStatus = getString(R.string.drive_check_error)
            } else if (scheduleAuthPending) {
                scheduleAuthPending = false
                scheduleStatus = getString(R.string.drive_check_error)
            } else if (!accountFeedbackActive) status = getString(R.string.drive_backup_failed)
            if (accountFeedbackActive) {
                accountFeedbackActive = false
                accountFeedbackError = true
                accountFeedback = getString(if (accountFeedbackSwitch && connected) R.string.drive_switch_error_previous else R.string.drive_check_error)
                accountFeedbackSwitch = false
            }
        }
    }

    private fun authorize(selectedEmail: String? = null, next: () -> Unit) {
        if (busy || backupRunning || automaticRunning || restoreRunning) return
        val savedEmail = getSharedPreferences(DriveBackupWorker.PREFS, MODE_PRIVATE).getString("account_email", null)
        val email = selectedEmail ?: savedEmail
        if (email.isNullOrBlank()) { chooseAccount(next); return }
        busy = true
        busyLabel = getString(R.string.drive_stage_connecting)
        afterAuth = next
        requestedAccountEmail = email
        preserveConnectionOnFailure = selectedEmail != null && !savedEmail.isNullOrBlank() && selectedEmail != savedEmail
        DriveAuthorization.begin(this, email).addOnSuccessListener { result ->
            if (isFinishing || isDestroyed) return@addOnSuccessListener
            try {
                if (result.hasResolution()) {
                    waitingFor = "consent"
                    authorization.launch(IntentSenderRequest.Builder(result.pendingIntent!!.intentSender).build())
                } else {
                    acceptAuthorization(result)
                }
            } catch (e: Exception) { fail(e, "consent") }
        }.addOnFailureListener { if (!isFinishing && !isDestroyed) fail(it, "authorization") }
    }

    private fun acceptAuthorization(result: AuthorizationResult) {
        val token = result.accessToken
        if (token.isNullOrBlank()) { fail(null, "empty-token"); return }
        lifecycleScope.launch {
            try {
                val account = withContext(Dispatchers.IO) { backup.account(token) }
                check(account.email.equals(requestedAccountEmail, ignoreCase = true)) { "Google returned a different account" }
                val prefs = getSharedPreferences(DriveBackupWorker.PREFS, MODE_PRIVATE)
                val previous = prefs.getString("account_id", null)
                val switchedWithSchedule = previous != null && previous != account.id && schedule != 0L
                if (previous != null && previous != account.id) {
                    updateSchedule(0)
                    prefs.edit().remove(DriveBackupWorker.KEY_LAST_SUCCESS).remove(DriveBackupWorker.KEY_LAST_ERROR).remove(DriveBackupWorker.KEY_LAST_KIND).apply()
                    lastBackup = 0L
                }
                prefs.edit().putBoolean("connected", true).putString("account_id", account.id)
                    .putString("account_email", account.email).apply()
                connected = true
                preserveConnectionOnFailure = false
                requestedAccountEmail = null
                accountEmail = account.email
                status = getString(R.string.drive_backup_ready)
                busy = false
                if (accountFeedbackActive) {
                    accountFeedbackActive = false
                    accountFeedbackError = false
                    accountFeedback = getString(if (switchedWithSchedule) R.string.drive_switch_schedule_off else if (accountFeedbackSwitch) R.string.drive_switch_success else R.string.drive_check_success, account.email)
                    accountFeedbackSwitch = false
                }
                val next = afterAuth
                afterAuth = null
                pendingAction = null
                waitingFor = null
                next?.invoke()
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                fail(e, "account-check")
            }
        }
    }

    private fun verifiedToken(): String {
        val prefs = getSharedPreferences(DriveBackupWorker.PREFS, MODE_PRIVATE)
        val email = prefs.getString("account_email", null) ?: throw IllegalStateException("Google account unavailable")
        val token = DriveAuthorization.tokenForBackground(this, email)
        val expected = prefs.getString("account_id", null)
        if (expected.isNullOrBlank() || backup.account(token).id != expected) throw IllegalStateException("Google account changed")
        return token
    }

    private fun fail(error: Exception?, stage: String) {
        busy = false
        val localAccountAction = accountFeedbackActive
        val localRestoreAction = restoreAuthPending
        val localScheduleAction = scheduleAuthPending
        if (restoreAuthPending) {
            restoreAuthPending = false
            restoreStatus = getString(R.string.drive_check_error)
        }
        if (scheduleAuthPending) {
            scheduleAuthPending = false
            scheduleStatus = getString(R.string.drive_check_error)
        }
        if (accountFeedbackActive) {
            accountFeedbackActive = false
            accountFeedbackError = true
            accountFeedback = getString(if (accountFeedbackSwitch && preserveConnectionOnFailure) R.string.drive_switch_error_previous else R.string.drive_check_error)
            accountFeedbackSwitch = false
        }
        afterAuth = null
        pendingAction = null
        waitingFor = null
        requestedAccountEmail = null
        if (!preserveConnectionOnFailure) {
            connected = false
            getSharedPreferences(DriveBackupWorker.PREFS, MODE_PRIVATE).edit().putBoolean("connected", false).apply()
        }
        preserveConnectionOnFailure = false
        // Show only a stage and numeric status; never display response bodies or tokens.
        val detail = when (error) {
            is DriveHttpTransport.DriveHttpException -> "HTTP ${error.status}"
            is ApiException -> "Google ${error.statusCode}"
            is java.net.UnknownHostException -> "network"
            is java.net.SocketTimeoutException -> "timeout"
            null -> "no token"
            else -> "unexpected error"
        }
        if (!localAccountAction && !localRestoreAction && !localScheduleAction) status = getString(R.string.drive_backup_connection_error, stage, detail)
    }

    private fun startSchedule(days: Long, onSaved: () -> Unit = {}) {
        if (busy || backupRunning || automaticRunning || restoreRunning) return
        scheduleStatus = ""
        scheduleAuthPending = true
        pendingAction = "schedule"
        pendingScheduleDays = days
        authorize {
            scheduleAuthPending = false
            updateSchedule(days)
            onSaved()
        }
    }

    private fun updateSchedule(days: Long) {
        DriveBackupWorker.setSchedule(this, days)
        getSharedPreferences(DriveBackupWorker.PREFS, MODE_PRIVATE).edit().putLong("schedule_days", days).apply()
        schedule = days
        scheduleStatus = getString(R.string.drive_backup_schedule_enabled)
    }

    private fun upload() {
        backupRunning = true
        backupStage = getString(R.string.drive_stage_starting)
        DriveBackupWorker.backupNow(applicationContext)
    }

    private fun startRestorePreview() {
        if (busy || backupRunning || automaticRunning || restoreRunning || restoreNeedsRecovery) return
        restoreStatus = ""
        restoreAuthPending = true
        pendingAction = "preview"
        authorize {
            restoreAuthPending = false
            loadPreview()
        }
    }

    private fun loadPreview() {
        recoveryPreview = false
        busy = true
        restoreBusy = true
        restoreStatus = ""
        busyLabel = getString(R.string.drive_stage_finding)
        lifecycleScope.launch {
            try { preview = withContext(Dispatchers.IO) { backup.previewLatest(verifiedToken()) } }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { restoreStatus = restoreError(e, recovery = false) }
            finally { busy = false; restoreBusy = false }
        }
    }

    private fun loadRecovery() {
        recoveryPreview = true
        busy = true
        restoreBusy = true
        restoreStatus = ""
        busyLabel = getString(R.string.drive_stage_checking_recovery)
        lifecycleScope.launch {
            try { preview = withContext(Dispatchers.IO) { backup.previewRecovery() } }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { restoreStatus = restoreError(e, recovery = true) }
            finally { busy = false; restoreBusy = false }
        }
    }

    private fun restoreError(error: Exception, recovery: Boolean): String = getString(when {
        error is DriveBackupService.NoBackupException -> R.string.drive_no_backup_found
        error is DriveBackupService.NoRecoveryException -> R.string.drive_recovery_missing
        error is DriveBackupService.InvalidBackupException || error is IllegalArgumentException -> R.string.drive_backup_invalid
        error is DriveAuthorization.NeedsConsentException -> R.string.drive_backup_signin_needed
        error is java.net.UnknownHostException || error is java.net.SocketTimeoutException || error is java.net.ConnectException -> R.string.drive_network_error
        error is DriveHttpTransport.DriveHttpException && (error.status == 401 || error.status == 403) -> R.string.drive_backup_signin_needed
        recovery -> R.string.drive_recovery_unreadable
        else -> R.string.drive_backup_failed
    })

    private fun restore(item: DriveBackupService.Preview, preserveRecovery: Boolean) {
        if (busy || backupRunning || automaticRunning || restoreRunning) return
        busy = true
        restoreBusy = true
        restoreRunning = true
        restoreStage = getString(R.string.drive_restore_waiting)
        busyLabel = getString(R.string.drive_restore_preparing)
        lifecycleScope.launch {
            val request = OneTimeWorkRequestBuilder<DriveRestoreWorker>()
                .setInputData(workDataOf(DriveRestoreWorker.KEY_PRESERVE_RECOVERY to preserveRecovery))
                .build()
            var enqueueStarted = false
            try {
                val work = WorkManager.getInstance(applicationContext)
                withContext(Dispatchers.IO) {
                    if (work.getWorkInfosForUniqueWork(DriveRestoreWorker.WORK_NAME).get().any { !it.state.isFinished }) throw IllegalStateException("A restore is already running")
                    backup.savePendingRestore(request.id, item)
                    if (!getSharedPreferences(DriveBackupWorker.PREFS, MODE_PRIVATE).edit().putString("last_started_restore_id", request.id.toString()).commit()) throw IllegalStateException("Could not record restore request")
                }
                enqueueStarted = true
                val operation = work.enqueueUniqueWork(DriveRestoreWorker.WORK_NAME, ExistingWorkPolicy.KEEP, request)
                withContext(Dispatchers.IO) { operation.result.get() }
            } catch (e: kotlinx.coroutines.CancellationException) {
                if (!enqueueStarted) backup.deletePendingRestore(request.id)
                throw e
            } catch (_: Exception) {
                if (!enqueueStarted) backup.deletePendingRestore(request.id)
                restoreRunning = false
                restoreStatus = getString(R.string.drive_restore_not_started)
            } finally {
                busy = false
                restoreBusy = false
                hasRecovery = backup.hasRecovery()
            }
        }
    }

    private fun deferredReasonsText(outcome: RestoreUiOutcome): String = buildList {
        if (outcome.deferredDuplicate > 0) add(getString(R.string.drive_restore_reason_duplicate, outcome.deferredDuplicate))
        if (outcome.deferredDeleted > 0) add(getString(R.string.drive_restore_reason_deleted, outcome.deferredDeleted))
        if (outcome.deferredConflict > 0) add(getString(R.string.drive_restore_reason_conflict, outcome.deferredConflict))
        if (outcome.unknownDirection > 0) add(getString(R.string.drive_restore_reason_unknown_dir, outcome.unknownDirection))
    }.joinToString(" · ")
}




@Composable
private fun DriveProgressCard(
    title: String,
    current: Int,
    total: Int,
    primaryDetail: String?,
    secondaryDetail: String?,
    footnote: String?,
) {
    val determinate = total > 0
    val fraction = if (determinate) (current.toFloat() / total.toFloat()).coerceIn(0f, 1f) else 0f
    val percent = (fraction * 100f).toInt()
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    title,
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f),
                )
                if (determinate) {
                    Text(
                        "$percent%",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            if (determinate) {
                LinearProgressIndicator(
                    progress = { fraction },
                    modifier = Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)),
                    trackColor = MaterialTheme.colorScheme.surfaceVariant,
                    gapSize = 0.dp,
                    drawStopIndicator = {},
                )
            } else {
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)),
                    trackColor = MaterialTheme.colorScheme.surfaceVariant,
                    gapSize = 0.dp,
                )
            }
            if (!primaryDetail.isNullOrBlank() || !secondaryDetail.isNullOrBlank()) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    if (!primaryDetail.isNullOrBlank()) {
                        Text(
                            primaryDetail,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                    if (!secondaryDetail.isNullOrBlank()) {
                        Text(
                            secondaryDetail,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            if (!footnote.isNullOrBlank()) {
                Text(
                    footnote,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun DriveOverviewRow(icon: ImageVector, title: String, subtitle: String, enabled: Boolean, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().defaultMinSize(minHeight = 72.dp).selectable(selected = false, enabled = enabled, onClick = onClick).padding(horizontal = 4.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Icon(Icons.Filled.ChevronRight, contentDescription = null)
    }
}
