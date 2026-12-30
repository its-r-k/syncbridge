package com.syncbridge.android

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager

class SyncBridgeApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        val channel = NotificationChannel(
            CHANNEL_ID, "SyncBridge connection", NotificationManager.IMPORTANCE_LOW
        ).apply { description = "Keeps the link to your PC open" }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    companion object {
        const val CHANNEL_ID = "syncbridge_channel"
    }
}
