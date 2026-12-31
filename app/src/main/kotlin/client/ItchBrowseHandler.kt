package garden.appl.mitch.client

import android.content.Intent
import android.util.Log
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.preference.PreferenceManager
import garden.appl.mitch.ItchWebsiteUtils
import garden.appl.mitch.Mitch
import garden.appl.mitch.PREF_DOWNLOAD_METHOD
import garden.appl.mitch.PREF_LANG_SITE_LOCALE
import garden.appl.mitch.PREF_WARN_WRONG_OS
import garden.appl.mitch.Utils
import garden.appl.mitch.files.Downloader
import tofu.gg.mitchy.R
import garden.appl.mitch.data.SpecialBundle
import garden.appl.mitch.data.containsGame
import garden.appl.mitch.database.AppDatabase
import garden.appl.mitch.database.game.Game
import garden.appl.mitch.database.installation.Installation
import garden.appl.mitch.ui.MainActivity
import garden.appl.mitch.ui.MitchActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jsoup.nodes.Document

class ItchBrowseHandler(private val context: MitchActivity, private val scope: CoroutineScope) {
    companion object {
        private const val LOGGING_TAG = "ItchBrowseHandler"

        // ItchBrowseHandler may be re-created on fragment re-attachment,
        // but I want these values to be retained. Making them static is a lazy solution.
        // Looking back, the @Volatile annotations are painful,
        // but I'd rather not get into this now either.
        @Volatile
        private var lastDownloadDoc: Document? = null
        @Volatile
        private var lastDownloadPageUrl: String? = null
        @Volatile
        private var clickedUploadId: Int? = null
        @Volatile
        private var currentDownloadUrl: String? = null
        @Volatile
        private var currentDownloadContentDisposition: String? = null
        @Volatile
        private var currentDownloadMimeType: String? = null
        @Volatile
        private var currentDownloadContentLength: Long? = null
        @Volatile
        private var currentUserAgent: String? = null
    }

    data class Info(
        val specialBundle: SpecialBundle?,
        val bundleDownloadLink: String?,
        val game: Game?,
        val purchasedInfo: List<ItchWebsiteParser.PurchasedInfo>,
        val paymentInfo: ItchWebsiteParser.PaymentInfo?,
        val hasAndroidVersion: Boolean,
        val hasWindowsMacOrLinuxVersion: Boolean,
        val webLaunchLabel: String? = null
    )

    suspend fun onPageVisited(doc: Document, url: String, userAgent: String): Info {
        lastDownloadDoc = null
        lastDownloadPageUrl = null

        var game: Game? = null
        var specialBundle: SpecialBundle? = null
        var bundleLink: String? = null
        var purchasedInfo: List<ItchWebsiteParser.PurchasedInfo> = emptyList()
        var paymentInfo: ItchWebsiteParser.PaymentInfo? = null
        var hasAndroidVersion = false
        var hasWindowsMacLinuxVersion = false
        var webLaunchLabel: String? = null

        if (ItchWebsiteUtils.isStorePage(doc)) {
            val db = AppDatabase.getDatabase(context)
            ItchWebsiteParser.getGameInfoForStorePage(doc, url)?.let { gameInfo ->
                webLaunchLabel = ItchWebsiteParser.getWebGameLabel(context, doc)
                game = gameInfo
                Log.d(LOGGING_TAG, "Adding game $game")
                db.gameDao.upsert(game)

                for (bundle in SpecialBundle.entries) {
                    if (bundle.containsGame(gameInfo.gameId)) {
                        Log.d(LOGGING_TAG, "Belongs to special bundle: " + bundle.slug)

                        val userName = ItchWebsiteUtils.getLoggedInUserName(doc)
                        bundleLink = SpecialBundleHandler.getLinkForUser(
                            context,
                            bundle,
                            userName,
                            userAgent
                        )

                        if (bundleLink != null) {
                            specialBundle = bundle
                            Log.d(LOGGING_TAG, "Got link for bundle!")
                            break
                        }
                    }
                }
            }
            purchasedInfo = ItchWebsiteParser.getPurchasedInfo(doc)
            paymentInfo = ItchWebsiteParser.getPaymentInfo(doc)

            hasAndroidVersion = ItchWebsiteParser.hasAndroidInstallation(doc)
            hasWindowsMacLinuxVersion = ItchWebsiteParser.hasWindowsMacLinuxInstallation(doc)
        }
        if (ItchWebsiteUtils.hasGameDownloadLinks(doc)) {
            lastDownloadDoc = doc
            lastDownloadPageUrl = url
            tryStartDownload()
        }
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        prefs.edit(commit = true) {
            // Only adopt the site's light/dark theme when the app is actually visible;
            // a page that finishes loading in the background must not flip the app theme.
            // (mentioned in https://todo.sr.ht/~gardenapple/mitch/78)
            if (Mitch.foregroundActivityCount > 0 && ItchWebsiteUtils.shouldHandleDayNightThemes(doc)) {
                if (ItchWebsiteUtils.isDarkTheme(doc))
                    putString("current_site_theme", "dark")
                else
                    putString("current_site_theme", "light")
            }
            val locale = ItchWebsiteParser.getLocale(doc)
            if (locale != ItchWebsiteParser.UNKNOWN_LOCALE) {
                putString(PREF_LANG_SITE_LOCALE, locale)
            }
        }
        if (SpecialBundleHandler.checkIsBundleLink(context, doc, url)) {
            Log.d(LOGGING_TAG, "Is bundle link! $url")
        }
        return Info(
            game = game,
            specialBundle = specialBundle,
            bundleDownloadLink = bundleLink,
            purchasedInfo = purchasedInfo,
            paymentInfo = paymentInfo,
            hasAndroidVersion = hasAndroidVersion,
            hasWindowsMacOrLinuxVersion = hasWindowsMacLinuxVersion,
            webLaunchLabel = webLaunchLabel
        )
    }

