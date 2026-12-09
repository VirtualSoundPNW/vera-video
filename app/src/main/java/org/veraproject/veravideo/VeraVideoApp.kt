package org.veraproject.veravideo

import android.app.Application
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import androidx.work.WorkManager
import dagger.Lazy
import dagger.hilt.android.HiltAndroidApp
import okhttp3.OkHttpClient
import org.veraproject.veravideo.sync.SyncScheduler
import javax.inject.Inject

@HiltAndroidApp
class VeraVideoApp : Application(), Configuration.Provider, SingletonImageLoader.Factory {

    @Inject lateinit var workerFactory: HiltWorkerFactory

    @Inject lateinit var syncScheduler: SyncScheduler

    /** Lazy: thumbnails are not the first thing launch needs. */
    @Inject lateinit var okHttpClient: Lazy<OkHttpClient>

    /**
     * Thumbnails go through the app's OkHttpClient rather than one Coil would
     * build for itself, so the app keeps one connection pool and dispatcher.
     */
    override fun newImageLoader(context: PlatformContext): ImageLoader =
        ImageLoader.Builder(context)
            .components { add(OkHttpNetworkFetcherFactory(callFactory = { okHttpClient.get() })) }
            .build()

    /**
     * Supplies WorkManager with Hilt's factory so workers can be injected.
     * The manifest removes WorkManager's default initializer to make room for
     * this; the two must stay in step.
     */
    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(workerFactory)
            .build()

    override fun onCreate() {
        super.onCreate()
        WorkManager.initialize(this, workManagerConfiguration)
        syncScheduler.schedulePeriodicSync()
    }
}
