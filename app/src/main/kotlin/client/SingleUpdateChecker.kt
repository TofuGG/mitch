package garden.appl.mitch.client

import android.content.Context
import android.util.Log
import tofu.gg.mitchy.BuildConfig
import garden.appl.mitch.HEADER_UA
import garden.appl.mitch.ItchWebsiteUtils
import garden.appl.mitch.Mitch
import garden.appl.mitch.Utils
import garden.appl.mitch.database.AppDatabase
import garden.appl.mitch.database.game.Game
import garden.appl.mitch.database.installation.Installation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Document
import java.io.File
import java.io.IOException

class SingleUpdateChecker(val db: AppDatabase, private val context: Context? = null) {
    companion object {
        private const val LOGGING_TAG: String = "UpdateChecker"

        private const val MITCH_RELEASES_API =
            "https://api.github.com/repos/TofuGG/mitch/releases?per_page=100"
        private const val MITCH_LATEST_RELEASE_API =
            "https://api.github.com/repos/TofuGG/mitch/releases/latest"
        private const val MITCH_RELEASE_CACHE_FILE = "mitch_latest_release.json"
    }

    data class DownloadInfo(
        val updateCheckDoc: Document? = null,
        val downloadUrl: ItchWebsiteParser.DownloadUrl? = null,
        val exception: Exception? = null,
        val accessDenied: Boolean = false
    )

    /**
     * Checks for updates of Mitchy itself by querying the GitHub releases API of the fork.
     */
    suspend fun checkMitchUpdate(install: Installation, game: Game): UpdateCheckResult {
        try {
            val release = fetchLatestRelease()
                ?: return UpdateCheckResult(
                    install.internalId,
                    UpdateCheckResult.ERROR,
                    errorReport = "Could not fetch the latest GitHub release"
                )

            val tagName = release.getString("tag_name")
            val releaseName = release.optString("name", tagName)
            val apkUrl = getApkAssetUrl(release)
                ?: return UpdateCheckResult(
                    install.internalId,
                    UpdateCheckResult.ERROR,
                    errorReport = "No APK asset in the latest GitHub release"
                )
            val apkFileSize = getApkFileSize(release)

            // Compare against the real running version, not the DB record, which can be
            // stale or missing and would otherwise cause spurious update notifications.
            val isNewer = Utils.isVersionNewer(tagName, BuildConfig.VERSION_NAME)
            if (isNewer == null) {
                return UpdateCheckResult(
                    install.internalId,
                    UpdateCheckResult.ERROR,
                    errorReport = "Could not compare version '$tagName' with ${BuildConfig.VERSION_NAME}"
                )
            }
            if (!isNewer) {
                return UpdateCheckResult(install.internalId, UpdateCheckResult.UP_TO_DATE)
            }

            return UpdateCheckResult(
                install.internalId,
                downloadPageUrl = ItchWebsiteParser.DownloadUrl(
                    url = apkUrl,
                    isPermanent = true,
                    isStorePage = false
                ),
                availableUpdateInstall = install.copy(
                    version = tagName,
                    uploadName = releaseName,
                    fileSize = apkFileSize
                )
            )
        } catch (e: Exception) {
            Log.e(LOGGING_TAG, "Error checking for Mitchy updates", e)
            return UpdateCheckResult(
                install.internalId,
                UpdateCheckResult.ERROR,
                errorReport = Utils.toString(e)
            )
        }
    }

    /**
     * Fetches the latest GitHub release for Mitchy using the same method as ObtainX:
     * read the repository releases list (100 per page), ignore drafts and pre-releases,
     * pick the newest stable release that has an APK asset, and fall back to the
     * /releases/latest endpoint when the list has no usable release.
     *
     * GitHub's unauthenticated API is rate-limited (HTTP 403/429, 60 requests per hour
     * per IP), so a failed or rate-limited list request falls back to the last successful
     * response cached on disk. This keeps the self-update check working instead of
     * failing every time the shared IP limit is hit or the network is down.
     */
    private suspend fun fetchLatestRelease(): JSONObject? = withContext(Dispatchers.IO) {
        val listBody = fetchBody(MITCH_RELEASES_API)
        if (listBody != null) {
            saveCachedRelease(listBody)
            selectRelease(listBody)?.let { return@withContext it }
        } else {
            val cached = readCachedRelease()
            if (cached != null) {
                Log.w(LOGGING_TAG, "Using cached GitHub releases")
                selectRelease(cached)?.let { return@withContext it }
            }
        }

        // Same fallback as ObtainX: the list had no published stable release with an APK.
        val latestBody = fetchBody(MITCH_LATEST_RELEASE_API) ?: return@withContext null
        selectRelease(latestBody)?.also { saveCachedRelease(latestBody) }
    }

