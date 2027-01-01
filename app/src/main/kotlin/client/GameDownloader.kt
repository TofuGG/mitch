package garden.appl.mitch.client

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.PendingIntentCompat
import androidx.core.net.toUri
import androidx.preference.PreferenceManager
import garden.appl.mitch.ErrorReportBroadcastReceiver
import garden.appl.mitch.ItchWebsiteUtils
import garden.appl.mitch.Mitch
import garden.appl.mitch.PREF_DOWNLOAD_METHOD
import garden.appl.mitch.NOTIFICATION_CHANNEL_ID_INSTALLING
import garden.appl.mitch.NOTIFICATION_TAG_UPDATE_CHECK
import tofu.gg.mitchy.R
import garden.appl.mitch.Utils
import garden.appl.mitch.database.AppDatabase
import garden.appl.mitch.database.game.Game
import garden.appl.mitch.database.installation.Installation
import garden.appl.mitch.ui.MitchActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException


object GameDownloader {
    private const val LOGGING_TAG = "GameDownloader"

    /**
     * Has a chance to fail if the user does not have access, or if the uploadId is no longer available
     * (in which case it might perform another update check)
     */
    suspend fun startUpdate(context: Context, update: UpdateCheckResult) {
        try {
            when (doUpdate(context, update)) {
                UpdateCheckResult.EMPTY,
                UpdateCheckResult.ACCESS_DENIED ->
                    UpdateChecker(context).checkUpdates()
            }
        } catch (e: IOException) {
            NotificationCompat.Builder(context, NOTIFICATION_CHANNEL_ID_INSTALLING).run {
                val intent = Intent(context, ErrorReportBroadcastReceiver::class.java).apply {
                    putExtra(ErrorReportBroadcastReceiver.EXTRA_ERROR_STRING, Utils.toString(e))
                }
                setContentIntent(PendingIntentCompat.getBroadcast(context, 0,
                    intent, PendingIntent.FLAG_ONE_SHOT, false))
                setAutoCancel(true)

                setSmallIcon(R.drawable.ic_mitch_notification)
                setContentTitle(update.newUploadName)
                setContentText(context.resources.getString(R.string.notification_download_error, "failed to start"))

                priority = NotificationCompat.PRIORITY_HIGH
                build()
            }.let { notification ->
                MitchActivity.tryNotifyWithPermission(
                    null, context, null,
                    NOTIFICATION_TAG_UPDATE_CHECK, update.installationId, notification,
                    R.string.dialog_notification_explain_download,
                    R.string.dialog_notification_cancel_download
                )
            }
        }
    }

