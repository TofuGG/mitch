package garden.appl.mitch.client

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.PendingIntentCompat
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.preference.PreferenceManager
import androidx.work.CoroutineWorker
import androidx.work.ListenableWorker.Result
import androidx.work.WorkerParameters
import garden.appl.mitch.ErrorReportBroadcastReceiver
import garden.appl.mitch.NOTIFICATION_CHANNEL_ID_UPDATES
import garden.appl.mitch.NOTIFICATION_TAG_UPDATE_CHECK
import garden.appl.mitch.PREF_UPDATE_TRACKING_ENABLED
import tofu.gg.mitchy.R
import garden.appl.mitch.Utils
import garden.appl.mitch.database.AppDatabase
import garden.appl.mitch.database.game.Game
import garden.appl.mitch.database.installation.Installation
import garden.appl.mitch.ui.MainActivity
import kotlinx.collections.immutable.toImmutableList
import kotlinx.collections.immutable.toImmutableSet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.LinkedList

class UpdateChecker(private val context: Context) {
    companion object {
        private const val LOGGING_TAG = "UpdateCheckWorker"

        private const val DELAY_MILLIS: Long = 2000
        private const val ATTEMPTS = 3
        // Hard sleep after itch.io answers with 429 Too Many Requests, so the rate
        // limit has a chance to reset before the next attempt.
        private const val RATE_LIMIT_BACKOFF_MILLIS: Long = 30_000
    }

    /**
     * @return true if [e] signals an HTTP 429 (rate limit) response from itch.io.
     */
    private fun isRateLimited(e: Exception): Boolean {
        val message = e.message ?: return false
        return message.contains("code=429") || message.contains("429 Too Many Requests")
    }

    suspend fun checkUpdates(): Result {
        // Avoid a bunch of individual errors, if we just have no network connection
        if (!Utils.isNetworkConnected(context)) {
            Log.w(LOGGING_TAG, "No network connection detected, aborting")
            return Result.failure()
        }

        val db = AppDatabase.getDatabase(context)
        val updateChecker = SingleUpdateChecker(db, context)
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val includeSubscriptions = prefs.getBoolean(PREF_UPDATE_TRACKING_ENABLED, true)
        val installations = db.installDao.getFinishedInstallationsAndSubscriptionsSync()
            .filter { includeSubscriptions || it.status == Installation.STATUS_INSTALLED }
        for (install in installations)
            Log.d(LOGGING_TAG, "Will check for $install")

        // Mitchy checks for its own updates via GitHub releases instead of itch.io
        for (install in installations.filter { it.gameId == Game.MITCH_GAME_ID }) {
            val game = db.gameDao.getGameByIdSync(install.gameId) ?: continue
            val result = try {
                updateChecker.checkMitchUpdate(install, game)
            } catch (_: CancellationException) {
                return Result.failure()
            } catch (e: Exception) {
                UpdateCheckResult(
                    install.internalId,
                    UpdateCheckResult.ERROR,
                    errorReport = Utils.toString(e)
                )
            }
            handleResult(game, install, result)
        }
        val otherInstallations = installations.filter { it.gameId != Game.MITCH_GAME_ID }

        // We support multiple installs per game, and we don't want to download the
        // HTML for the same game multiple times
        val gameIds = otherInstallations.map { it.gameId }.toImmutableSet().toImmutableList()
        val gameAttemptsQueue = LinkedList(db.gameDao.getGamesByIdsSync(gameIds)
            .map { game -> Pair(0, game) })

        var first = true
        var success = true

        while (gameAttemptsQueue.isNotEmpty()) {
            val (attempts, game) = gameAttemptsQueue.removeFirst()
            if (!first) {
                // Back off exponentially with each retry so big libraries don't hammer
                // itch.io's rate limit (which caused update checks to fail with 429).
                delay(DELAY_MILLIS shl attempts.coerceIn(0, 3))
            } else {
                first = false
            }
            Log.d(LOGGING_TAG, "next in queue: ${game.name} (attempts: $attempts)")
            val installsForGame = otherInstallations.filter { it.gameId == game.gameId }

            val downloadInfo: SingleUpdateChecker.DownloadInfo
            try {
                downloadInfo = updateChecker.getDownloadInfo(game)
                // getDownloadInfo reports I/O errors inside the result object instead of
                // throwing. Treating that as a normal result used to crash the whole check on
                // the null document/URL, so rethrow it and handle it like any other failure.
                downloadInfo.exception?.let { throw it }
            } catch (_: CancellationException) {
                return Result.failure()
            } catch (e: Exception) {
                if (attempts < ATTEMPTS) {
                    // Retry every failure, timeouts included: one slow or unreachable game must
                    // not abort the update check for the rest of the library.
                    if (isRateLimited(e)) {
                        // itch.io rate-limited us; sleep so the limit can reset before retrying.
                        Log.w(LOGGING_TAG, "Rate limited while checking ${game.name}, backing off")
                        delay(RATE_LIMIT_BACKOFF_MILLIS)
                    }
                    gameAttemptsQueue.addLast(Pair(attempts + 1, game))
                } else {
                    for (install in installsForGame) {
                        val result = UpdateCheckResult(
                            installationId = install.internalId,
                            code = UpdateCheckResult.ERROR,
                            errorReport = Utils.toString(e)
                        )
                        handleResult(game, install, result)
                    }
                    success = false
                    Log.e(LOGGING_TAG, "Update check error!", e)
                }
                continue
            }

            val updateCheckDoc = downloadInfo.updateCheckDoc
            val downloadUrlInfo = downloadInfo.downloadUrl
            for (install in installsForGame) {
                val result = if (downloadInfo.accessDenied) {
                    Log.d(LOGGING_TAG, "access denied for $game")
                    UpdateCheckResult(
                        install.internalId,
                        UpdateCheckResult.ACCESS_DENIED
                    )
                } else if (updateCheckDoc == null || downloadUrlInfo == null) {
                    UpdateCheckResult(
                        installationId = install.internalId,
                        code = UpdateCheckResult.ERROR,
                        errorReport = "Update check returned no download info for ${game.name}"
                    )
                } else {
                    updateChecker.checkUpdates(
                        game, install,
                        updateCheckDoc, downloadUrlInfo
                    )
                }
                handleResult(game, install, result)
            }
        }

        return if (success)
            Result.success()
        else
            Result.failure()
    }