    suspend fun setClickedUploadId(uploadId: Int) {
        Log.d(LOGGING_TAG, "Set upload ID: $uploadId")
        clickedUploadId = uploadId
        tryStartDownload()
    }

    suspend fun onDownloadStarted(
        url: String,
        userAgent: String,
        contentDisposition: String?,
        mimeType: String?,
        contentLength: Long?
    ) {
        currentDownloadUrl = url
        currentUserAgent = userAgent
        currentDownloadContentDisposition = contentDisposition
        currentDownloadMimeType = mimeType
        currentDownloadContentLength = contentLength
        tryStartDownload()
    }

    private suspend fun tryStartDownload() {
        Log.d(LOGGING_TAG, "Upload ID: $clickedUploadId")

        val downloadPageDoc = lastDownloadDoc
        val downloadPageUrl = lastDownloadPageUrl
        val downloadUrl = currentDownloadUrl
        val uploadId = clickedUploadId
            ?: downloadUrl?.let { getUploadIdFromDownloadUrl(it) }
        val userAgent = currentUserAgent
        val contentDisposition = currentDownloadContentDisposition
        val mimeType = currentDownloadMimeType
        val contentLength = currentDownloadContentLength

        if (uploadId == null) {
            // Not an itch.io game upload: the URL isn't a creator.itch.io/.../file/N link and
            // no download button click was intercepted. Treat it as a plain file download
            // instead of waiting forever for an upload id that will never arrive.
            // (mentioned in https://todo.sr.ht/~gardenapple/mitch/5)
            if (downloadUrl == null)
                return
            startDirectFileDownload(downloadUrl, userAgent, contentDisposition, mimeType,
                contentLength)
            return
        }

        // contentLength is intentionally NOT required: itch.io often serves files without a
        // Content-Length (chunked/redirected downloads), and waiting for it would make the
        // download never start. The downloader handles unknown lengths fine.
        if (downloadPageDoc == null || downloadPageUrl == null || uploadId == null ||
            downloadUrl == null || userAgent == null ||
            contentDisposition == null || mimeType == null) {
            // Some data is still missing (e.g. the download page document hasn't been parsed yet,
            // or the download button click was not intercepted). The other callbacks
            // (onDownloadLinkClick / onDownloadStarted / onPageVisited) will call this function
            // again once the data arrives, so we just wait instead of failing silently.
            Log.w(LOGGING_TAG, "Incomplete download data, waiting for it to arrive")
            return
        }

        try {
            val install = ItchWebsiteParser.getPendingInstallation(downloadPageDoc, uploadId)
            val prefs = PreferenceManager.getDefaultSharedPreferences(context)

            if (prefs.getBoolean(PREF_WARN_WRONG_OS, true) && install.platforms != 0
                && install.platforms and Installation.PLATFORM_ANDROID == 0) {

                scope.launch(Dispatchers.Main) {
                    val dialog = AlertDialog.Builder(context).run {
                        setTitle(android.R.string.dialog_alert_title)
                        setIconAttribute(android.R.attr.alertDialogIcon)
                        setMessage(context.getString(R.string.dialog_download_wrong_os,
                            install.uploadName))
                        setPositiveButton(R.string.dialog_yes) { _, _ ->
                            scope.launch {
                                doDownload(install, downloadPageUrl, downloadUrl,
                                    userAgent, contentDisposition, mimeType, contentLength)
                            }
                        }
                        setNegativeButton(R.string.dialog_no) { _, _ ->
                            //no-op
                        }

                        create()
                    }
                    dialog.show()
                }
            } else {
                doDownload(install, downloadPageUrl, downloadUrl,
                    userAgent, contentDisposition, mimeType, contentLength)
            }
        } catch (e: ItchWebsiteParser.UploadNotFoundException) {
            Log.e(LOGGING_TAG, "Upload $uploadId not found on download page", e)
            showDownloadError(R.string.popup_download_upload_not_found)
        } catch (e: Exception) {
            Log.e(LOGGING_TAG, "Could not start download", e)
            showDownloadError(R.string.popup_download_error)
        }
    }

