package id.wahyu.huaweishutter.watch

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class ReleaseInfo(
    val version: String,
    val tagName: String,
    val htmlUrl: String,
    val apkDownloadUrl: String?,
    val notes: String
) {
    /** URL terbaik untuk dibuka: unduhan APK langsung bila ada, selain itu halaman rilis GitHub. */
    val preferredUrl: String get() = apkDownloadUrl ?: htmlUrl
}

sealed interface UpdateCheckResult {
    data class UpToDate(val currentVersion: String, val latest: ReleaseInfo) : UpdateCheckResult
    data class UpdateAvailable(val currentVersion: String, val latest: ReleaseInfo) : UpdateCheckResult
    data class Error(val message: String) : UpdateCheckResult
}

/**
 * Pemeriksa pembaruan aplikasi dari GitHub Releases (tanpa library tambahan).
 * Hanya membaca metadata rilis terbaru dari API resmi GitHub.
 */
object UpdateChecker {
    const val REPO_OWNER = "putuwahyu29"
    const val REPO_NAME = "watchshutter"
    const val REPO_URL = "https://github.com/$REPO_OWNER/$REPO_NAME"
    const val HOMEPAGE_URL = "https://huawrist.biz.id"
    const val AUTO_CHECK_INTERVAL_MS = 12L * 60 * 60 * 1000
    const val RELEASES_URL = "$REPO_URL/releases"
    const val LATEST_RELEASE_API =
        "https://api.github.com/repos/$REPO_OWNER/$REPO_NAME/releases/latest"

    /**
     * Normalisasi tag semantic version (mis. "v1.2.3-beta.1" -> "1.2.3").
     * Mengembalikan triple (major, minor, patch) atau null bila tidak valid.
     */
    fun parseSemVer(raw: String): Triple<Int, Int, Int>? {
        val cleaned = raw.trim()
            .removePrefix("v")
            .removePrefix("V")
            .substringBefore('-')
            .substringBefore('+')
            .trim()
        if (cleaned.isEmpty()) return null
        val parts = cleaned.split('.')
        if (parts.isEmpty() || parts.size > 3) return null
        val nums = parts.map { it.toIntOrNull() ?: return null }
        if (nums.any { it < 0 }) return null
        return Triple(
            nums.getOrElse(0) { 0 },
            nums.getOrElse(1) { 0 },
            nums.getOrElse(2) { 0 }
        )
    }

    /** True bila [latest] secara semantic version lebih tinggi dari [current]. */
    fun isNewerVersion(latest: String, current: String): Boolean {
        val l = parseSemVer(latest) ?: return false
        val c = parseSemVer(current) ?: return false
        return when {
            l.first != c.first -> l.first > c.first
            l.second != c.second -> l.second > c.second
            else -> l.third > c.third
        }
    }

    /** Hanya izinkan URL https:// pada host resmi GitHub. */
    fun isTrustedGitHubUrl(raw: String): Boolean = runCatching {
        val uri = java.net.URI(raw)
        val host = uri.host?.lowercase() ?: return@runCatching false
        uri.scheme.equals("https", ignoreCase = true) && (
            host == "github.com" ||
                host.endsWith(".github.com") ||
                host == "githubusercontent.com" ||
                host.endsWith(".githubusercontent.com")
            )
    }.getOrDefault(false)

    /** Parse JSON respons GitHub `/releases/latest`. */
    fun parseLatestReleaseJson(jsonText: String): ReleaseInfo? = runCatching {
        val obj = JSONObject(jsonText)
        val tag = obj.optString("tag_name", "").trim()
        val htmlUrl = obj.optString("html_url", RELEASES_URL).trim()
            .ifBlank { RELEASES_URL }
        if (tag.isEmpty()) return@runCatching null
        val assets = obj.optJSONArray("assets")
        var apkUrl: String? = null
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val name = asset.optString("name", "")
                val url = asset.optString("browser_download_url", "")
                if (name.endsWith(".apk", ignoreCase = true) && isTrustedGitHubUrl(url)) {
                    apkUrl = url
                    break
                }
            }
        }
        val notes = obj.optString("body", "").trim().take(600)
        ReleaseInfo(
            version = tag.removePrefix("v").removePrefix("V"),
            tagName = tag,
            htmlUrl = if (isTrustedGitHubUrl(htmlUrl)) htmlUrl else RELEASES_URL,
            apkDownloadUrl = apkUrl,
            notes = notes
        )
    }.getOrNull()

    /** Panggil API GitHub di thread IO untuk mengecek pembaruan. */
    fun checkLatest(currentVersion: String): UpdateCheckResult {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(LATEST_RELEASE_API).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10_000
                readTimeout = 10_000
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "WatchShutter/$currentVersion")
            }
            val code = conn.responseCode
            if (code == HttpURLConnection.HTTP_NOT_FOUND) {
                return UpdateCheckResult.Error("Belum ada rilis di GitHub.")
            }
            if (code !in 200..299) {
                return UpdateCheckResult.Error("HTTP $code")
            }
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val release = parseLatestReleaseJson(body)
                ?: return UpdateCheckResult.Error("Format respons rilis tidak valid.")
            if (isNewerVersion(release.tagName, currentVersion)) {
                UpdateCheckResult.UpdateAvailable(currentVersion, release)
            } else {
                UpdateCheckResult.UpToDate(currentVersion, release)
            }
        } catch (e: Exception) {
            UpdateCheckResult.Error(e.message ?: "Gagal menghubungi GitHub")
        } finally {
            conn?.disconnect()
        }
    }
}