    private fun fetchBody(url: String): String? {
        val request = Request.Builder()
            .url(url)
            .header(HEADER_UA, "Mitchy v${BuildConfig.VERSION_NAME}")
            .header("Accept", "application/vnd.github+json")
            .get()
            .build()
        try {
            Mitch.httpClient.newCall(request).execute().use { response ->
                if (response.isSuccessful) {
                    val body = response.body.string()
                    if (body.isNotBlank()) return body
                } else {
                    Log.w(LOGGING_TAG, "GitHub API returned ${response.code} for $url")
                }
            }
        } catch (e: IOException) {
            Log.w(LOGGING_TAG, "GitHub release request failed", e)
        }
        return null
    }

    /**
     * Parses a GitHub releases list (or a single release object, as returned by
     * /releases/latest or an old cache), drops drafts and pre-releases, sorts by publish
     * date newest first, and returns the first release that contains an APK asset.
     */
    private fun selectRelease(body: String): JSONObject? {
        val releases = try {
            val trimmed = body.trim()
            if (trimmed.startsWith("[")) {
                val array = JSONArray(trimmed)
                (0 until array.length()).mapNotNull { array.optJSONObject(it) }
            } else {
                listOf(JSONObject(trimmed))
            }
        } catch (e: Exception) {
            Log.w(LOGGING_TAG, "Could not parse GitHub releases", e)
            return null
        }
        return releases
            .filter {
                it.optString("tag_name").isNotBlank() &&
                    !it.optBoolean("draft") &&
                    !it.optBoolean("prerelease")
            }
            .sortedWith(
                compareByDescending<JSONObject> { it.optString("published_at") }
                    .thenByDescending { it.optString("created_at") }
            )
            .firstOrNull { getApkAssetUrl(it) != null }
    }

    private fun cacheFile(): File? = context?.let { File(it.cacheDir, MITCH_RELEASE_CACHE_FILE) }

    private fun saveCachedRelease(body: String) {
        try {
            cacheFile()?.writeText(body)
        } catch (e: Exception) {
            Log.w(LOGGING_TAG, "Could not cache GitHub release", e)
        }
    }

    private fun readCachedRelease(): String? {
        val file = cacheFile() ?: return null
        return try {
            if (file.isFile) file.readText().takeIf { it.isNotBlank() } else null
        } catch (e: Exception) {
            null
        }
    }

    private fun getApkAssetUrl(release: JSONObject): String? {
        val assets = release.optJSONArray("assets") ?: return null
        var unsignedFallback: String? = null
        for (i in 0 until assets.length()) {
            val asset = assets.optJSONObject(i) ?: continue
            val name = asset.optString("name")
            if (!name.endsWith(".apk")) continue
            val url = asset.optString("browser_download_url")
            if (url.isEmpty()) continue
            if (!name.contains("-unsigned")) return url
            if (unsignedFallback == null) unsignedFallback = url
        }
        return unsignedFallback
    }

    private fun getApkFileSize(release: JSONObject): String {
        val assets = release.optJSONArray("assets") ?: return Installation.MITCH_FILE_SIZE
        var fallbackSize: Long = -1
        for (i in 0 until assets.length()) {
            val asset = assets.optJSONObject(i) ?: continue
            val name = asset.optString("name")
            if (!name.endsWith(".apk")) continue
            val size = asset.optLong("size", -1)
            if (size < 0) continue
            if (!name.contains("-unsigned")) return formatFileSize(size)
            if (fallbackSize < 0) fallbackSize = size
        }
        return if (fallbackSize >= 0) formatFileSize(fallbackSize) else Installation.MITCH_FILE_SIZE
    }

