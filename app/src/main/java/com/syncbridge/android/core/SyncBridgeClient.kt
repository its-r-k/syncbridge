package com.syncbridge.android.core

import android.util.Base64
import android.util.Log
import com.google.gson.Gson
import com.google.gson.JsonObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Connects to the SyncBridge PC companion (see /pc in the repo).
 *
 * Wire format: 4-byte big-endian length, then the frame.
 *  1. Phone -> PC  Hello (plain JSON) with its RSA public key.
 *  2. PC -> Phone  SessionKey (plain JSON): AES-256 key, RSA-OAEP encrypted.
 *  3. Every later frame is AES-256-GCM encrypted JSON. The first one is Auth with the PIN
 *     shown by the PC; the PC answers Ack or Error.
 */
class SyncBridgeClient(
    private val scope: CoroutineScope,
    private val deviceId: String,
    private val deviceName: String
) {
    private val TAG = "SyncBridgeClient"
    private val gson = Gson()
    private val writeLock = Any()

    private var socket: Socket? = null
    private var input: DataInputStream? = null
    private var output: DataOutputStream? = null
    private var aesKey: ByteArray? = null

    @Volatile
    private var connected = false
    val isConnected get() = connected

    private val _messages = MutableSharedFlow<SyncMessage>(extraBufferCapacity = 64)
    val messages: SharedFlow<SyncMessage> = _messages

    var onDisconnected: (() -> Unit)? = null

    /** Returns null on success, or a short reason the connection failed. */
    suspend fun connect(host: String, port: Int, pin: String): String? = withContext(Dispatchers.IO) {
        disconnect(notify = false)
        try {
            val s = Socket()
            s.connect(InetSocketAddress(host, port), 5000)
            s.tcpNoDelay = true
            socket = s
            input = DataInputStream(s.getInputStream().buffered())
            output = DataOutputStream(s.getOutputStream().buffered())

            val keyPair = Crypto.newRsaKeyPair()
            writeFrame(gson.toJson(SyncMessage(
                type = MessageType.Hello,
                payload = JsonObject().apply {
                    addProperty("deviceId", deviceId)
                    addProperty("deviceName", deviceName)
                    addProperty("platform", "android")
                    addProperty("publicKeyDer", Base64.encodeToString(keyPair.public.encoded, Base64.NO_WRAP))
                    addProperty("version", "1.1")
                }
            )).toByteArray(Charsets.UTF_8))

            s.soTimeout = 10_000
            val sessionMsg = gson.fromJson(String(readFrame(), Charsets.UTF_8), SyncMessage::class.java)
            if (sessionMsg?.type != MessageType.SessionKey) return@withContext fail("PC did not send a session key")
            val encKey = sessionMsg.payload?.asJsonObject?.get("key")?.asString
                ?: return@withContext fail("Empty session key")
            aesKey = Crypto.rsaDecrypt(Base64.decode(encKey, Base64.DEFAULT), keyPair.private)

            sendNow(SyncMessage(MessageType.Auth, JsonObject().apply { addProperty("pin", pin) }))
            val reply = readEncrypted()
            if (reply.type != MessageType.Ack) {
                val reason = reply.payload?.asJsonObject?.get("message")?.asString ?: "PIN rejected"
                return@withContext fail(reason)
            }
            s.soTimeout = 0

            connected = true
            Log.d(TAG, "Connected to $host:$port")
            scope.launch(Dispatchers.IO) { readLoop() }
            null
        } catch (e: Exception) {
            Log.e(TAG, "Connection failed", e)
            fail(e.message ?: e.javaClass.simpleName)
        }
    }

    private fun fail(reason: String): String {
        disconnect(notify = false)
        return reason
    }

    private suspend fun readLoop() {
        try {
            while (connected) {
                _messages.emit(readEncrypted())
            }
        } catch (e: Exception) {
            if (connected) Log.w(TAG, "Read loop ended: ${e.message}")
        }
        val wasConnected = connected
        disconnect(notify = false)
        if (wasConnected) onDisconnected?.invoke()
    }

    /** Sends on the IO dispatcher. Safe to call from any coroutine. */
    suspend fun send(message: SyncMessage) {
        if (!connected) return
        withContext(Dispatchers.IO) {
            try {
                sendNow(message)
            } catch (e: Exception) {
                Log.w(TAG, "Send failed: ${e.message}")
            }
        }
    }

    /** Blocking send; used by camera/screen threads. Returns false if not sent. */
    fun sendBlocking(message: SyncMessage): Boolean {
        if (!connected) return false
        return try { sendNow(message); true } catch (e: Exception) { false }
    }

    private fun sendNow(message: SyncMessage) {
        val key = aesKey ?: throw IllegalStateException("No session key")
        val plain = gson.toJson(message).toByteArray(Charsets.UTF_8)
        writeFrame(Crypto.aesGcmEncrypt(plain, key))
    }

    private fun readEncrypted(): SyncMessage {
        val key = aesKey ?: throw IllegalStateException("No session key")
        val plain = Crypto.aesGcmDecrypt(readFrame(), key)
        return gson.fromJson(String(plain, Charsets.UTF_8), SyncMessage::class.java)
    }

    private fun writeFrame(bytes: ByteArray) {
        synchronized(writeLock) {
            val out = output ?: throw IllegalStateException("Not connected")
            out.writeInt(bytes.size)
            out.write(bytes)
            out.flush()
        }
    }

    private fun readFrame(): ByteArray {
        val inp = input ?: throw IllegalStateException("Not connected")
        val len = inp.readInt()
        require(len in 1..MAX_FRAME) { "Bad frame length $len" }
        return ByteArray(len).also { inp.readFully(it) }
    }

    fun disconnect(notify: Boolean = true) {
        val was = connected
        connected = false
        try { socket?.close() } catch (_: Exception) {}
        socket = null
        input = null
        output = null
        aesKey = null
        if (notify && was) onDisconnected?.invoke()
    }

    companion object {
        const val DEFAULT_PORT = 37400
        private const val MAX_FRAME = 16 * 1024 * 1024
    }
}
