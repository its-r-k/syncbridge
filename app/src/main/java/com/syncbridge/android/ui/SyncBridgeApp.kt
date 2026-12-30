package com.syncbridge.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.ScreenShare
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.gson.JsonObject
import com.syncbridge.android.core.MessageType
import com.syncbridge.android.core.SyncBridgeClient
import com.syncbridge.android.core.SyncMessage
import com.syncbridge.android.core.SyncState
import com.syncbridge.android.core.SyncState.Status
import com.syncbridge.android.services.Prefs
import com.syncbridge.android.services.SyncBridgeService
import kotlinx.coroutines.launch

@Composable
fun SyncBridgeApp(
    onConnect: (host: String, port: Int, pin: String, name: String) -> Unit,
    onDisconnect: () -> Unit,
    onCamera: (on: Boolean, front: Boolean) -> Unit,
    onAudio: (Boolean) -> Unit,
    onScreen: (Boolean) -> Unit,
    onClipboard: (Boolean) -> Unit,
    onSendClipboard: () -> Unit
) {
    val connection by SyncState.connection.collectAsStateWithLifecycle()
    val features by SyncState.features.collectAsStateWithLifecycle()
    val discovered by SyncState.discovered.collectAsStateWithLifecycle()
    val isConnected = connection.status == Status.Connected

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .imePadding()
    ) {
        Surface(tonalElevation = 2.dp) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("SyncBridge", fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
                    Text(
                        statusLine(connection),
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Box(
                    modifier = Modifier
                        .size(12.dp)
                        .clip(CircleShape)
                        .background(if (isConnected) Color(0xFF22C55E) else Color(0xFFF59E0B))
                        .semantics { contentDescription = if (isConnected) "Connected" else "Not connected" }
                )
            }
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                if (isConnected) ConnectedCard(connection, onDisconnect)
                else ConnectCard(connection, discovered, onConnect)
            }

            item {
                Text("Features", fontSize = 16.sp, fontWeight = FontWeight.Medium,
                    modifier = Modifier.padding(top = 4.dp))
            }

            item {
                FeatureCard(
                    icon = Icons.Default.ContentPaste,
                    title = "Universal clipboard",
                    subtitle = "Copy on the PC, paste on the phone. Phone to PC works while this app is open.",
                    enabled = isConnected,
                    checked = features.clipboard,
                    onToggle = onClipboard
                ) {
                    TextButton(onClick = onSendClipboard, enabled = isConnected) { Text("Send phone clipboard now") }
                }
            }

            item {
                FeatureCard(
                    icon = Icons.Default.Videocam,
                    title = "Camera as webcam",
                    subtitle = "Stream this camera to the PC window or virtual webcam",
                    enabled = isConnected,
                    checked = features.camera,
                    onToggle = { onCamera(it, features.frontCamera) }
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(selected = !features.frontCamera, enabled = isConnected,
                            onClick = { if (features.camera) onCamera(true, false) else SyncState.updateFeatures { it.copy(frontCamera = false) } },
                            label = { Text("Back") })
                        FilterChip(selected = features.frontCamera, enabled = isConnected,
                            onClick = { if (features.camera) onCamera(true, true) else SyncState.updateFeatures { it.copy(frontCamera = true) } },
                            label = { Text("Front") })
                    }
                }
            }

            item {
                FeatureCard(
                    icon = Icons.Default.ScreenShare,
                    title = "Screen mirror",
                    subtitle = "Show the phone screen on the PC (view only)",
                    enabled = isConnected,
                    checked = features.screen,
                    onToggle = onScreen
                )
            }

            item {
                FeatureCard(
                    icon = Icons.Default.Mic,
                    title = "Audio link (experimental)",
                    subtitle = "Phone mic to PC speakers and back. Android does not let apps capture the other caller in a phone call.",
                    enabled = isConnected,
                    checked = features.audio,
                    onToggle = onAudio
                )
            }

            if (isConnected) item { KeyboardInputCard() }
        }
    }
}

private fun statusLine(c: SyncState.Connection): String = when (c.status) {
    Status.Connected -> "Connected to ${c.pcName}"
    Status.Connecting -> "Connecting to ${c.pcName.ifEmpty { c.pcAddress }}…"
    Status.Failed -> "Could not connect: ${c.message}"
    Status.Searching -> "Searching for your PC on this Wi-Fi…"
    Status.Idle -> "Not connected"
}