    /**
     * @param result the result of the update check
     */
    private suspend fun handleResult(
        game: Game,
        install: Installation,
        result: UpdateCheckResult
    ) {
        withContext(Dispatchers.IO) {
            Log.d(LOGGING_TAG, "Inserting $result")
            val db = AppDatabase.getDatabase(context)
            db.updateCheckDao.insert(result)
        }

        if (result.code == UpdateCheckResult.UP_TO_DATE)
            return

        val message = when (result.code) {
            UpdateCheckResult.UPDATE_AVAILABLE -> context.resources.getString(R.string.notification_update_available)
            UpdateCheckResult.EMPTY -> context.resources.getString(R.string.notification_update_empty)
            UpdateCheckResult.ACCESS_DENIED -> context.resources.getString(R.string.notification_update_access_denied)
//            UpdateCheckResult.UNKNOWN -> context.resources.getString(R.string.notification_update_unknown)
            else -> context.resources.getString(R.string.notification_update_fail)
        }
        val builder = NotificationCompat.Builder(context, NOTIFICATION_CHANNEL_ID_UPDATES).apply {
            setSmallIcon(R.drawable.ic_mitch_notification)
            setContentText(message)
            setAutoCancel(true)

            if (install.packageName != null) {
                try {
                    val info = context.packageManager.getApplicationInfo(install.packageName, 0)
                    val icon = context.packageManager.getApplicationIcon(info)
                    setContentTitle(context.packageManager.getApplicationLabel(info))
                    setLargeIcon(Utils.drawableToBitmap(icon))
                } catch (e: PackageManager.NameNotFoundException) {
                    Log.w(LOGGING_TAG, "Error: application ${install.packageName} not found!", e)
                    setContentTitle(install.uploadName)
                }
            } else {
                setContentTitle(install.uploadName)
            }

            priority = NotificationCompat.PRIORITY_LOW

            val pendingIntent: PendingIntent
            if (result.code == UpdateCheckResult.UPDATE_AVAILABLE) {
                if (result.uploadID != null) {
                    val intent = Intent(context, UpdateNotificationBroadcastReceiver::class.java).apply {
                        putExtra(UpdateNotificationBroadcastReceiver.EXTRA_INSTALL_ID, result.installationId)
                    }
                    pendingIntent = PendingIntentCompat.getBroadcast(context, 0,
                        intent, PendingIntent.FLAG_UPDATE_CURRENT, false)!!
                } else if (game.downloadPageUrl == null) {
                    val activityIntent = Intent(
                        Intent.ACTION_VIEW,
                        game.storeUrl.toUri().run {
                            val builder = this.buildUpon()
                            builder.appendPath("purchase")
                            builder.build() },
                        context,
                        MainActivity::class.java
                    )
                    pendingIntent = PendingIntentCompat.getActivity(context, 0, activityIntent,
                            0, false)!!
                } else {
                    val activityIntent = Intent(
                        Intent.ACTION_VIEW,
                        game.downloadPageUrl.toUri(),
                        context,
                        MainActivity::class.java
                    )
                    pendingIntent = PendingIntentCompat.getActivity(context, 0, activityIntent,
                            0, false)!!
                }
            } else if (result.code == UpdateCheckResult.ERROR) {
                val intent = Intent(context, ErrorReportBroadcastReceiver::class.java).apply {
                    putExtra(ErrorReportBroadcastReceiver.EXTRA_ERROR_STRING, result.errorReport)
                }
                pendingIntent = PendingIntentCompat.getBroadcast(context, result.installationId,
                        intent, PendingIntent.FLAG_UPDATE_CURRENT, false)!!
            } else {
                val activityIntent = Intent(
                    Intent.ACTION_VIEW,
                    game.storeUrl.toUri(),
                    context,
                    MainActivity::class.java
                )
                pendingIntent = PendingIntentCompat.getActivity(context, 0, activityIntent,
                        0, false)!!
            }
            setContentIntent(pendingIntent)
        }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED) {
            with(NotificationManagerCompat.from(context)) {
                notify(NOTIFICATION_TAG_UPDATE_CHECK, install.internalId, builder.build())
            }
        }
    }

    class Worker(appContext: Context, params: WorkerParameters)
        : CoroutineWorker(appContext, params) {

        override suspend fun doWork(): Result {
            return UpdateChecker(applicationContext).checkUpdates()
        }
    }
}