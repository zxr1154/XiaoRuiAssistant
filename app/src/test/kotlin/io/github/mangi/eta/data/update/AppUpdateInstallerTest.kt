package io.github.mangi.eta.data.update

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdateInstallerTest {
    @Test fun `allows authenticated HTTPS release CDN redirects`() {
        val url = "https://release-assets.githubusercontent.com/github-production-release-asset/123?sig=example"
        assertTrue(AppUpdateInstaller.isTrustedRedirect(url.toHttpUrl()))
    }

    @Test fun `rejects weaker or unexpected release redirects`() {
        val redirects = listOf(
            "http://release-assets.githubusercontent.com/file.apk",
            "https://release-assets.githubusercontent.com:444/file.apk",
            "https://user:secret@release-assets.githubusercontent.com/file.apk",
            "https://release-assets.githubusercontent.com/file.apk#extra",
            "https://release-assets.githubusercontent.com.example.org/file.apk",
            "https://github.com/other/XiaoRuiAssistant/releases/download/v4.0.1/XiaoRuiAssistant-v4.0.1.apk",
        )
        for (url in redirects) assertFalse(url, AppUpdateInstaller.isTrustedRedirect(url.toHttpUrl()))
    }
}