@Composable
private fun ConnectCard(
    connection: SyncState.Connection,
    discovered: Map<String, String>,
    onConnect: (String, Int, String, String) -> Unit
) {
    val context = LocalContext.current
    val prefs = remember { Prefs(context) }
    var address by rememberSaveable { mutableStateOf(prefs.lastHost) }
    var pin by rememberSaveable { mutableStateOf(prefs.pin) }
    var name by rememberSaveable { mutableStateOf(prefs.lastName) }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(
                    if (connection.status == Status.Failed) Icons.Default.Error else Icons.Default.Search,
                    contentDescription = null,
                    tint = if (connection.status == Status.Failed) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text("Connect to your PC", fontWeight = FontWeight.Medium)
            }
            Text(
                "Run the SyncBridge PC companion on the same Wi-Fi. It shows a 6-digit PIN.",
                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (discovered.isNotEmpty()) {
                Text("Found on this network:", fontSize = 13.sp)
                discovered.forEach { (pcName, hostPort) ->
                    OutlinedButton(onClick = { address = hostPort; name = pcName }, modifier = Modifier.fillMaxWidth()) {
                        Text("$pcName  ($hostPort)")
                    }
                }
            }
            OutlinedTextField(
                value = address, onValueChange = { address = it.trim() },
                label = { Text("PC address (e.g. 192.168.1.20)") },
                singleLine = true, modifier = Modifier.fillMaxWidth(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri)
            )
            OutlinedTextField(
                value = pin, onValueChange = { v -> pin = v.filter { it.isDigit() }.take(6) },
                label = { Text("PIN shown on the PC") },
                singleLine = true, modifier = Modifier.fillMaxWidth(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword)
            )
            Button(
                onClick = {
                    val (host, port) = parseHostPort(address)
                    onConnect(host, port, pin, name)
                },
                enabled = address.isNotBlank() && pin.length == 6 && connection.status != Status.Connecting,
                modifier = Modifier.fillMaxWidth()
            ) { Text(if (connection.status == Status.Connecting) "Connecting…" else "Connect") }
        }
    }
}

internal fun parseHostPort(text: String): Pair<String, Int> {
    val t = text.trim()
    val idx = t.lastIndexOf(':')
    if (idx > 0 && t.count { it == ':' } == 1) {
        val port = t.substring(idx + 1).toIntOrNull()
        if (port != null) return t.substring(0, idx) to port
    }
    return t to SyncBridgeClient.DEFAULT_PORT
}

@Composable
private fun ConnectedCard(connection: SyncState.Connection, onDisconnect: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Icon(Icons.Default.CheckCircle, contentDescription = null, tint = Color(0xFF16A34A))
            Column(modifier = Modifier.weight(1f)) {
                Text("Connected", fontWeight = FontWeight.Medium)
                Text("${connection.pcName} (${connection.pcAddress})", fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            TextButton(onClick = onDisconnect) { Text("Disconnect") }
        }
    }
}

@Composable
private fun FeatureCard(
    icon: ImageVector,
    title: String,
    subtitle: String,
    enabled: Boolean,
    checked: Boolean,
    onToggle: (Boolean) -> Unit,
    extra: (@Composable () -> Unit)? = null
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Icon(icon, contentDescription = null,
                    tint = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                Column(modifier = Modifier.weight(1f)) {
                    Text(title, fontWeight = FontWeight.Medium)
                    Text(subtitle, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(
                    checked = checked, onCheckedChange = onToggle, enabled = enabled,
                    modifier = Modifier.semantics { contentDescription = title }
                )
            }
            if (extra != null) {
                Spacer(Modifier.height(4.dp))
                extra()
            }
        }
    }
}

@Composable
private fun KeyboardInputCard() {
    var inputText by remember { mutableStateOf("") }
    val service = SyncBridgeService.instance

    fun sendKey(build: JsonObject.() -> Unit) {
        val svc = service ?: return
        svc.scope.launch {
            svc.client.send(SyncMessage(MessageType.KeyInput, JsonObject().apply(build)))
        }
    }

    LaunchedEffect(Unit) { inputText = "" }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Icon(Icons.Default.Keyboard, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Column {
                    Text("Phone as keyboard", fontWeight = FontWeight.Medium)
                    Text("Types on the PC if its companion was started with --allow-keyboard",
                        fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = inputText,
                onValueChange = { newVal ->
                    when {
                        newVal.startsWith(inputText) -> {
                            val added = newVal.substring(inputText.length)
                            if (added.isNotEmpty()) sendKey { addProperty("text", added) }
                        }
                        inputText.startsWith(newVal) -> {
                            val removed = inputText.length - newVal.length
                            repeat(removed) { sendKey { addProperty("key", "backspace") } }
                        }
                        else -> sendKey { addProperty("text", newVal) }
                    }
                    inputText = newVal
                },
                placeholder = { Text("Type here to type on the PC…") },
                modifier = Modifier.fillMaxWidth(),
                minLines = 3
            )
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { sendKey { addProperty("key", "enter") } }) { Text("Enter") }
                OutlinedButton(onClick = { sendKey { addProperty("key", "backspace") } }) { Text("Backspace") }
                OutlinedButton(onClick = { inputText = "" }) { Text("Clear") }
            }
        }
    }
}
