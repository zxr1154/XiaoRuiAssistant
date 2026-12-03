package io.github.mangi.eta.data.update

import io.github.mangi.eta.R
import io.github.mangi.eta.core.AppStrings
import java.io.IOException
import java.util.concurrent.TimeUnit
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

internal data class AppUpdateAsset(
    val url: String,
    val size: Long,
    val sha256: String?,
)

/** GitHub 最新 Release 信息，[version] 已去掉 tag 的 v 前缀。 */
internal data class AppLatestRelease(
    val version: String,
    val url: String,
    val asset: AppUpdateAsset? = null,
)

/** 按安装包的构建类型读取发布版本，版本比较忽略构建后缀和 CI 提交号。 */
internal object AppUpdateChecker {

    fun fetchLatest(debugBuild: Boolean): AppLatestRelease? {
        if (!debugBuild) {
            val release = fetchJson("$RELEASES_URL/latest", ::JSONObject) ?: return null
            return parseRelease(release, debugBuild = false)
        }

        var latest: AppLatestRelease? = null
        var page = 1
        while (true) {
            val releases = fetchJson("$RELEASES_URL?per_page=$PAGE_SIZE&page=$page", ::JSONArray) ?: return latest
            val candidate = selectDebugRelease(releases)
            if (candidate != null && (latest == null || isNewer(candidate.version, latest.version))) {
                latest = candidate
            }
            if (releases.length() < PAGE_SIZE) return latest
            page++
        }
    }

    internal fun selectDebugRelease(releases: JSONArray): AppLatestRelease? =
        (0 until releases.length())
            .mapNotNull { releases.optJSONObject(it)?.let { release -> parseRelease(release, debugBuild = true) } }
            .maxWithOrNull { first, second -> compareVersions(first.version, second.version) }

    internal fun parseRelease(json: JSONObject, debugBuild: Boolean): AppLatestRelease? {
        if (json.optBoolean("draft") || json.optBoolean("prerelease") != debugBuild) return null
        val tag = json.optString("tag_name").trim()
        val (version, channel) = releaseTag.matchEntire(tag)?.destructured ?: return null
        if (channel.isNotEmpty() != debugBuild) return null
        val url = validatedProjectUrl(json.optString("html_url"), listOf("releases", "tag", tag)) ?: return null
        val assets = json.optJSONArray("assets")
        val asset = (0 until (assets?.length() ?: 0)).firstNotNullOfOrNull { index ->
            assets?.optJSONObject(index)?.let { parseAsset(it, tag, version, debugBuild) }
        }
        if (debugBuild && asset == null) return null
        return AppLatestRelease(tag.removePrefix("v"), url, asset)
    }

    private fun parseAsset(json: JSONObject, tag: String, version: String, debugBuild: Boolean): AppUpdateAsset? {
        val name = json.optString("name")
        if (!matchesApkName(name, version, debugBuild)) return null
        if (json.optString("state", "uploaded") != "uploaded") return null
        val size = when (val value = json.opt("size")) {
            is Int -> value.toLong()
            is Long -> value
            else -> return null
        }
        if (size <= 0) return null
        val url = validatedProjectUrl(json.optString("browser_download_url"), listOf("releases", "download", tag, name))
            ?: return null
        val sha256 = if (json.isNull("digest")) null else {
            assetDigest.matchEntire(json.optString("digest"))?.groupValues?.get(1)?.lowercase()
                ?: return null
        }
        return AppUpdateAsset(url, size, sha256)
    }

    private fun validatedProjectUrl(value: String, suffix: List<String>): String? {
        val url = value.toHttpUrlOrNull() ?: return null
        if (!isGitHubProjectUrl(url) || url.pathSegments != projectPath + suffix) return null
        return url.toString()
    }

    internal fun isTrustedAssetUrl(url: HttpUrl): Boolean {
        if (!isGitHubProjectUrl(url)) return false
        val path = url.pathSegments
        if (path.size != 6 || path[2] != "releases" || path[3] != "download") return false
        val (version, channel) = releaseTag.matchEntire(path[4])?.destructured ?: return false
        return matchesApkName(path[5], version, debugBuild = channel.isNotEmpty())
    }

    private fun matchesApkName(name: String, version: String, debugBuild: Boolean): Boolean {
        val (assetVersion, channel) = apkName.matchEntire(name)?.destructured ?: return false
        return assetVersion == version && (channel.isNotEmpty() == debugBuild)
    }

    private fun isGitHubProjectUrl(url: HttpUrl): Boolean =
        url.scheme == "https" && url.host == "github.com" && url.port == 443 &&
            url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null &&
            url.pathSegments.take(2) == projectPath

    private fun <T> fetchJson(url: String, parse: (String) -> T): T? {
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", USER_AGENT)
            .build()
        client.newCall(request).execute().use { response ->
            if (response.code == 404) return null
            if (!response.isSuccessful) {
                throw IOException(
                    AppStrings.get(
                        R.string.update_err_github_release_http,
                        "GitHub Release 请求失败（HTTP %1\$d）",
                        response.code,
                    ),
                )
            }
            return try {
                parse(response.body.string())
            } catch (failure: JSONException) {
                throw IOException(
                    AppStrings.get(
                        R.string.update_err_github_release_invalid_json,
                        "GitHub Release 响应不是有效 JSON",
                    ),
                    failure,
                )
            }
        }
    }

    fun isNewer(latest: String, current: String): Boolean = compareVersions(latest, current) > 0

    private fun compareVersions(latest: String, current: String): Int {
        val latestParts = latest.removePrefix("v").substringBefore('+').substringBefore('-').split('.')
        val currentParts = current.removePrefix("v").substringBefore('+').substringBefore('-').split('.')
        for (index in 0 until maxOf(latestParts.size, currentParts.size)) {
            val latestPart = latestParts.getOrNull(index) ?: "0"
            val currentPart = currentParts.getOrNull(index) ?: "0"
            val compared = if (latestPart.all { it in '0'..'9' } && currentPart.all { it in '0'..'9' }) {
                val left = latestPart.trimStart('0')
                val right = currentPart.trimStart('0')
                left.length.compareTo(right.length).takeIf { it != 0 } ?: left.compareTo(right)
            } else {
                latestPart.compareTo(currentPart)
            }
            if (compared != 0) return compared
        }
        return 0
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .followRedirects(false)
        .build()

    private const val REPOSITORY = "zxr1154/XiaoRuiAssistant"
    private const val RELEASES_URL = "https://api.github.com/repos/$REPOSITORY/releases"
    private const val PAGE_SIZE = 100
    private const val USER_AGENT = "XiaoRuiAssistant-Update-Checker"
    private const val VERSION_PART = "(?:0|[1-9][0-9]*)"
    private const val CORE_VERSION = """$VERSION_PART\.$VERSION_PART\.$VERSION_PART"""
    private const val COMMIT = "[0-9a-fA-F]{7,40}"
    private val projectPath = REPOSITORY.split('/')
    private val releaseTag = Regex("""v?($CORE_VERSION)(-debug)?(?:\+$COMMIT)?""")
    private val apkName = Regex("""XiaoRuiAssistant-v($CORE_VERSION)(-debug)?(?:[+-]$COMMIT)?\.apk""")
    private val assetDigest = Regex("sha256:([0-9a-fA-F]{64})")
}