    private fun formatFileSize(sizeBytes: Long): String {
        return if (sizeBytes < 1024) "$sizeBytes B"
        else if (sizeBytes < 1024 * 1024) "${sizeBytes / 1024} KB"
        else String.format("%.1f MB", sizeBytes / (1024.0 * 1024.0))
    }

    suspend fun getDownloadInfo(currentGame: Game): DownloadInfo {
        try {
            return tryGetDownloadInfo(currentGame)
        } catch (e: IOException) {
            Log.e(LOGGING_TAG, "Error for ${currentGame.name}", e)

            return DownloadInfo(exception = e)
        }
    }

    private suspend fun tryGetDownloadInfo(currentGame: Game): DownloadInfo {
        var updateCheckDoc: Document
        var downloadPageInfo: ItchWebsiteParser.DownloadUrl
        var storePageDoc: Document? = null

        if (currentGame.downloadPageUrl != null) {
            // Have cached download URL
            updateCheckDoc = ItchWebsiteUtils.fetchAndParse(currentGame.downloadPageUrl)
            downloadPageInfo = currentGame.downloadInfo!!

            if (downloadPageInfo.isStorePage) {
                storePageDoc = updateCheckDoc
            }
            if (!ItchWebsiteUtils.hasGameDownloadLinks(updateCheckDoc)) {
                // Game info may be out-dated
                if (storePageDoc == null) {
                    storePageDoc = ItchWebsiteUtils.fetchAndParse(currentGame.storeUrl)
                }

                downloadPageInfo =
                    ItchWebsiteParser.getOrFetchDownloadUrl(currentGame.storeUrl, storePageDoc)
                        ?: return DownloadInfo(accessDenied = true)

                updateCheckDoc = if (downloadPageInfo.isStorePage) {
                    storePageDoc
                } else {
                    ItchWebsiteUtils.fetchAndParse(downloadPageInfo.url)
                }
            }
        } else {
            // Must get fresh download URL
            downloadPageInfo = ItchWebsiteParser.fetchDownloadUrl(currentGame.storeUrl)
                ?: return DownloadInfo(accessDenied = true)
            updateCheckDoc = ItchWebsiteUtils.fetchAndParse(downloadPageInfo.url)
        }

        // Update game metadata, if possible
        storePageDoc?.let { doc ->
            // The page may be a removed/404 game that no longer parses; don't crash the
            // whole update check over it, just keep the stored metadata.
            ItchWebsiteParser.getGameInfoForStorePage(doc, currentGame.storeUrl)?.let { game ->
                db.gameDao.update(game)
                logD(currentGame, "Inserted new game info: $game")
            }
        }

        return DownloadInfo(
            updateCheckDoc = updateCheckDoc,
            downloadUrl = downloadPageInfo
        )
    }

    fun checkUpdates(
        currentGame: Game, 
        currentInstall: Installation,
        updateCheckDoc: Document,
        downloadPageInfo: ItchWebsiteParser.DownloadUrl
    ): UpdateCheckResult {
        logD(currentGame, "Checking updates for ${currentGame.name}")
        logD(currentGame, "Current install: $currentInstall")

        if (!ItchWebsiteUtils.hasGameDownloadLinks(updateCheckDoc)) {
            logD(currentGame, "No download links!")
            return UpdateCheckResult(
                installationId = currentInstall.internalId,
                code = UpdateCheckResult.EMPTY
            )
        }

        return compareUploads(
            updateCheckDoc,
            currentInstall,
            currentGame,
            downloadPageInfo
        )
    }

