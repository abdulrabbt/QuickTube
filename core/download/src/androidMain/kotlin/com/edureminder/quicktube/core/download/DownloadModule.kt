package com.edureminder.quicktube.core.download

import org.koin.android.ext.koin.androidContext
import org.koin.dsl.module

actual val downloadModule: org.koin.core.module.Module = module {
    single { NetworkMonitor(androidContext()) }
    single { DownloadNotifier(androidContext(), get(), get()) }
    // Local "Video → MP3" tool: the converter and the service-backed state the screen follows.
    single { LocalAudioConverter(androidContext(), get()) }
    single { VideoToMp3Controller(androidContext()) }
    single<DownloadManager> { DownloadEngine(androidContext(), get(), get(), get(), get(), get(), get(), get(), get(), getOrNull()) }
}
