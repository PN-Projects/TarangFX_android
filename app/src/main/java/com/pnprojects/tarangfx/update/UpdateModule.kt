package com.pnprojects.tarangfx.update

import android.content.Context
import android.os.Build
import com.pnprojects.tarangfx.BuildConfig
import com.pnprojects.tarangfx.update.internal.AndroidApkInspector
import com.pnprojects.tarangfx.update.internal.DataStoreUpdatePrefs
import com.pnprojects.tarangfx.update.internal.DefaultAppUpdates
import com.pnprojects.tarangfx.update.internal.GitHubReleaseSource
import com.pnprojects.tarangfx.update.internal.InstallStatusBus
import com.pnprojects.tarangfx.update.internal.OkHttpApkDownloader
import com.pnprojects.tarangfx.update.internal.PackageInstallerGateway
import com.pnprojects.tarangfx.update.internal.ReleaseHostInterceptor
import com.pnprojects.tarangfx.update.internal.UpdateRuntime
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
internal object UpdateModule {

    @Provides
    @Singleton
    fun buildInfo(): AppBuildInfo =
        AppBuildInfo(BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE, BuildConfig.APPLICATION_ID, BuildConfig.RELEASES_REPO)

    @Provides
    @Singleton
    fun prefs(@ApplicationContext c: Context): UpdatePrefs = DataStoreUpdatePrefs(c)

    /**
     * SECURITY: the app's only HTTP client. No cookies, no cache, no auth token; HTTPS-only and
     * GitHub-only via a NETWORK interceptor (checked on every redirect hop); plaintext HTTP is
     * also forbidden app-wide by network_security_config.xml. No call timeout: a ~60 MB APK on a
     * slow link takes minutes, and the read timeout catches stalls.
     */
    @Provides
    @Singleton
    fun appUpdates(
        @ApplicationContext c: Context,
        build: AppBuildInfo,
        prefs: UpdatePrefs,
        bus: InstallStatusBus,
    ): AppUpdates {
        val client = OkHttpClient.Builder()
            .cookieJar(CookieJar.NO_COOKIES)
            .cache(null)
            .followRedirects(true)
            .followSslRedirects(false)
            .addNetworkInterceptor(ReleaseHostInterceptor())
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
        return DefaultAppUpdates(
            source = GitHubReleaseSource(client, build.releasesRepo, userAgent = "TarangFX-Android/${build.versionName}"),
            downloader = OkHttpApkDownloader(client),
            inspector = AndroidApkInspector(c.packageManager, c.packageName),
            installer = PackageInstallerGateway(c),
            bus = bus,
            prefs = prefs,
            build = build,
            abis = Build.SUPPORTED_ABIS.toList(),
            // App-private storage; never shared or world-readable.
            dir = File(c.filesDir, "updates"),
            runtime = UpdateRuntime(
                now = System::currentTimeMillis,
                io = Dispatchers.IO,
                default = Dispatchers.Default,
                scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            ),
        )
    }
}
