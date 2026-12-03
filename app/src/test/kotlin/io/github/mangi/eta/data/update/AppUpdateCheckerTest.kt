package io.github.mangi.eta.data.update

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdateCheckerTest {

    @Test
    fun newerPatchVersionIsNewer() {
        assertTrue(AppUpdateChecker.isNewer("3.0.7", "3.0.6"))
    }

    @Test
    fun sameVersionIsNotNewer() {
        assertFalse(AppUpdateChecker.isNewer("3.0.6", "3.0.6"))
    }

    @Test
    fun olderVersionIsNotNewer() {
        assertFalse(AppUpdateChecker.isNewer("3.0.5", "3.0.6"))
    }

    @Test
    fun missingSegmentsCountAsZero() {
        assertTrue(AppUpdateChecker.isNewer("3.1", "3.0.9"))
        assertFalse(AppUpdateChecker.isNewer("3.0", "3.0.1"))
    }

    @Test
    fun vPrefixIsIgnored() {
        assertTrue(AppUpdateChecker.isNewer("v3.1.0", "3.0.6"))
        assertFalse(AppUpdateChecker.isNewer("v3.0.6", "3.0.6"))
    }

    @Test
    fun debugSuffixIsIgnored() {
        assertFalse(AppUpdateChecker.isNewer("3.0.6", "3.0.6-debug"))
        assertTrue(AppUpdateChecker.isNewer("3.0.10", "3.0.9-debug"))
    }

    @Test
    fun buildMetadataIsIgnored() {
        assertFalse(AppUpdateChecker.isNewer("3.0.6", "3.0.6+a1b2c3d"))
        assertFalse(AppUpdateChecker.isNewer("3.0.6", "3.0.6-debug+a1b2c3d"))
        assertTrue(AppUpdateChecker.isNewer("3.0.7", "3.0.6+a1b2c3d"))
    }

    @Test
    fun debugVersionComparisonIgnoresBothBuildSuffixes() {
        assertFalse(AppUpdateChecker.isNewer("4.0.0-debug", "4.0.0-debug+1a38ad7"))
        assertFalse(AppUpdateChecker.isNewer("4.0.9-debug+abcdef1", "4.0.10-debug"))
        assertTrue(AppUpdateChecker.isNewer("4.0.10-debug+abcdef1", "4.0.9-debug"))
    }

    @Test
    fun debugUsesTheHighestPublishedVersionWithAMatchingDebugApk() {
        val older = "4.0.9-debug"
        val newest = "v4.0.10-debug+abcdef1"
        val releases = JSONArray()
            .put(release("6.0.0-debug", asset("6.0.0-debug", "XiaoRuiAssistant-v6.0.0-debug.apk"), draft = true))
            .put(release(older, asset(older, "XiaoRuiAssistant-v4.0.9-debug.apk")))
            .put(release("7.0.0", asset("7.0.0", "XiaoRuiAssistant-v7.0.0.apk")))
            .put(release("5.0.0-debug", asset("5.0.0-debug", "XiaoRuiAssistant-v5.0.0.apk")))
            .put(release("8.0.0-beta", asset("8.0.0-beta", "XiaoRuiAssistant-v8.0.0-debug.apk"), prerelease = true))
            .put(release(newest, asset(newest, "XiaoRuiAssistant-v4.0.10-debug+abcdef1.apk")))
        assertEquals("4.0.10-debug+abcdef1", AppUpdateChecker.selectDebugRelease(releases)?.version)
    }

    @Test
    fun publishedUnprefixedDebugTagAcceptsADashInTheAssetAndReadsItsDigest() {
        val tag = "4.0.0-debug"
        val name = "XiaoRuiAssistant-v4.0.0-debug-1a38ad7.apk"
        val download = "$project/releases/download/$tag/$name"
        val data = release(tag, asset(tag, name, digest = "sha256:" + "A".repeat(64)))
        val result = AppUpdateChecker.parseRelease(data, debugBuild = true)
        assertEquals(AppLatestRelease(tag, "$project/releases/tag/$tag", AppUpdateAsset(download, 4321, "a".repeat(64))), result)
        assertTrue(AppUpdateChecker.isTrustedAssetUrl(download.toHttpUrl()))
    }

    @Test
    fun stableOfferNeverUsesTheDebugApkEvenWhenItComesFirst() {
        val tag = "v4.1.0"
        val debug = asset(tag, "XiaoRuiAssistant-v4.1.0-debug+abcdef1.apk")
        val stable = asset(tag, "XiaoRuiAssistant-v4.1.0+abcdef1.apk")
        assertEquals(
            stable.getString("browser_download_url"),
            AppUpdateChecker.parseRelease(release(tag, debug, stable), debugBuild = false)?.asset?.url,
        )
        assertEquals(AppLatestRelease("4.1.0", "$project/releases/tag/$tag"),
            AppUpdateChecker.parseRelease(release(tag, debug), debugBuild = false))
        assertNull(AppUpdateChecker.parseRelease(release(tag, debug), debugBuild = true))
    }

    @Test
    fun ignoresReleaseAndDownloadUrlsOutsideThePinnedProjectOrTag() {
        val tag = "4.0.0-debug"
        val name = "XiaoRuiAssistant-v4.0.0-debug.apk"
        val download = "$project/releases/download/$tag/$name"
        val wrongReleaseUrls = listOf(
            "https://github.com/other/XiaoRuiAssistant/releases/tag/$tag",
            "$project/releases/tag/4.0.1-debug",
            "$project/releases/tag/$tag?next=elsewhere",
        )
        for (url in wrongReleaseUrls) {
            assertNull(AppUpdateChecker.parseRelease(release(tag, asset(tag, name), url = url), debugBuild = true))
        }
        val wrongAssetUrls = listOf(
            download.replace("github.com", "github.com.example.org"),
            download.replace("https://", "http://"),
            download.replace("github.com", "someone@github.com"),
            download.replace("github.com", "github.com:444"),
            download.replace("zxr1154", "elsewhere"),
            "$download#fragment",
            "$download?query=other",
            "${download}x",
        )
        for (url in wrongAssetUrls) {
            assertFalse(AppUpdateChecker.isTrustedAssetUrl(url.toHttpUrl()))
            assertNull(AppUpdateChecker.parseRelease(release(tag, asset(tag, name, url = url)), debugBuild = true))
        }
        val differentTag = "$project/releases/download/4.0.1-debug/$name"
        assertFalse(AppUpdateChecker.isTrustedAssetUrl(differentTag.toHttpUrl()))
        assertNull(AppUpdateChecker.parseRelease(release(tag, asset(tag, name, url = differentTag)), debugBuild = true))
        assertNull(AppUpdateChecker.parseRelease(release(tag, asset(tag, "XiaoRuiAssistant-v4.0.1-debug.apk")), debugBuild = true))
    }

    @Test
    fun missingDigestIsAcceptedButMalformedDigestsAndUnusableAssetsAreRejected() {
        val tag = "v4.0.0-debug"
        val name = "XiaoRuiAssistant-v4.0.0-debug.apk"
        val result = AppUpdateChecker.parseRelease(release(tag, asset(tag, name)), debugBuild = true)
        assertEquals(AppUpdateAsset("$project/releases/download/$tag/$name", 4321, null), result?.asset)
        val badDigest = release(tag, asset(tag, name, digest = "sha256:bad"))
        val emptyAsset = release(tag, asset(tag, name).put("size", 0))
        val failedUpload = release(tag, asset(tag, name).put("state", "starter"))
        for (invalid in listOf(badDigest, emptyAsset, failedUpload)) {
            assertNull(AppUpdateChecker.parseRelease(invalid, debugBuild = true))
        }
    }

    private fun release(
        tag: String,
        vararg assets: JSONObject,
        draft: Boolean = false,
        prerelease: Boolean = tag.contains("-debug"),
        url: String = "$project/releases/tag/$tag",
    ): JSONObject = JSONObject()
        .put("tag_name", tag)
        .put("html_url", url)
        .put("draft", draft)
        .put("prerelease", prerelease)
        .put("assets", JSONArray(assets.toList()))

    private fun asset(
        tag: String,
        name: String,
        digest: String? = null,
        url: String = "$project/releases/download/$tag/$name",
    ): JSONObject = JSONObject()
        .put("name", name)
        .put("browser_download_url", url)
        .put("size", 4321)
        .put("digest", digest ?: JSONObject.NULL)

    private val project = "https://github.com/zxr1154/XiaoRuiAssistant"
}