    /**
     * Has a chance to fail if the user does not have access, or if the uploadId is no longer available
     * @return [UpdateCheckResult.EMPTY] if uploadId is not found, otherwise [UpdateCheckResult.ACCESS_DENIED] or [UpdateCheckResult.UPDATE_AVAILABLE]
     */
    private suspend fun doUpdate(context: Context, update: UpdateCheckResult): Int {
        update.isInstalling = true
        val db = AppDatabase.getDatabase(context)
        db.updateCheckDao.insert(update)

        val uploadId = update.uploadID!!

        val install = db.installDao.getInstallationById(update.installationId)
        val game = db.gameDao.getGameByIdSync(install!!.gameId)!!

        // Mitchy updates itself from a GitHub release asset instead of an itch.io upload
        if (game.gameId == Game.MITCH_GAME_ID) {
            return doGitHubUpdate(context, update, install, game)
        }

        val fileRequestUrl = game.storeUrl.toUri().buildUpon().run {
            appendPath("file")
            appendPath(uploadId.toString())
            update.downloadPageUrl?.downloadKey?.let {
                appendQueryParameter("key", it)
            }
            build()
        }
        Log.d(LOGGING_TAG, "File request URL: $fileRequestUrl")

        val form = FormBody.Builder().run {
            add("csrf_token", "Mitch-automated")
            build()
        }
        var request = Request.Builder().run {
            url(fileRequestUrl.toString())
            post(form)
            build()
        }
        val result: String = withContext(Dispatchers.IO) {
            Mitch.httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful)
                    throw IOException("Unexpected code $response")

                //Log.d(LOGGING_TAG, "Response: ${response.body!!.string()}")
                response.body.string()
            }
        }

        val jsonObject = JSONObject(result)
        Log.d(LOGGING_TAG, jsonObject.toString())
        if (!jsonObject.has("url"))
            return UpdateCheckResult.EMPTY

        val downloadUrl = jsonObject.getString("url")

        Log.d(LOGGING_TAG, "Download URL: $downloadUrl")

        request = Request.Builder().run {
            url(downloadUrl)
            get()
            build()
        }

        var mimeType: String? = null
        var contentDisposition: String? = null
        var contentLength: Long? = null

        // Make one request here to get metadata,
        // then another request inside of a DownloadWorker later
        withContext(Dispatchers.IO) {
            Mitch.httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful)
                    throw IOException("Unexpected response $response")

                mimeType = response.header("Content-Type")?.split(';')[0]
                contentDisposition = response.header("Content-Disposition")
                contentLength = response.body.contentLength()
                if (contentLength?.equals(-1L) == true)
                    contentLength = null
            }
        }

        val url: String
        if (game.downloadPageUrl != null) {
            url = game.downloadPageUrl
        } else {
            val storePageDoc = ItchWebsiteUtils.fetchAndParse(game.storeUrl)
            url = ItchWebsiteParser.getOrFetchDownloadUrl(game.storeUrl, storePageDoc)?.url
                ?: return UpdateCheckResult.ACCESS_DENIED.also {
                    Log.i(LOGGING_TAG, "Access denied to downloadUrl for ${game.storeUrl}")
                }
        }

        val doc = ItchWebsiteUtils.fetchAndParse(url)

        val pendingInstall = try {
            ItchWebsiteParser.getPendingInstallation(doc, uploadId)
        } catch (_: ItchWebsiteParser.UploadNotFoundException) {
            return UpdateCheckResult.EMPTY
        }

        requestDownload(
            context,
            pendingInstall,
            downloadUrl,
            null,
            url,
            contentDisposition,
            mimeType,
            contentLength
        )
        return UpdateCheckResult.UPDATE_AVAILABLE
    }

    /**
     * Downloads a Mitchy update from a GitHub release asset URL.
     */
    private suspend fun doGitHubUpdate(
        context: Context,
        update: UpdateCheckResult,
        install: Installation,
        game: Game
    ): Int {
        val downloadUrl = update.downloadPageUrl!!.url

        var mimeType: String? = null
        var contentDisposition: String? = null
        var contentLength: Long? = null

        // Make one request here to get metadata,
        // then another request inside of a DownloadWorker later
        withContext(Dispatchers.IO) {
            Mitch.httpClient.newCall(Request.Builder().url(downloadUrl).get().build())
                .execute().use { response ->
                    if (!response.isSuccessful)
                        throw IOException("Unexpected response $response")

                    mimeType = response.header("Content-Type")?.split(';')[0]
                    contentDisposition = response.header("Content-Disposition")
                    contentLength = response.body.contentLength()
                    if (contentLength?.equals(-1L) == true)
                        contentLength = null
                }
        }

        requestDownload(
            context,
            install.copy(internalId = 0),
            downloadUrl,
            null,
            downloadUrl,
            contentDisposition,
            mimeType,
            contentLength
        )
        return UpdateCheckResult.UPDATE_AVAILABLE
    }

    /**
     * Direct request to start downloading file into internal storage.
     * Once download and/or installation is complete, the files not in [Installation.availableUploadIds] will be deleted.
     * @param pendingInstall the [Installation] which we're about to download. Must have internalId = 0
     * @param url URL of file to download
     * @param contentDisposition HTTP content disposition header
     * @param mimeType MIME type
     * @param contentLength file size, null if unknown
     */
    suspend fun requestDownload(
        context: Context,
        pendingInstall: Installation,
        url: String,
        userAgent: String?,
        downloadPageUrl: String,
        contentDisposition: String?,
        mimeType: String?,
        contentLength: Long?
    ) {
        if (pendingInstall.internalId != 0)
            throw IllegalArgumentException("Pending installation already has internalId!")

        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val downloadMethod = prefs.getString(PREF_DOWNLOAD_METHOD, "internal")

        if (downloadMethod == "external") {
            Log.d(LOGGING_TAG, "External download method selected, launching external app")
            val launched = try {
                val intent = Intent(Intent.ACTION_VIEW, url.toUri()).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (intent.resolveActivity(context.packageManager) != null) {
                    context.startActivity(intent)
                    true
                } else {
                    Log.w(LOGGING_TAG, "No app can handle external download URL, using internal downloader")
                    false
                }
            } catch (e: Exception) {
                // No app can open the link: fall back to the built-in downloader instead
                // of crashing the update/download request.
                Log.w(LOGGING_TAG, "Could not launch external app, using internal downloader", e)
                false
            }
            if (launched)
                return
        }

        Log.d(LOGGING_TAG, "Downloading, pending install: $pendingInstall")

        //Make sure that the corresponding Game is present in the database
        val db = AppDatabase.getDatabase(context)

        var game = db.gameDao.getGameByIdSync(pendingInstall.gameId)
        if (game == null) {
            val storePageUrl =
                ItchWebsiteParser.getStoreUrlFromDownloadPage(downloadPageUrl.toUri())
            val doc = ItchWebsiteUtils.fetchAndParse(storePageUrl)
            game = ItchWebsiteParser.getGameInfoForStorePage(doc, storePageUrl)
            if (game == null) {
                Log.e(LOGGING_TAG, "Could not parse game info from $storePageUrl")
                throw IllegalStateException("Could not parse game page $storePageUrl")
            }
            Log.d(LOGGING_TAG, "Game is missing! Adding game $game")
            db.gameDao.upsert(game)
        }

        val fileName = Utils.guessFileName(url, contentDisposition, mimeType)
        Log.d(LOGGING_TAG, "content length: $contentLength")
        Mitch.installDownloadManager.requestDownload(
            context,
            url,
            userAgent,
            fileName,
            contentLength,
            pendingInstall
        )
    }
}