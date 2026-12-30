package com.syncbridge.android.core

import com.google.gson.JsonElement
import com.google.gson.annotations.SerializedName

/** Every message type on the SyncBridge wire. Serialised by name, so the PC side uses the same strings. */
enum class MessageType {
    Hello, SessionKey, Auth, Ack, Ping, Pong,
    KeyInput, MouseInput, TouchInput,
    ClipboardSync,
    CameraFrame, CameraStart, CameraStop,
    AudioChunk, CallTransfer,
    ScreenFrame, ScreenRequest, ScreenAck,
    FileChunk, FileAck, FileMeta,
    DeviceInfo, Disconnect, Error
}

data class SyncMessage(
    @SerializedName("type") val type: MessageType,
    @SerializedName("payload") val payload: JsonElement?,
    @SerializedName("ts") val timestamp: Long = System.currentTimeMillis()
)
