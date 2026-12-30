package com.syncbridge.android.core

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.util.Log

/**
 * Finds SyncBridge PCs on the same Wi-Fi using Android NSD (mDNS / DNS-SD).
 * The PC companion advertises "_syncbridge._tcp".
 */
class DeviceDiscovery(private val context: Context) {

    private val TAG = "DeviceDiscovery"
    private val SERVICE_TYPE = "_syncbridge._tcp."

    private val nsdManager = context.getSystemService(Context.NSD_SERVICE) as NsdManager
    private var multicastLock: WifiManager.MulticastLock? = null
    private var running = false
    private var resolving = false
    private val pending = ArrayDeque<NsdServiceInfo>()

    data class DiscoveredHost(val name: String, val host: String, val port: Int)

    var onDeviceFound: ((DiscoveredHost) -> Unit)? = null

    private val discoveryListener = object : NsdManager.DiscoveryListener {
        override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
            Log.e(TAG, "Discovery start failed: $errorCode")
            running = false
        }
        override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
            Log.e(TAG, "Discovery stop failed: $errorCode")
        }
        override fun onDiscoveryStarted(serviceType: String) {
            Log.d(TAG, "Discovery started")
        }
        override fun onDiscoveryStopped(serviceType: String) {
            Log.d(TAG, "Discovery stopped")
        }
        override fun onServiceFound(serviceInfo: NsdServiceInfo) {
            synchronized(pending) { pending.addLast(serviceInfo) }
            resolveNext()
        }
        override fun onServiceLost(serviceInfo: NsdServiceInfo) {
            SyncState.removeDiscovered(serviceInfo.serviceName)
        }
    }

    // NsdManager can resolve only one service at a time, so queue them.
    @Suppress("DEPRECATION")
    private fun resolveNext() {
        val next = synchronized(pending) {
            if (resolving || pending.isEmpty()) return
            resolving = true
            pending.removeFirst()
        }
        nsdManager.resolveService(next, object : NsdManager.ResolveListener {
            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "Resolve failed: $errorCode")
                resolving = false
                resolveNext()
            }
            override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                resolving = false
                val addr = serviceInfo.host?.hostAddress
                if (addr != null) {
                    val host = DiscoveredHost(serviceInfo.serviceName, addr, serviceInfo.port)
                    SyncState.addDiscovered(host.name, "${host.host}:${host.port}")
                    onDeviceFound?.invoke(host)
                }
                resolveNext()
            }
        })
    }

    fun startDiscovery() {
        if (running) return
        try {
            val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            multicastLock = wifi.createMulticastLock("syncbridge").apply {
                setReferenceCounted(false); acquire()
            }
            nsdManager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discoveryListener)
            running = true
        } catch (e: Exception) {
            Log.e(TAG, "Start discovery error: ${e.message}")
        }
    }

    fun stopDiscovery() {
        if (!running) return
        running = false
        try { nsdManager.stopServiceDiscovery(discoveryListener) } catch (e: Exception) {
            Log.w(TAG, "Stop discovery error: ${e.message}")
        }
        try { multicastLock?.release() } catch (_: Exception) {}
        multicastLock = null
    }
}