    /**
     * Download a file that is not an itch.io game upload (e.g. a mirror hosted elsewhere,
     * or a file linked from a devlog post). Mirrors the game player's download handling:
     * the file lands in the Downloads folder with a sensible name.
     * https://todo.sr.ht/~gardenapple/mitch/5
     */
    private suspend fun startDirectFileDownload(
        url: String,
        userAgent: String?,
        contentDisposition: String?,
        mimeType: String?,
        contentLength: Long?
    ) {
        clickedUploadId = null
        currentDownloadUrl = null
        currentUserAgent = null
        currentDownloadContentDisposition = null
        currentDownloadMimeType = null
        currentDownloadContentLength = null

        val fileName = Utils.guessFileName(url, contentDisposition, mimeType)

        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val downloadMethod = prefs.getString(PREF_DOWNLOAD_METHOD, "internal")

        if (downloadMethod == "external") {
            val launched = withContext(Dispatchers.Main) {
                try {
                    val intent = Intent(Intent.ACTION_VIEW, url.toUri())
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(intent)
                    true
                } catch (e: Exception) {
                    // No app can open the link: fall back to the built-in downloader instead
                    // of failing the download silently.
                    Log.w(LOGGING_TAG, "Could not launch external app, using internal downloader", e)
                    false
                }
            }
            if (launched)
                return
        }

        scope.launch(Dispatchers.Main) {
            context.requestNotificationPermission(
                scope,
                R.string.dialog_notification_explain_download,
                R.string.dialog_notification_cancel_download
            )
            Toast.makeText(context, R.string.popup_download_started, Toast.LENGTH_LONG)
                .show()
            withContext(Dispatchers.IO) {
                Downloader.requestDownload(
                    context, url, userAgent,
                    install = null,
                    fileName = fileName,
                    contentLength = contentLength,
                    downloadDir = null,
                    tempDownloadDir = true,
                    installer = null
                )
            }
        }
    }

    /**
     * itch.io download URLs point at the file page, e.g.
     * "https://creator.itch.io/game/file/1234567". This lets us recover the upload id even if
     * the JavaScript click handler didn't manage to report it (e.g. due to a race condition).
     */
    private fun getUploadIdFromDownloadUrl(downloadUrl: String): Int? {
        val segments = downloadUrl.toUri().pathSegments ?: return null
        val fileIndex = segments.indexOf("file")
        if (fileIndex == -1 || fileIndex + 1 >= segments.size)
            return null
        return segments[fileIndex + 1].toIntOrNull()
    }

    private fun showDownloadError(@StringRes messageRes: Int) {
        scope.launch(Dispatchers.Main) {
            Toast.makeText(context, messageRes, Toast.LENGTH_LONG).show()
        }
    }

    private suspend fun doDownload(
        pendingInstall: Installation,
        downloadPageUrl: String,
        downloadUrl: String,
        userAgent: String,
        contentDisposition: String,
        mimeType: String,
        contentLength: Long?
    ) {
        clickedUploadId = null
        currentDownloadUrl = null
        currentUserAgent = null
        currentDownloadContentDisposition = null
        currentDownloadMimeType = null
        currentDownloadContentLength = null

        scope.launch(Dispatchers.Main) {
            Toast.makeText(context, R.string.popup_download_started, Toast.LENGTH_LONG)
                .show()

            context.requestNotificationPermission(
                scope,
                R.string.dialog_notification_explain_download,
                R.string.dialog_notification_cancel_download
            )

            (context as? MainActivity)?.let { mitchActivity ->
                val storePageUrl =
                    ItchWebsiteParser.getStoreUrlFromDownloadPage(downloadPageUrl.toUri())
                context.browseUrl(storePageUrl)
                context.setActiveFragment(MainActivity.LIBRARY_FRAGMENT_TAG)
            }
        }
        GameDownloader.requestDownload(context, pendingInstall, downloadUrl, userAgent,
            downloadPageUrl, contentDisposition, mimeType, contentLength)
    }
}