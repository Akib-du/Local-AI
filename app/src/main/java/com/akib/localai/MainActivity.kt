package com.akib.localai

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AttachFile
import androidx.compose.material.icons.outlined.Menu
import androidx.compose.material.icons.outlined.Send
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private data class ChatMessage(val text: String, val user: Boolean)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { LocalAITheme { ChatScreen() } }
    }
}

@Composable
private fun LocalAITheme(content: @Composable () -> Unit) {
    val scheme = lightColorScheme(
        primary = Color(0xFF343A40), onPrimary = Color.White,
        background = Color(0xFFF8F9FA), surface = Color.White,
        secondary = Color(0xFF6B7280)
    )
    MaterialTheme(colorScheme = scheme, content = content)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChatScreen() {
    var prompt by remember { mutableStateOf("") }
    var menuOpen by remember { mutableStateOf(false) }
    var contextUsed by remember { mutableIntStateOf(0) }
    val messages = remember { mutableStateListOf<ChatMessage>() }
    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { messages.add(ChatMessage("Attached file: ${it.lastPathSegment ?: "document"}", true)) }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Column { Text("Local AI", fontSize = 18.sp); Text("Choose a model to begin", fontSize = 11.sp, color = MaterialTheme.colorScheme.secondary) } },
                navigationIcon = { IconButton(onClick = { menuOpen = true }) { Icon(Icons.Outlined.Menu, "Menu") } },
                actions = { IconButton(onClick = { menuOpen = true }) { Icon(Icons.Outlined.Tune, "Settings and models") } }
            )
        },
        bottomBar = {
            Surface(tonalElevation = 2.dp) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        Text("Context", fontSize = 11.sp, color = MaterialTheme.colorScheme.secondary)
                        Spacer(Modifier.width(8.dp))
                        LinearProgressIndicator(progress = { (contextUsed / 8192f).coerceIn(0f, 1f) }, modifier = Modifier.weight(1f).height(4.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("$contextUsed / 8,192", fontSize = 11.sp)
                    }
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = { filePicker.launch(arrayOf("*/*")) }) { Icon(Icons.Outlined.AttachFile, "Attach file") }
                        OutlinedTextField(value = prompt, onValueChange = { prompt = it }, modifier = Modifier.weight(1f), placeholder = { Text("Message Local AI…") }, shape = RoundedCornerShape(24.dp), maxLines = 5)
                        Spacer(Modifier.width(6.dp))
                        FilledIconButton(onClick = {
                            if (prompt.isNotBlank()) {
                                messages.add(ChatMessage(prompt.trim(), true))
                                contextUsed += prompt.trim().split(Regex("\\s+")).size
                                prompt = ""
                            }
                        }, enabled = prompt.isNotBlank(), shape = CircleShape) { Icon(Icons.Outlined.Send, "Send") }
                    }
                }
            }
        }
    ) { padding ->
        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).padding(padding)) {
            if (messages.isEmpty()) {
                Column(Modifier.align(Alignment.Center).padding(28.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("Your AI workspace", fontSize = 23.sp)
                    Spacer(Modifier.height(8.dp))
                    Text("Import a GGUF model to start chatting locally.", color = MaterialTheme.colorScheme.secondary)
                }
            } else {
                LazyColumn(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    items(messages) { msg ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = if (msg.user) Arrangement.End else Arrangement.Start) {
                            Surface(color = if (msg.user) Color(0xFFE9ECEF) else Color.White, shape = RoundedCornerShape(18.dp)) {
                                Text(msg.text, Modifier.widthIn(max = 300.dp).padding(14.dp))
                            }
                        }
                    }
                }
            }
            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                listOf("New chat", "Chat history", "Model manager", "Documents", "Settings").forEach { item ->
                    DropdownMenuItem(text = { Text(item) }, onClick = { menuOpen = false })
                }
            }
        }
    }
}