    private fun compareUploads(
        updateCheckDoc: Document,
        currentInstall: Installation,
        game: Game,
        downloadPageUrl: ItchWebsiteParser.DownloadUrl
    ): UpdateCheckResult {
        val fetchedInstalls = ItchWebsiteParser.getInstallations(updateCheckDoc)

        var oneAvailableInstall = false
        var suggestedInstall: Installation? = null
        for (install in fetchedInstalls) {
            if (install.uploadName == currentInstall.uploadName) {
                suggestedInstall = install
                break
            }
            if (install.platforms and currentInstall.platforms == currentInstall.platforms) {
                if (suggestedInstall == null) {
                    suggestedInstall = install
                    oneAvailableInstall = true
                } else if (oneAvailableInstall) {
                    suggestedInstall = null
                    oneAvailableInstall = false
                }
            }
        }
        logD(game, "Suggested install: $suggestedInstall")

        for (install in fetchedInstalls) {
            // Note that just because the upload ID stays the same, it doesn't mean that there wasn't
            // an update. Builds pushed via butler don't change the upload ID.
            if (install.uploadId == currentInstall.uploadId) {
                logD(game, "Found same uploadId")
                    
                if (currentInstall.version != null && install.version != null) {
                    logD(game, "Checking version tags...")

                    if (currentInstall.version == install.version) {
                        logD(game, "Found same version tag")
                        
                        return UpdateCheckResult(currentInstall.internalId,
                            code = UpdateCheckResult.UP_TO_DATE)
                    } else if (isSameLocale(install, currentInstall)) {
                        logD(game, "Version tag changed!")

                        return UpdateCheckResult(
                            currentInstall.internalId,
                            downloadPageUrl = downloadPageUrl,
                            availableUpdateInstall = install
                        )
                    } else {
                        logD(game, "Version tag changed, but the locale is also different")
                        logD(game, "Or maybe current install version tag is null? That should not happen!")
                        if (install.uploadTimestamp?.equals(currentInstall.uploadTimestamp) == true) {
                            logD(game, "Timestamp is still the same, probably false positive")
                            return UpdateCheckResult(currentInstall.internalId,
                                code = UpdateCheckResult.UP_TO_DATE)
                        } else {
                            logD(game, "Timestamp changed! Might still be false positive but meh")

                            return UpdateCheckResult(
                                currentInstall.internalId,
                                downloadPageUrl = downloadPageUrl,
                                availableUpdateInstall = install
                            )
                        }
                    }
                } else {
                    // itch.io sometimes stops showing a version tag for the same uploadId
                    // (or an old install has no tag). A missing tag is not a new version,
                    // and the same uploadId alone is not an update. Only treat it as an
                    // update when the upload timestamp clearly changed (e.g. a butler rebuild).
                    logD(game, "Version tag missing on current or fetched upload; comparing timestamps")
                    val newTimestamp = install.uploadTimestamp
                    val oldTimestamp = currentInstall.uploadTimestamp
                    if (newTimestamp != null && oldTimestamp != null && newTimestamp != oldTimestamp) {
                        logD(game, "Upload timestamp changed!")

                        return UpdateCheckResult(
                            currentInstall.internalId,
                            downloadPageUrl = downloadPageUrl,
                            availableUpdateInstall = install
                        )
                    } else {
                        logD(game, "Version tag missing and timestamp did not change")

                        return UpdateCheckResult(currentInstall.internalId, UpdateCheckResult.UP_TO_DATE)
                    }
                }
            }
            if (currentInstall.uploadId == Installation.MITCH_UPLOAD_ID) {
                logD(game, "Checking version tags for Mitch...")

                if (install.version?.let { Utils.isVersionNewer(it, BuildConfig.VERSION_NAME) }
                    == true) {
                    logD(game, "Found newer Mitch version tag")

                    return UpdateCheckResult(currentInstall.internalId,
                        downloadPageUrl = downloadPageUrl,
                        availableUpdateInstall = suggestedInstall
                    )
                } else {
                    logD(game, "Mitch version tag is not newer: ${install.version}, current is ${BuildConfig.VERSION_NAME}")

                    return UpdateCheckResult(currentInstall.internalId, UpdateCheckResult.UP_TO_DATE)
                }
            }
        }
        logD(game, "Didn't find current uploadId")
        return UpdateCheckResult(currentInstall.internalId,
            downloadPageUrl = downloadPageUrl,
            availableUpdateInstall = suggestedInstall
        )
    }

    private fun isSameLocale(install1: Installation, install2: Installation): Boolean {
        return install1.locale == install2.locale && install1.locale != ItchWebsiteParser.UNKNOWN_LOCALE
    }

    private fun logD(game: Game, message: String) {
        Log.d(LOGGING_TAG, "(${game.name}) $message")
    }
}