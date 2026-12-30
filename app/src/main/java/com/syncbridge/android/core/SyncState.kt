package com.syncbridge.android.core

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/** App-wide state shared by the foreground service and the UI. */
object SyncState {
    enum class Status { Idle, Searching, Connecting, Connected, Failed }

    data class Connection(
        val status: Status = Status.Idle,
        val pcName: String = "",
        val pcAddress: String = "",
        val message: String = ""
    )

    data class Features(
        val clipboard: Boolean = true,
        val camera: Boolean = false,
        val frontCamera: Boolean = false,
        val audio: Boolean = false,
        val screen: Boolean = false
    )

    private val _connection = MutableStateFlow(Connection())
    val connection: StateFlow<Connection> = _connection.asStateFlow()

    private val _features = MutableStateFlow(Features())
    val features: StateFlow<Features> = _features.asStateFlow()

    /** PCs found on the Wi-Fi by network discovery: name -> "host:port". */
    private val _discovered = MutableStateFlow<Map<String, String>>(emptyMap())
    val discovered: StateFlow<Map<String, String>> = _discovered.asStateFlow()

    /** Fired when the PC asks for screen mirroring; the activity shows the system consent dialog. */
    private val _screenRequests = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val screenRequests = _screenRequests.asSharedFlow()

    fun setConnection(c: Connection) { _connection.value = c }
    fun updateFeatures(f: (Features) -> Features) { _features.value = f(_features.value) }
    fun addDiscovered(name: String, hostPort: String) { _discovered.value = _discovered.value + (name to hostPort) }
    fun removeDiscovered(name: String) { _discovered.value = _discovered.value - name }
    fun requestScreen() { _screenRequests.tryEmit(Unit) }
}
