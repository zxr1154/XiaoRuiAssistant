package io.github.mangi.eta.data.update

import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

internal object AppUpdateInstaller {
    private const val APK_TYPE = "application/vnd.android.package-archive"
    private const val FILE_PREFIX = "xiaorui-update-"
    private const val MAX_UPDATE_BYTES = 256L * 1024 * 1024
    private const val MAX_REDIRECTS = 4
    private val githubAssetHosts = setOf(
        "release-assets.githubusercontent.com",
        "objects.githubusercontent.com",
        "github-releases.githubusercontent.com",
    )
    private val sha256Pattern = Regex("[0-9a-fA-F]{64}")
    private val downloadLock = Mutex()
    private val client = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.MINUTES)
        .build()

    /** Progress is reported on the IO dispatcher. 100 means the APK passed all checks. */
    suspend fun download(context: Context, asset: AppUpdateAsset, onProgress: (Int) -> Unit): File =
        downloadLock.withLock {
            var saved: File? = null
            try {
                withContext(Dispatchers.IO) {
                    val url = asset.url.toHttpUrlOrNull()?.takeIf(AppUpdateChecker::isTrustedAssetUrl)
                        ?: fail("更新 APK 的下载地址无效")
                    if (asset.size !in 1L..MAX_UPDATE_BYTES) fail("更新 APK 大小超出允许范围")
                    val sha256 = asset.sha256?.also {
                        if (!sha256Pattern.matches(it)) fail("更新 APK 的 SHA-256 格式无效")
                    }
                    val verifiedDir = verifiedDirectory(context)
                    val stagingDir = File(verifiedDir.parentFile, "staging")
                    prepareCache(stagingDir, verifiedDir)
                    val partial = File.createTempFile(FILE_PREFIX, ".apk", stagingDir)
                    try {
                        onProgress(0)
                        downloadTo(url, asset.size, sha256, partial, onProgress)
                        verifyArchive(context, partial)
                        ensureActive()
                        val verified = File(verifiedDir, partial.name)
                        if (verified.exists() || !partial.renameTo(verified)) fail("无法保存已验证的更新 APK")
                        saved = verified
                        onProgress(100)
                        verified
                    } finally {
                        partial.delete()
                    }
                }
            } catch (error: Throwable) {
                saved?.delete()
                throw error
            }
        }

    fun canInstall(context: Context): Boolean = context.packageManager.canRequestPackageInstalls()

    fun unknownSourcesIntent(context: Context): Intent = Intent(
        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
        Uri.fromParts("package", context.packageName, null),
    )

    /** Only files published to the private, verified cache are eligible for installer handoff. */
    suspend fun launchInstaller(context: Context, file: File) {
        val verified = withContext(Dispatchers.IO) {
            val cached = file.canonicalFile
            if (cached.parentFile != verifiedDirectory(context).canonicalFile ||
                !isUpdateApk(cached) || cached.length() !in 1L..MAX_UPDATE_BYTES
            ) {
                fail("已验证的更新 APK 不在缓存中，请重新下载")
            }
            verifyArchive(context, cached)
            cached
        }
        if (!canInstall(context)) fail("请先允许小瑞助手安装更新")
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", verified)
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, APK_TYPE)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            .apply { clipData = ClipData.newRawUri("XiaoRuiAssistant update", uri) }
        val flags = PackageManager.ResolveInfoFlags.of(
            (PackageManager.MATCH_SYSTEM_ONLY or PackageManager.MATCH_DEFAULT_ONLY).toLong(),
        )
        val installer = context.packageManager.queryIntentActivities(intent, flags)
            .firstOrNull()?.activityInfo ?: fail("找不到系统安装程序")
        context.startActivity(intent.setComponent(ComponentName(installer.packageName, installer.name)))
    }

    private suspend fun downloadTo(
        initial: HttpUrl,
        size: Long,
        sha256: String?,
        file: File,
        onProgress: (Int) -> Unit,
    ) {
        var url = initial
        repeat(MAX_REDIRECTS + 1) {
            val destination = downloadStep(url, size, sha256, file, onProgress) ?: return
            if (!isTrustedRedirect(destination) || (destination.host == initial.host && destination != initial)) {
                fail("更新 APK 被重定向到不受信任的地址")
            }
            url = destination
        }
        fail("更新 APK 的下载重定向次数过多")
    }

    private suspend fun downloadStep(
        url: HttpUrl,
        size: Long,
        sha256: String?,
        file: File,
        onProgress: (Int) -> Unit,
    ): HttpUrl? = suspendCancellableCoroutine { continuation ->
        val request = Request.Builder().url(url).header("Accept-Encoding", "identity").build()
        val call = client.newCall(request)
        // Keep the cancellation hook registered while both connecting and writing the response.
        continuation.invokeOnCancellation { call.cancel() }
        try {
            continuation.context.ensureActive()
            val destination = call.execute().use { response ->
                when (response.code) {
                    301, 302, 303, 307, 308 -> response.header("Location")?.let(url::resolve)
                        ?: fail("更新 APK 的下载重定向地址无效")
                    200 -> {
                        transfer(response, size, sha256, file) { progress ->
                            continuation.context.ensureActive()
                            onProgress(progress)
                        }
                        null
                    }
                    else -> fail("更新 APK 下载失败（HTTP ${response.code}）")
                }
            }
            continuation.resume(destination)
        } catch (cancelled: CancellationException) {
            continuation.cancel(cancelled)
        } catch (error: Exception) {
            if (continuation.isActive) {
                continuation.resumeWithException(
                    if (error is UpdateException) error else UpdateException("更新 APK 下载失败，请重试", error),
                )
            }
        }
    }

    private fun transfer(response: Response, size: Long, sha256: String?, file: File, onProgress: (Int) -> Unit) {
        val contentLength = response.body.contentLength()
        if (contentLength >= 0 && contentLength != size) fail("更新 APK 大小与发布记录不符")
        val digest = sha256?.let { MessageDigest.getInstance("SHA-256") }
        var downloaded = 0L
        var lastProgress = 0
        file.outputStream().buffered().use { output ->
            response.body.byteStream().use { input ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    downloaded += count
                    if (downloaded > size) fail("更新 APK 大小与发布记录不符")
                    digest?.update(buffer, 0, count)
                    output.write(buffer, 0, count)
                    val progress = (downloaded * 99 / size).toInt()
                    if (progress != lastProgress) {
                        lastProgress = progress
                        onProgress(progress)
                    }
                }
            }
        }
        if (downloaded != size) fail("更新 APK 大小与发布记录不符")
        if (digest != null && !digest.digest().toHexString().equals(sha256, ignoreCase = true)) {
            fail("更新 APK 的 SHA-256 校验失败")
        }
    }

    private fun verifyArchive(context: Context, file: File) {
        val flags = PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
        val manager = context.packageManager
        val archive = manager.getPackageArchiveInfo(file.absolutePath, flags) ?: fail("无法验证更新 APK")
        if (archive.packageName != context.packageName) fail("更新 APK 的应用包名不匹配")
        val installed = manager.getPackageInfo(context.packageName, flags)
        if (archive.longVersionCode <= installed.longVersionCode) fail("更新 APK 的版本编号未高于已安装版本")
        val archiveSigners = archive.signingInfo?.apkContentsSigners.orEmpty().toSet()
        val installedSigners = installed.signingInfo?.apkContentsSigners.orEmpty().toSet()
        if (archiveSigners.isEmpty() || archiveSigners != installedSigners) {
            fail("更新 APK 的签名与已安装版本不匹配")
        }
    }

    private fun verifiedDirectory(context: Context): File = File(context.cacheDir, "app_updates/verified")

    private fun isUpdateApk(file: File): Boolean =
        file.isFile && file.name.startsWith(FILE_PREFIX) && file.extension == "apk"

    private fun prepareCache(staging: File, verified: File) {
        for (directory in listOf(staging, verified)) {
            if (!directory.mkdirs() && !directory.isDirectory) fail("无法准备更新下载缓存")
        }
        staging.listFiles()?.filter(::isUpdateApk)?.forEach { it.delete() }
        // Retain one previously verified APK so an open installer may still read it.
        verified.listFiles()?.filter(::isUpdateApk)?.sortedByDescending(File::lastModified)
            ?.drop(1)?.forEach { it.delete() }
    }

    internal fun isTrustedRedirect(url: HttpUrl): Boolean =
        url.isHttps && url.port == 443 && url.username.isEmpty() && url.password.isEmpty() &&
            url.fragment == null && (url.host in githubAssetHosts || AppUpdateChecker.isTrustedAssetUrl(url))

    private fun fail(message: String): Nothing = throw UpdateException(message)

    private class UpdateException(message: String, cause: Throwable? = null) : IOException(message, cause)
}
