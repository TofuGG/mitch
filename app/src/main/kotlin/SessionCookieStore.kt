package garden.appl.mitch

import android.content.Context
import android.util.Log
import android.webkit.CookieManager
import androidx.core.content.edit
import androidx.preference.PreferenceManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.CookieJar
import okhttp3.Request
import java.io.IOException

/**
 * Persists cookies for the sites Mitchy needs to stay logged in to (itch.io and GitHub).
 *
 * WebView's CookieManager only writes cookies with an expiry date to disk; "session" cookies
 * (which have none) live in memory and are lost when the process dies, logging the user out
 * of itch.io on every reboot. This store snapshots those cookies into SharedPreferences and
 * re-injects them at app startup.
 */
object SessionCookieStore {
    private const val LOGGING_TAG = "SessionCookieStore"
    private const val PREF_KEY = "mitch.session_cookies"

    private val DOMAINS = listOf(
        "itch.io",
        "itch.zone",
        "github.com"
    )

    private fun cookieUrl(domain: String) = "https://$domain"

    /**
     * Normalizes a cookie pasted by the user. Accepts a full Cookie header such as
     * "itchio=...; itchio_token=...", an optional "Cookie:" prefix, or a bare itchio
     * session token. Returns null when the input is empty, has multiple lines, or is
     * not made of valid name=value cookie pairs.
     */
    fun normalizeItchCookie(raw: String): String? {
        var value = raw.trim()
        if (value.startsWith("Cookie:", ignoreCase = true))
            value = value.substringAfter(':').trim()
        if (value.isEmpty() || value.contains('\n') || value.contains('\r'))
            return null

        if (!value.contains('=')) {
            if (value.any { it.isWhitespace() || it == ';' })
                return null
            value = "itchio=$value"
        }

        val pairs = value.split(';').map { it.trim() }.filter { it.isNotEmpty() }
        if (pairs.isEmpty())
            return null
        if (pairs.any { !it.contains('=') || it.substringBefore('=').isBlank() })
            return null
        return pairs.joinToString("; ")
    }

    /**
     * Checks whether [cookie] is a logged-in itch.io cookie by requesting the
     * login-only dashboard page with only this cookie (no WebView cookies).
     * itch.io answers 302 to /login for a missing or invalid cookie, and 200
     * when the session is valid.
     */
    suspend fun isItchCookieValid(cookie: String): Boolean = withContext(Dispatchers.IO) {
        val client = Mitch.httpClient.newBuilder()
            .cookieJar(CookieJar.NO_COOKIES)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
        val request = Request.Builder()
            .url("https://itch.io/dashboard")
            .header("Cookie", cookie)
            .get()
            .build()
        try {
            client.newCall(request).execute().use { response ->
                response.code == 200
            }
        } catch (e: IOException) {
            Log.w(LOGGING_TAG, "Could not validate itch.io cookie", e)
            false
        }
    }

    /**
     * Replaces the current itch.io cookies in the WebView with the imported [cookie],
     * then saves the new snapshot so it also survives an app restart.
     * Call only after [isItchCookieValid] returned true.
     */
    fun importItchCookie(context: Context, cookie: String) {
        val manager = CookieManager.getInstance()
        val url = cookieUrl("itch.io")

        // Remove every current itch.io cookie (host-only and domain-scoped) first.
        val existing = manager.getCookie(url)
        if (!existing.isNullOrBlank()) {
            for (oldCookie in existing.split(';')) {
                val name = oldCookie.substringBefore('=', "").trim()
                if (name.isEmpty()) continue
                manager.setCookie(url, "$name=; Max-Age=0; Path=/")
                manager.setCookie(url, "$name=; Max-Age=0; Path=/; Domain=.itch.io")
            }
        }

        for (pair in cookie.split(';')) {
            val trimmed = pair.trim()
            if (trimmed.isEmpty() || !trimmed.contains('=')) continue
            manager.setCookie(url, "$trimmed; Domain=.itch.io; Path=/")
        }
        manager.flush()

        // Drop the old stored itch.io snapshot before capturing the new cookies.
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val stored = prefs.getStringSet(PREF_KEY, emptySet()) ?: emptySet()
        prefs.edit(true) {
            putStringSet(PREF_KEY, stored.filterNot {
                it.substringBefore('\n') == "itch.io"
            }.toSet())
        }
        capture(context)
        Log.d(LOGGING_TAG, "Imported itch.io cookie")
    }

    /**
     * Snapshots the current cookies for the sites we care about.
     * Call whenever the user might have logged in or out (e.g. on pause).
     */
    fun capture(context: Context) {
        val manager = CookieManager.getInstance()
        val fresh = DOMAINS.mapNotNull { domain ->
            val cookies = manager.getCookie(cookieUrl(domain))
            if (cookies.isNullOrBlank()) null else domain to cookies
        }.toMap()
        if (fresh.isEmpty())
            return

        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val stored = prefs.getStringSet(PREF_KEY, emptySet()) ?: emptySet()

        // Keep values for domains that have no fresh cookies right now (the WebView hasn't
        // visited them yet this process), but replace anything we have a fresh snapshot for.
        val merged = stored.mapNotNull { entry ->
            val domain = entry.substringBefore('\n')
            if (fresh.containsKey(domain)) null else entry
        } + fresh.map { (domain, cookies) -> "$domain\n$cookies" }

        prefs.edit(true) {
            putStringSet(PREF_KEY, merged.toSet())
        }
        Log.d(LOGGING_TAG, "Captured session cookies for ${fresh.keys}")
    }

    /**
     * Re-injects the last known cookies into the WebView cookie store.
     * Call once at application startup.
     */
    fun restore(context: Context) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val stored = prefs.getStringSet(PREF_KEY, emptySet()) ?: emptySet()
        if (stored.isEmpty())
            return

        val manager = CookieManager.getInstance()
        var restored = 0
        for (entry in stored) {
            val separator = entry.indexOf('\n')
            if (separator <= 0) continue
            val domain = entry.substring(0, separator)
            val cookies = entry.substring(separator + 1)
            for (cookie in cookies.split("; ")) {
                manager.setCookie(cookieUrl(domain), cookie)
                restored++
            }
        }
        manager.flush()
        Log.d(LOGGING_TAG, "Restored $restored cookies")
    }
}
