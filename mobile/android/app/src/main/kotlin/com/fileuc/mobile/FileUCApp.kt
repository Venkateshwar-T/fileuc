package com.fileuc.mobile

import android.app.Application
import com.fileuc.mobile.notifications.NotifyHelper
import com.fileuc.mobile.sync.SyncClient
import com.fileuc.mobile.ui.ThemeStore

class FileUCApp : Application() {
    val syncClient: SyncClient by lazy { SyncClient(applicationContext) }

    override fun onCreate() {
        super.onCreate()
        // Prevent transient NXDOMAIN on newly created trycloudflare.com subdomains from poisoning DNS cache.
        runCatching { java.security.Security.setProperty("networkaddress.cache.negative.ttl", "0") }
        val isSyncProcess = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P &&
            getProcessName().endsWith(":sync")
        if (!isSyncProcess) {
            ThemeStore.getMode(this)
            NotifyHelper.ensureChannels(this)
        }
    }

    fun onUiStarted() {
        syncClient.acquireBind()
    }

    fun onUiStopped() {
        syncClient.releaseBind()
    }
}
