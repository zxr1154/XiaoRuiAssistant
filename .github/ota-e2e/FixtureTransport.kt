package io.github.mangi.eta.data.update

import io.github.mangi.eta.BuildConfig
import java.io.IOException
import okhttp3.Interceptor
import okhttp3.Response

/** Network substitution for the isolated emulator build. */
internal object OtaEmulatorHttpFixture : Interceptor {
    private val fixtureHosts = setOf("api.github.com", "github.com", "release-assets.githubusercontent.com")

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (!BuildConfig.DEBUG) return chain.proceed(request)
        val original = request.url
        if (!original.isHttps || request.method != "GET" || original.host !in fixtureHosts) {
            throw IOException("Unexpected emulator OTA fixture request")
        }
        val fixtureUrl = original.newBuilder().scheme("http").host("10.0.2.2").port(17751).build()
        val redirected = request.newBuilder().url(fixtureUrl).header("X-Xiaorui-Ota-Host", original.host).build()
        return chain.proceed(redirected).newBuilder().request(request).build()
    }
}
