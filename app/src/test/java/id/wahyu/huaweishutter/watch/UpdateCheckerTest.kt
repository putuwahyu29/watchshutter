package id.wahyu.huaweishutter.watch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateCheckerTest {

    @Test
    fun parseSemVerHandlesCommonFormats() {
        assertEquals(Triple(1, 0, 0), UpdateChecker.parseSemVer("1.0.0"))
        assertEquals(Triple(1, 2, 3), UpdateChecker.parseSemVer("v1.2.3"))
        assertEquals(Triple(2, 0, 1), UpdateChecker.parseSemVer("V2.0.1-beta.1"))
        assertEquals(Triple(1, 4, 0), UpdateChecker.parseSemVer("1.4"))
        assertNull(UpdateChecker.parseSemVer(""))
        assertNull(UpdateChecker.parseSemVer("invalid"))
        assertNull(UpdateChecker.parseSemVer("1.2.3.4"))
    }

    @Test
    fun isNewerVersionComparesCorrectly() {
        assertTrue(UpdateChecker.isNewerVersion("v1.0.1", "1.0.0"))
        assertTrue(UpdateChecker.isNewerVersion("v1.1.0", "1.0.9"))
        assertTrue(UpdateChecker.isNewerVersion("v2.0.0", "1.9.9"))
        assertFalse(UpdateChecker.isNewerVersion("v1.0.0", "1.0.0"))
        assertFalse(UpdateChecker.isNewerVersion("v1.0.0", "1.0.1"))
        assertFalse(UpdateChecker.isNewerVersion("v0.9.9", "1.0.0"))
        assertFalse(UpdateChecker.isNewerVersion("bad", "1.0.0"))
    }

    @Test
    fun parseLatestReleaseJsonExtractsApkAsset() {
        val json = """
            {
              "tag_name": "v1.1.0",
              "html_url": "https://github.com/putuwahyu29/watchshutter/releases/tag/v1.1.0",
              "body": "Perbaikan koneksi Bluetooth",
              "assets": [
                {
                  "name": "watchshutter-v1.1.0-universal-release.apk",
                  "browser_download_url": "https://github.com/putuwahyu29/watchshutter/releases/download/v1.1.0/watchshutter-v1.1.0-universal-release.apk"
                }
              ]
            }
        """.trimIndent()
        val info = UpdateChecker.parseLatestReleaseJson(json)!!
        assertEquals("1.1.0", info.version)
        assertEquals("v1.1.0", info.tagName)
        assertEquals("Perbaikan koneksi Bluetooth", info.notes)
        assertEquals(
            "https://github.com/putuwahyu29/watchshutter/releases/download/v1.1.0/watchshutter-v1.1.0-universal-release.apk",
            info.preferredUrl
        )
    }

    @Test
    fun parseLatestReleaseJsonFallsBackToHtmlUrlWhenNoApkAsset() {
        val json = """
            {
              "tag_name": "v1.0.0",
              "html_url": "https://github.com/putuwahyu29/watchshutter/releases/tag/v1.0.0",
              "assets": []
            }
        """.trimIndent()
        val info = UpdateChecker.parseLatestReleaseJson(json)!!
        assertNull(info.apkDownloadUrl)
        assertEquals(info.htmlUrl, info.preferredUrl)
    }

    @Test
    fun rejectsUntrustedDownloadHosts() {
        assertTrue(UpdateChecker.isTrustedGitHubUrl("https://github.com/putuwahyu29/watchshutter/releases"))
        assertTrue(UpdateChecker.isTrustedGitHubUrl("https://objects.githubusercontent.com/file.apk"))
        assertFalse(UpdateChecker.isTrustedGitHubUrl("http://github.com/putuwahyu29/watchshutter/releases"))
        assertFalse(UpdateChecker.isTrustedGitHubUrl("https://evil.example.com/app.apk"))
        val json = """
            {
              "tag_name": "v2.0.0",
              "html_url": "https://evil.example.com/release",
              "assets": [
                {
                  "name": "WatchShutter.apk",
                  "browser_download_url": "https://evil.example.com/WatchShutter.apk"
                }
              ]
            }
        """.trimIndent()
        val info = UpdateChecker.parseLatestReleaseJson(json)!!
        assertNull(info.apkDownloadUrl)
        assertEquals(UpdateChecker.RELEASES_URL, info.htmlUrl)
    }
}
