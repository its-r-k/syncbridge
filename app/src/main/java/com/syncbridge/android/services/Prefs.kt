package com.syncbridge.android.services

import android.content.Context
import com.syncbridge.android.core.SyncBridgeClient

/** Remembers the last PC so the app can reconnect by itself. */
class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("syncbridge", Context.MODE_PRIVATE)

    val lastHost: String get() = sp.getString("host", "") ?: ""
    val lastPort: Int get() = sp.getInt("port", SyncBridgeClient.DEFAULT_PORT)
    val lastName: String get() = sp.getString("name", "") ?: ""
    val pin: String get() = sp.getString("pin", "") ?: ""

    fun saveLastPc(host: String, port: Int, pin: String, name: String) {
        sp.edit().putString("host", host).putInt("port", port)
            .putString("pin", pin).putString("name", name).apply()
    }
}
