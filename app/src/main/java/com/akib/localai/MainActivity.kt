package com.akib.localai

import android.content.Context
import android.app.ActivityManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Paint
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import androidx.work.*
import java.util.UUID
import kotlinx.coroutines.withContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private enum class Page(val label: String) {
    Chat("Chat"), Chats("Chats"), Files("Files"), Settings("Settings"),
    Models("Model manager"), Downloads("Downloads"), Documents("Documents"), About("About")
}
private data class Message(val body: String, val user: Boolean)
private data class LocalModel(val name: String, val path: String, val size: Long, val quant: String, val context: Int, val mmprojPath: String? = null)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { LocalAIApp() }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LocalAIApp() {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("local_ai", Context.MODE_PRIVATE) }
    var page by remember { mutableStateOf(Page.Chat) }
    var prompt by remember { mutableStateOf("") }
    var dark by remember { mutableStateOf(prefs.getBoolean("dark", false)) }
    var temperature by remember { mutableFloatStateOf(prefs.getFloat("temperature", 0.7f)) }
    var maxTokens by remember { mutableIntStateOf(prefs.getInt("max_tokens", 512)) }
    var contextLimit by remember { mutableIntStateOf(prefs.getInt("context", 4096)) }
    var cpuThreads by remember { mutableIntStateOf(prefs.getInt("cpu_threads", minOf(4, Runtime.getRuntime().availableProcessors().coerceAtLeast(1)))) }
    var searchEnabled by remember { mutableStateOf(prefs.getBoolean("search", true)) }
    var searchEngine by remember { mutableStateOf(prefs.getString("search_engine", "AUTO") ?: "AUTO") }
    var exaApiKey by remember { mutableStateOf(decryptSecret(context, prefs.getString("exa_api_key_enc", "") ?: "")) }
    var citations by remember { mutableStateOf(prefs.getBoolean("citations", true)) }
    var autoSearch by remember { mutableStateOf(prefs.getBoolean("auto_search", true)) }
    var thinkingEnabled by remember { mutableStateOf(prefs.getBoolean("thinking_enabled", false)) }
    var thinkingLevel by remember { mutableStateOf(prefs.getString("thinking_level", "Medium") ?: "Medium") }
    var fontScale by remember { mutableFloatStateOf(prefs.getFloat("font_scale", 1.0f)) }
    var showImportDialog by remember { mutableStateOf(false) }
    var importMultimodal by remember { mutableStateOf(false) }
    var isImportingModel by remember { mutableStateOf(false) }
    var importStatus by remember { mutableStateOf("Model is importing…") }
    var pendingModelPath by remember { mutableStateOf("") }
    var selectedImagePath by remember { mutableStateOf("") }
    var selectedImageName by remember { mutableStateOf("") }
    var selectedModel by remember { mutableStateOf(prefs.getString("active_model", "") ?: "") }
    var notice by remember { mutableStateOf("") }
    var isGenerating by remember { mutableStateOf(false) }
    var activityStatus by remember { mutableStateOf("") }
    var contextUsed by remember { mutableIntStateOf(0) }
    var engineReady by remember { mutableStateOf(false) }
    val engine = remember { LlamaEngine() }
    val scope = rememberCoroutineScope()
    var historyQuery by remember { mutableStateOf("") }
    var draftName by remember { mutableStateOf("Research notes") }
    val messages = remember { mutableStateListOf<Message>() }
    val models = remember { mutableStateListOf<LocalModel>() }
    val chats = remember { mutableStateListOf<String>() }
    val chatIds = remember { mutableStateListOf<String>() }
    val chatTitleToId = remember { mutableStateMapOf<String, String>() }
    var currentChatId by remember { mutableStateOf(prefs.getString("current_chat_id", "") ?: "") }
    var modelLoadInProgress by remember { mutableStateOf((prefs.getString("active_model", "") ?: "").isNotBlank()) }
    var modelLoadElapsedSeconds by remember { mutableIntStateOf(0) }
    LaunchedEffect(modelLoadInProgress) {
        if (!modelLoadInProgress) {
            modelLoadElapsedSeconds = 0
        } else {
            val startedAt = System.currentTimeMillis()
            while (modelLoadInProgress) {
                modelLoadElapsedSeconds = ((System.currentTimeMillis() - startedAt) / 1000L).toInt()
                delay(1000)
            }
        }
    }
    var autoRestoreAttempted by remember { mutableStateOf(false) }
    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
    val downloadInfos by remember { WorkManager.getInstance(context).getWorkInfosByTagFlow(ModelDownloadWorker.TAG) }.collectAsState(initial = emptyList())
    val handledDownloads = remember { mutableSetOf<UUID>() }

    fun enqueueModelDownload(repo: String, file: String) {
        runCatching {
            val request = OneTimeWorkRequestBuilder<ModelDownloadWorker>()
                .setInputData(workDataOf(ModelDownloadWorker.KEY_REPO to repo, ModelDownloadWorker.KEY_FILE to file))
                .addTag(ModelDownloadWorker.TAG)
                .addTag("model-file:$file")
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                "local-ai-model-download-queue",
                ExistingWorkPolicy.APPEND_OR_REPLACE,
                request
            )
            page = Page.Downloads
            notice = "Download queued: $file"
        }.onFailure { notice = "Could not start download: " + (it.message ?: "WorkManager error") }
    }
    val docs = remember { mutableStateListOf<String>() }

    fun persistHistory() {
        val arr = JSONArray()
        messages.forEach { arr.put(JSONObject().put("body", it.body).put("user", it.user)) }
        val editor = prefs.edit().putString("messages", arr.toString()).putString("current_chat_id", currentChatId)
        if (currentChatId.isNotBlank()) editor.putString("thread_$currentChatId", arr.toString())
        editor.apply()
    }
    fun persistChatIndex() {
        saveStringList(prefs, "chat_titles", chats)
        saveStringList(prefs, "chat_ids", chatIds)
    }
    fun startNewChat() {
        persistHistory()
        messages.clear()
        currentChatId = ""
        contextUsed = 0
        prompt = ""
        prefs.edit().putString("current_chat_id", "").putString("messages", "[]").apply()
        page = Page.Chat
        scope.launch { drawerState.close() }
    }
    fun openChat(title: String) {
        val id = chatTitleToId[title] ?: return
        val fallback = if (id == chatIds.firstOrNull()) prefs.getString("messages", "[]") else "[]"
        val raw = prefs.getString("thread_$id", fallback)
        messages.clear()
        runCatching {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val item = arr.getJSONObject(i)
                messages.add(Message(item.optString("body"), item.optBoolean("user")))
            }
        }
        currentChatId = id
        prefs.edit().putString("current_chat_id", id).apply()
        contextUsed = 0
        page = Page.Chat
        scope.launch { drawerState.close() }
    }
    LaunchedEffect(downloadInfos) {
        downloadInfos.filter { it.state == WorkInfo.State.SUCCEEDED && handledDownloads.add(it.id) }.forEach { info ->
            val downloadedPath = info.outputData.getString(ModelDownloadWorker.KEY_PATH)
            if (!downloadedPath.isNullOrBlank()) runCatching { readModel(File(downloadedPath)) }.onSuccess { model ->
                if (models.none { it.path == model.path }) models.add(model)
                notice = "Downloaded ${model.name} · ${formatBytes(model.size)}"
            }.onFailure { notice = it.message ?: "Downloaded model could not be indexed" }
        }
        downloadInfos.filter { it.state == WorkInfo.State.FAILED && handledDownloads.add(it.id) }.forEach { info ->
            notice = info.outputData.getString("error") ?: "Model download failed. Check the repository and GGUF file."
        }
    }
    LaunchedEffect(notice) {
        if (notice.isNotBlank()) {
            delay(1000)
            notice = ""
        }
    }
    LaunchedEffect(Unit) {
        val dir = File(context.filesDir, "models").apply { mkdirs() }
        dir.listFiles()?.filter { it.extension.equals("gguf", true) && !it.name.endsWith(".mmproj.gguf", true) }?.forEach { file ->
            runCatching { readModel(file) }.onSuccess { model -> models.add(model) }
                .onFailure { notice = "Skipped invalid model file: " + (it.message ?: "invalid GGUF").take(100) }
        }
        if (models.isEmpty() && selectedModel.isNotBlank()) {
            modelLoadInProgress = false
            notice = "Saved model file is missing. Import the GGUF again."
        }
        val hist = JSONArray(prefs.getString("chat_titles", "[]"))
        val savedIds = JSONArray(prefs.getString("chat_ids", "[]"))
        for (i in 0 until hist.length()) {
            val title = hist.optString(i)
            val id = savedIds.optString(i, "legacy_$i")
            chats.add(title)
            chatIds.add(id)
            chatTitleToId[title] = id
        }
        val hadCurrentChatKey = prefs.contains("current_chat_id")
        val restoredRaw = when {
            currentChatId.isNotBlank() -> prefs.getString("thread_$currentChatId", prefs.getString("messages", "[]"))
            !hadCurrentChatKey -> prefs.getString("messages", "[]")
            else -> "[]"
        }
        messages.clear()
        runCatching {
            val arr = JSONArray(restoredRaw)
            for (i in 0 until arr.length()) {
                val item = arr.getJSONObject(i)
                messages.add(Message(item.optString("body"), item.optBoolean("user")))
            }
        }
        if (!hadCurrentChatKey && currentChatId.isBlank() && chats.isNotEmpty()) {
            currentChatId = chatIds.first()
            prefs.edit().putString("current_chat_id", currentChatId).putString("thread_$currentChatId", restoredRaw).apply()
        }
        val files = JSONArray(prefs.getString("documents", "[]"))
        for (i in 0 until files.length()) docs.add(files.optString(i))
    }
    LaunchedEffect(models.size, selectedModel) {
        if (!autoRestoreAttempted && selectedModel.isNotBlank() && models.isNotEmpty()) {
            autoRestoreAttempted = true
            val savedPath = prefs.getString("active_model_path", "") ?: ""
            val model = models.firstOrNull { it.path == savedPath } ?: models.firstOrNull { it.name == selectedModel }
            if (model == null) {
                selectedModel = ""
                engineReady = false
                prefs.edit().remove("active_model").remove("active_model_path").apply()
                notice = "Saved model file was not found. Import it again."
            } else {
                modelLoadInProgress = true
                notice = "Restoring saved model: " + model.name
                val restored = withContext(Dispatchers.IO) {
                    val threads = cpuThreads.coerceIn(1, Runtime.getRuntime().availableProcessors().coerceAtLeast(1))
                    val requested = contextLimit.coerceIn(2048, model.context.coerceAtLeast(2048))
                    val first = runCatching { engine.load(model.path, model.mmprojPath ?: "", requested, 0, threads) }.getOrDefault(false)
                    if (first || requested <= 2048) first else runCatching { engine.load(model.path, model.mmprojPath ?: "", 2048, 0, threads) }.getOrDefault(false)
                }
                engineReady = restored
                modelLoadInProgress = false
                if (restored) {
                    selectedModel = model.name
                    prefs.edit().putString("active_model", model.name).putString("active_model_path", model.path).apply()
                    notice = model.name + " restored and ready."
                } else {
                    selectedModel = ""
                    prefs.edit().remove("active_model").remove("active_model_path").apply()
                    notice = "Saved model could not be restored. It is no longer marked active. Activate it again from Model manager. " + engine.lastError().take(120)
                }
            }
        }
    }
    val mmprojPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (pendingModelPath.isNotBlank()) {
            val modelFile = File(pendingModelPath)
            if (uri != null) {
                runCatching {
                    val name = queryName(context, uri) ?: "mmproj.gguf"
                    require(name.endsWith(".gguf", true)) { "Please select a GGUF mmproj file." }
                    val target = File(modelFile.parentFile, modelFile.nameWithoutExtension + ".mmproj.gguf")
                    context.contentResolver.openInputStream(uri)!!.use { input -> target.outputStream().use { output -> input.copyTo(output) } }
                    val model = readModel(modelFile).copy(mmprojPath = target.absolutePath)
                    models.removeAll { it.path == model.path }; models.add(model)
                    if (selectedModel == model.name) { engine.unload(); engineReady = false; selectedModel = ""; prefs.edit().remove("active_model").remove("active_model_path").apply() }; notice = "Imported vision projector for ${model.name}. Activate the model again to apply it."
                }.onFailure {
                    val model = readModel(modelFile)
                    models.removeAll { it.path == model.path }; models.add(model)
                    notice = (it.message ?: "mmproj import failed") + " Text model imported without vision."
                }
            } else {
                val model = readModel(modelFile)
                models.removeAll { it.path == model.path }; models.add(model)
                notice = "Text model imported. You can add its mmproj later by re-importing."
            }
        }
        pendingModelPath = ""
    }
    val modelPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val multimodal = importMultimodal
            scope.launch {
                isImportingModel = true
                importStatus = "Model is importing…"
                try {
                    val model = withContext(Dispatchers.IO) {
                        val name = queryName(context, uri) ?: "model.gguf"
                        require(name.endsWith(".gguf", true)) { "Please select a .gguf file." }
                        val target = File(File(context.filesDir, "models").apply { mkdirs() }, name)
                        context.contentResolver.openInputStream(uri)?.use { input ->
                            target.outputStream().use { output ->
                                val buffer = ByteArray(1024 * 1024)
                                while (true) {
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    output.write(buffer, 0, count)
                                }
                                output.flush()
                            }
                        } ?: error("Cannot open the selected GGUF file.")
                        readModel(target)
                    }
                    if (multimodal) {
                        pendingModelPath = model.path
                        notice = "Model imported. Select the matching mmproj GGUF file."
                        mmprojPicker.launch(arrayOf("*/*"))
                    } else {
                        models.removeAll { it.path == model.path }
                        models.add(model)
                        notice = "Imported ${model.name} · ${formatBytes(model.size)}"
                    }
                } catch (e: Exception) {
                    notice = e.message ?: "Model import failed"
                } finally {
                    isImportingModel = false
                }
            }
        }
    }
    val imagePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) runCatching {
            val name = queryName(context, uri) ?: "image.jpg"
            val target = File(File(context.filesDir, "images").apply { mkdirs() }, "image_" + System.currentTimeMillis() + "_" + name)
            copyImageForVision(context, uri, target)
            selectedImagePath = target.absolutePath
            selectedImageName = name
            notice = "Image attached: $name"
        }.onFailure { notice = it.message ?: "Could not attach image" }
    }
    val attachmentPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching { AttachmentReader.readAndImport(context, uri) }
                .onSuccess { attachment ->
                    val extracted = if (attachment.text.isNotBlank()) "\n\nExtracted content:\n${attachment.text}" else "\nStored locally: ${attachment.path}"
                    messages.add(Message("Attached file: ${attachment.name}$extracted", true))
                    persistHistory()
                    notice = if (attachment.text.isNotBlank()) "Attached and extracted text from ${attachment.name}" else "File saved locally; text extraction is unavailable for this format."
                }
                .onFailure { notice = it.message ?: "Attachment import failed" }
        }
    }
    val pdfSaver = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/pdf")) { uri ->
        if (uri != null) {
            runCatching { writePdf(context, uri, draftName, messages.joinToString("\n\n") { (if (it.user) "You: " else "Assistant: ") + it.body }) }
                .onSuccess { docs.add(draftName + ".pdf"); saveStringList(prefs, "documents", docs); notice = "PDF saved" }
                .onFailure { notice = it.message ?: "Could not create PDF" }
        }
    }
    val docxSaver = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/vnd.openxmlformats-officedocument.wordprocessingml.document")) { uri ->
        if (uri != null) runCatching { DocumentExporter.write(context, uri, "docx", draftName, messages.joinToString("\n") { it.body }) }
            .onSuccess { docs.add(draftName + ".docx"); saveStringList(prefs, "documents", docs); notice = "DOCX saved" }
            .onFailure { notice = it.message ?: "DOCX export failed" }
    }
    val xlsxSaver = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet")) { uri ->
        if (uri != null) runCatching { DocumentExporter.write(context, uri, "xlsx", draftName, messages.joinToString("\n") { it.body }) }
            .onSuccess { docs.add(draftName + ".xlsx"); saveStringList(prefs, "documents", docs); notice = "XLSX saved" }
            .onFailure { notice = it.message ?: "XLSX export failed" }
    }
    val pptxSaver = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/vnd.openxmlformats-officedocument.presentationml.presentation")) { uri ->
        if (uri != null) runCatching { DocumentExporter.write(context, uri, "pptx", draftName, messages.joinToString("\n") { it.body }) }
            .onSuccess { docs.add(draftName + ".pptx"); saveStringList(prefs, "documents", docs); notice = "PPTX saved" }
            .onFailure { notice = it.message ?: "PPTX export failed" }
    }

    val scheme = if (dark) darkColorScheme(primary = Color(0xFFB9C8D8), background = Color(0xFF101214), surface = Color(0xFF191D20)) else lightColorScheme(primary = Color(0xFF343A40), background = Color(0xFFF7F8F9), surface = Color.White)
    MaterialTheme(colorScheme = scheme) {
        val scaledDensity = androidx.compose.ui.unit.Density(density = LocalDensity.current.density, fontScale = fontScale)
        CompositionLocalProvider(LocalDensity provides scaledDensity) {
        ModalNavigationDrawer(
            drawerState = drawerState,
            drawerContent = {
                ModalDrawerSheet {
                    Column(Modifier.fillMaxHeight().width(300.dp).padding(horizontal = 12.dp, vertical = 10.dp)) {
                        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Outlined.AutoAwesome, null, tint = MaterialTheme.colorScheme.primary)
                            Spacer(Modifier.width(10.dp))
                            Text("Local AI", fontWeight = FontWeight.SemiBold, fontSize = 20.sp)
                        }
                        Button(onClick = { startNewChat() }, modifier = Modifier.fillMaxWidth()) {
                            Icon(Icons.Outlined.Add, null)
                            Spacer(Modifier.width(8.dp))
                            Text("New chat")
                        }
                        SectionTitle("CHAT HISTORY")
                        if (chats.isEmpty()) {
                            EmptyState("No chat history", "Start a new chat to see it here.")
                        } else {
                            LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                items(chats) { title ->
                                    NavigationDrawerItem(
                                        label = { Text(title, maxLines = 1) },
                                        selected = chatTitleToId[title] == currentChatId,
                                        icon = { Icon(Icons.Outlined.ChatBubbleOutline, null) },
                                        onClick = { openChat(title) }
                                    )
                                }
                            }
                        }
                        HorizontalDivider(Modifier.padding(vertical = 8.dp))
                        NavigationDrawerItem(label = { Text("Files & documents") }, selected = page == Page.Files || page == Page.Documents, icon = { Icon(Icons.Outlined.FolderOpen, null) }, onClick = { page = Page.Files; scope.launch { drawerState.close() } })
                        NavigationDrawerItem(label = { Text("Model manager") }, selected = page == Page.Models, icon = { Icon(Icons.Outlined.Memory, null) }, onClick = { page = Page.Models; scope.launch { drawerState.close() } })
                        NavigationDrawerItem(label = { Text("Downloads") }, selected = page == Page.Downloads, icon = { Icon(Icons.Outlined.Download, null) }, onClick = { page = Page.Downloads; scope.launch { drawerState.close() } })
                        Spacer(Modifier.weight(1f))
                        HorizontalDivider(Modifier.padding(vertical = 8.dp))
                        NavigationDrawerItem(label = { Text("Settings") }, selected = page == Page.Settings, icon = { Icon(Icons.Outlined.Settings, null) }, onClick = { page = Page.Settings; scope.launch { drawerState.close() } })
                        NavigationDrawerItem(label = { Text("About") }, selected = page == Page.About, icon = { Icon(Icons.Outlined.Info, null) }, onClick = { page = Page.About; scope.launch { drawerState.close() } })
                    }
                }
            }
        ) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Column {
                        Text(if (page == Page.Chat) "Local AI" else page.label, fontWeight = FontWeight.SemiBold)
                        if (modelLoadInProgress) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                CircularProgressIndicator(modifier = Modifier.size(11.dp), strokeWidth = 1.5.dp)
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    "Loading model… ${modelLoadElapsedSeconds}s",
                                    fontSize = 11.sp, color = MaterialTheme.colorScheme.secondary, maxLines = 1
                                )
                            }
                        } else {
                            Text(if (selectedModel.isBlank() || !engineReady) "No model loaded" else selectedModel, fontSize = 11.sp, color = MaterialTheme.colorScheme.secondary)
                        }
                    } },
                    navigationIcon = { IconButton(onClick = { scope.launch { drawerState.open() } }) { Icon(Icons.Outlined.Menu, "Open side panel") } },
                    actions = { IconButton(onClick = { page = Page.Models }) { Icon(Icons.Outlined.Memory, "Models") } }
                )
            },
        ) { padding ->
            Box(Modifier.fillMaxSize().padding(padding)) {
                when (page) {
                    Page.Chat -> ChatPage(messages, prompt, { prompt = it }, selectedModel, contextLimit, contextUsed, isGenerating, activityStatus, searchEnabled, { searchEnabled = it; prefs.edit().putBoolean("search", it).apply() }, thinkingEnabled, { thinkingEnabled = it; prefs.edit().putBoolean("thinking_enabled", it).apply() }, thinkingLevel, { thinkingLevel = it; prefs.edit().putString("thinking_level", it).apply() }, attachment = { attachmentPicker.launch(arrayOf("*/*")) }, imageAttachment = { imagePicker.launch(arrayOf("image/*")) }, onEdit = { index, body -> if (index in messages.indices && !messages[index].user) { messages[index] = Message(body, false); persistHistory() } }, onRegenerate = { index -> val userIndex = (index - 1 downTo 0).firstOrNull { messages[it].user }; if (userIndex != null) { val retryPrompt = messages[userIndex].body.substringBefore("\n[Image attached:"); while (messages.size > index) messages.removeAt(messages.lastIndex); persistHistory(); retryPrompt } else null }, send = {
                        if (modelLoadInProgress) { notice = "Your saved model is still loading. Please try again in a moment." } else if (prompt.isNotBlank() && !isGenerating) {
                            val userPrompt = prompt.trim()
                            if (currentChatId.isBlank()) {
                                val baseTitle = userPrompt.take(42).ifBlank { "New chat" }
                                var title = baseTitle
                                var suffix = 2
                                while (chats.contains(title)) { title = baseTitle + " (" + suffix + ")"; suffix++ }
                                val id = System.currentTimeMillis().toString()
                                currentChatId = id
                                chats.add(0, title)
                                chatIds.add(0, id)
                                chatTitleToId[title] = id
                                persistChatIndex()
                            }
                            val imageForPrompt = selectedImagePath
                            messages.add(Message(userPrompt + if (imageForPrompt.isNotBlank()) "\n[Image attached: $selectedImageName]" else "", true))
                            persistHistory()
                            prompt = ""
                            if (!engineReady) {
                                notice = if (selectedModel.isBlank()) "Import and activate a GGUF model first." else "Model is not loaded. Activate it in Model manager."
                            } else {
                                isGenerating = true
                                activityStatus = "Thinking…"
                                scope.launch {
                                    try {
                                    val needsCurrentInfo = Regex("(?i)\\b(search|latest|today|current|recent|news|price|weather|who is|prime minister|president)\\b").containsMatchIn(userPrompt)
                                    val shouldSearch = searchEnabled && (userPrompt.startsWith("/search ", true) || (autoSearch && needsCurrentInfo))
                                    if (shouldSearch) activityStatus = "Searching the web…"
                                    val searchAttempt = if (shouldSearch) withContext(Dispatchers.IO) { runCatching { WebSearchService.search(userPrompt, searchEngine, exaApiKey) } } else Result.success(emptyList())
                                    val sources = searchAttempt.getOrDefault(emptyList())
                                    val searchError = searchAttempt.exceptionOrNull()?.message
                                    if (shouldSearch) {
                                        activityStatus = when {
                                            sources.isNotEmpty() -> "Found ${sources.size} sources · Preparing model…"
                                            searchError != null -> "Web search failed · Continuing without web data"
                                            else -> "No web search requested"
                                        }
                                    }
                                    if (!shouldSearch || (sources.isEmpty() && searchError == null)) activityStatus = "Thinking…"
                                    contextUsed = withContext(Dispatchers.IO) { engine.countTokens(messages.takeLast(12).joinToString("\n") { it.body.take(2500) }).coerceAtLeast(0) }
                                    val isSimpleGreeting = userPrompt.trim().matches(Regex("(?i)(hi|hello|hey|hello there|hey there|good morning|good afternoon|good evening|how are you)[!.? ]*"))
                                    // Keep the prompt short on ordinary chats to reduce CPU prefill time on mobile.
                                    val recentMessages = messages.takeLast(if (isSimpleGreeting) 2 else 4)
                                    // llama.cpp applies the model's native chat template; avoid a second assistant marker.
                                    val conversationPrompt = if (recentMessages.size <= 1) {
                                        recentMessages.lastOrNull()?.body?.take(if (isSimpleGreeting) 240 else 700).orEmpty()
                                    } else {
                                        "Conversation history:\n" + recentMessages.dropLast(1).joinToString("\n") {
                                            val limit = if (isSimpleGreeting) 240 else 700
                                            if (it.user) "User: ${it.body.take(limit)}" else "Assistant: ${it.body.take(limit)}"
                                        } + "\n\nCurrent user message:\n" + recentMessages.last().body.take(if (isSimpleGreeting) 240 else 700)
                                    }
                                    val searchContext = when {
                                        sources.isNotEmpty() -> "\n\nVerified web search results (${sources.size} sources; prioritize these, distinguish source claims, and do not invent citations):\n" + sources.mapIndexed { index, source -> "[${index+1}] ${source.title.take(160)} — ${source.snippet.take(320)} URL: ${source.url}" }.joinToString("\n")
                                        searchError != null -> "\n\nWEB SEARCH FAILED: ${searchError.take(220)}. You have no live web evidence. Do not claim that you searched, do not invent sources, and clearly say current information could not be verified."
                                        else -> ""
                                    }
                                    val rawAugmentedPrompt = conversationPrompt + searchContext
                                    val augmentedPrompt = if (rawAugmentedPrompt.length > 3200) rawAugmentedPrompt.takeLast(3200) else rawAugmentedPrompt
                                    val responseTokenLimit = when {
                                        imageForPrompt.isNotBlank() -> maxTokens.coerceIn(64, 256)
                                        isSimpleGreeting -> 48
                                        sources.isNotEmpty() -> maxTokens.coerceIn(96, 256)
                                        else -> maxTokens.coerceIn(96, 256)
                                    }
                                    activityStatus = "Tokenizing prompt…"
                                    val assistantIndex = messages.size
                                    messages.add(Message("", false))
                                    activityStatus = "Processing prompt…"
                                    val generated = runCatching {
                                        if (imageForPrompt.isNotBlank()) withContext(Dispatchers.IO) {
                                            engine.generateWithImage(augmentedPrompt, imageForPrompt, responseTokenLimit, temperature)
                                        } else {
                                            engine.generateStreaming(augmentedPrompt, responseTokenLimit, temperature) { partial, nativeStatus ->
                                                if (assistantIndex in messages.indices) messages[assistantIndex] = Message(partial, false)
                                                activityStatus = if (partial.isBlank()) nativeStatus.ifBlank { "Starting inference…" } else nativeStatus + " · " + partial.trim().split(Regex("\\s+")).size + " words"
                                            }
                                        }
                                    }.getOrElse { "Generation failed safely: " + (it.message ?: "unknown error") }
                                    if (assistantIndex in messages.indices) messages[assistantIndex] = Message(generated, false)
                                    if (imageForPrompt.isNotBlank()) { selectedImagePath = ""; selectedImageName = "" }
                                    val sourceFooter = buildString {
                                        if (sources.isNotEmpty()) {
                                            append("\n\nSources:\n")
                                            sources.forEachIndexed { index, source -> append("[${index+1}] ${source.title} — ${source.url}\n") }
                                            append("Search status: Success · ${sources.size} sources · " + sources.firstOrNull()?.provider.orEmpty())
                                        } else if (searchError != null) {
                                            append("\n\nWeb search status: Failed — ${searchError.take(220)}")
                                            append("\nThe response above was generated without live web sources.")
                                        } else if (shouldSearch) {
                                            append("\n\nWeb search status: No results found.")
                                        }
                                    }
                                    if (assistantIndex in messages.indices) messages[assistantIndex] = Message(generated + sourceFooter, false)
                                    contextUsed = withContext(Dispatchers.IO) { engine.countTokens(messages.joinToString("\n") { it.body }).coerceAtLeast(0) }
                                    persistHistory()
                                    } catch (e: Exception) {
                                        messages.add(Message("Inference error: " + (e.message ?: "unknown error"), false))
                                        persistHistory()
                                    } finally {
                                        activityStatus = ""
                                        isGenerating = false
                                    }
                                }
                            }
                        }
                    }, search = {
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://duckduckgo.com/?q=" + Uri.encode(prompt))))
                    }, createDoc = { pdfSaver.launch("Conversation.pdf") })
                    Page.Chats -> ChatsPage(chats, historyQuery, { historyQuery = it }, onOpen = { title -> openChat(title) }, onDelete = { title ->
                        val index = chats.indexOf(title)
                        if (index >= 0) {
                            val id = chatIds.getOrNull(index)
                            if (id != null) prefs.edit().remove("thread_$id").apply()
                            chats.removeAt(index)
                            if (index < chatIds.size) chatIds.removeAt(index)
                            chatTitleToId.remove(title)
                            persistChatIndex()
                        }
                    })
                    Page.Files -> DocumentsPage(docs, onAdd = { attachmentPicker.launch(arrayOf("*/*")) }, onCreatePdf = { pdfSaver.launch("Conversation.pdf") }, onCreateDocx = { docxSaver.launch("Conversation.docx") }, onCreateXlsx = { xlsxSaver.launch("Conversation.xlsx") }, onCreatePptx = { pptxSaver.launch("Conversation.pptx") }, onOpen = { notice = "Generated file: $it" })
                    Page.Downloads -> DownloadsPage(downloadInfos, onCancel = { WorkManager.getInstance(context).cancelWorkById(it) })
                    Page.Documents -> DocumentsPage(docs, onAdd = { attachmentPicker.launch(arrayOf("*/*")) }, onCreatePdf = { pdfSaver.launch("Conversation.pdf") }, onCreateDocx = { docxSaver.launch("Conversation.docx") }, onCreateXlsx = { xlsxSaver.launch("Conversation.xlsx") }, onCreatePptx = { pptxSaver.launch("Conversation.pptx") }, onOpen = { notice = it })
                    Page.Models -> ModelsPage(models, if (engineReady) selectedModel else "", onImport = { showImportDialog = true }, onDownload = { repo, file -> enqueueModelDownload(repo, file) }, onOpenDownloads = { page = Page.Downloads }, onAddMmproj = { model -> pendingModelPath = model.path; mmprojPicker.launch(arrayOf("*/*")) }, onRemoveMmproj = { model -> model.mmprojPath?.let { File(it).delete() }; val updated = readModel(File(model.path)); models.removeAll { it.path == model.path }; models.add(updated); if (selectedModel == model.name) { engine.unload(); engineReady = false; selectedModel = ""; prefs.edit().remove("active_model").remove("active_model_path").apply() }; notice = "Vision projector removed. Activate the model again if needed." }, onActivate = { model ->
                        autoRestoreAttempted = true
                        modelLoadInProgress = true
                        engineReady = false
                        notice = "Loading ${model.name}…"
                        scope.launch {
                            try {
                                val ok = withContext(Dispatchers.IO) {
                                    val threads = cpuThreads.coerceIn(1, Runtime.getRuntime().availableProcessors().coerceAtLeast(1))
                                    val requestedContext = contextLimit.coerceIn(2048, model.context.coerceAtLeast(2048))
                                    val firstTry = runCatching { engine.load(model.path, model.mmprojPath ?: "", requestedContext, 0, threads) }.getOrDefault(false)
                                    if (firstTry || requestedContext <= 2048) firstTry else runCatching { engine.load(model.path, model.mmprojPath ?: "", 2048, 0, threads) }.getOrDefault(false)
                                }
                                if (ok) {
                                    selectedModel = model.name; engineReady = true
                                    prefs.edit().putString("active_model", selectedModel).putString("active_model_path", model.path).putInt("context", contextLimit).apply()
                                    notice = "${model.name} loaded. Ready for offline chat."
                                } else { engineReady = false; selectedModel = ""
                                    prefs.edit().remove("active_model").remove("active_model_path").apply()
                                    notice = "Model load failed; active status cleared. " + engine.lastError().take(180) }
                            } catch (e: Exception) {
                                engineReady = false
                                selectedModel = ""
                                prefs.edit().remove("active_model").remove("active_model_path").apply()
                                notice = "Model activation failed; active status cleared: " + (e.message ?: "unknown error")
                            } finally { modelLoadInProgress = false }
                        }
                    }, onRemove = { model ->
                        if (selectedModel == model.name) {
                            engine.unload()
                            engineReady = false
                            selectedModel = ""
                            prefs.edit().remove("active_model").remove("active_model_path").apply()
                        }
                        File(model.path).delete()
                        model.mmprojPath?.let { File(it).delete() }
                        models.remove(model)
                    })
                    Page.Settings -> SettingsPage(
                        dark = dark,
                        setDark = { value: Boolean -> dark = value; prefs.edit().putBoolean("dark", value).apply() },
                        fontScale = fontScale,
                        setFontScale = { value: Float -> fontScale = value; prefs.edit().putFloat("font_scale", value).apply() },
                        temperature = temperature,
                        setTemperature = { value: Float -> temperature = value; prefs.edit().putFloat("temperature", value).apply() },
                        maxTokens = maxTokens,
                        setMaxTokens = { value: Int -> maxTokens = value; prefs.edit().putInt("max_tokens", value).apply() },
                        context = contextLimit,
                        setContext = { value: Int -> contextLimit = value; prefs.edit().putInt("context", value).apply() },
                        cpuThreads = cpuThreads,
                        setCpuThreads = { value: Int -> cpuThreads = value; prefs.edit().putInt("cpu_threads", value).apply() },
                        search = searchEnabled,
                        setSearch = { value: Boolean -> searchEnabled = value; prefs.edit().putBoolean("search", value).apply() },
                        searchEngine = searchEngine,
                        setSearchEngine = { value: String -> searchEngine = value; prefs.edit().putString("search_engine", value).apply() },
                        exaApiKey = exaApiKey,
                        setExaApiKey = { value: String -> exaApiKey = value; prefs.edit().putString("exa_api_key_enc", encryptSecret(context, value)).apply() },
                        auto = autoSearch,
                        setAuto = { value: Boolean -> autoSearch = value; prefs.edit().putBoolean("auto_search", value).apply() },
                        citations = citations,
                        setCitations = { value: Boolean -> citations = value; prefs.edit().putBoolean("citations", value).apply() },
                        onImport = { page = Page.Models }
                    )
                    Page.About -> AboutPage()
                }
                if (isImportingModel) {
                    Box(
                        Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.32f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Surface(
                            shape = RoundedCornerShape(20.dp),
                            tonalElevation = 6.dp,
                            shadowElevation = 8.dp,
                            modifier = Modifier.padding(28.dp).fillMaxWidth(0.82f)
                        ) {
                            Row(
                                Modifier.padding(horizontal = 22.dp, vertical = 20.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(16.dp)
                            ) {
                                CircularProgressIndicator(modifier = Modifier.size(28.dp), strokeWidth = 3.dp)
                                Column(Modifier.weight(1f)) {
                                    Text("Model is importing", fontWeight = FontWeight.SemiBold)
                                    Spacer(Modifier.height(4.dp))
                                    Text(importStatus, fontSize = 12.sp, color = MaterialTheme.colorScheme.secondary)
                                    Text("Please keep the app open.", fontSize = 11.sp, color = MaterialTheme.colorScheme.secondary)
                                }
                            }
                        }
                    }
                }
                if (showImportDialog) {
                    AlertDialog(
                        onDismissRequest = { showImportDialog = false },
                        title = { Text("Import GGUF model") },
                        text = {
                            Column {
                                Text("Does this model use a separate vision projector?")
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text("Multimodal support", modifier = Modifier.weight(1f))
                                    Switch(checked = importMultimodal, onCheckedChange = { importMultimodal = it })
                                }
                                if (importMultimodal) Text("You will select the model GGUF, then its matching mmproj GGUF.", fontSize = 12.sp)
                            }
                        },
                        confirmButton = { TextButton(onClick = { showImportDialog = false; modelPicker.launch(arrayOf("*/*")) }) { Text("Continue") } },
                        dismissButton = { TextButton(onClick = { showImportDialog = false }) { Text("Cancel") } }
                    )
                }
                if (notice.isNotBlank()) {
                    Snackbar(modifier = Modifier.align(Alignment.BottomCenter).padding(12.dp), action = { TextButton(onClick = { notice = "" }) { Text("Dismiss") } }) { Text(notice) }
                }
            }
        }
        }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChatPage(messages: List<Message>, prompt: String, onPrompt: (String) -> Unit, model: String, contextLimit: Int, contextUsed: Int, generating: Boolean, activityStatus: String, searchEnabled: Boolean, setSearchEnabled: (Boolean) -> Unit, thinkingEnabled: Boolean, setThinkingEnabled: (Boolean) -> Unit, thinkingLevel: String, setThinkingLevel: (String) -> Unit, attachment: () -> Unit, imageAttachment: () -> Unit, onEdit: (Int, String) -> Unit, onRegenerate: (Int) -> String?, send: () -> Unit, search: () -> Unit, createDoc: () -> Unit) {
    var plusMenu by remember { mutableStateOf(false) }
    var thinkingMenu by remember { mutableStateOf(false) }
    var editingIndex by remember { mutableIntStateOf(-1) }
    var editedResponse by remember { mutableStateOf("") }
    val context = LocalContext.current
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    val scope = rememberCoroutineScope()
    Column(Modifier.fillMaxSize()) {
        if (messages.isEmpty()) {
            Column(Modifier.weight(1f).fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                Text("Hello!", fontSize = 29.sp, fontWeight = FontWeight.SemiBold)
                Text("How can I help you today?", color = MaterialTheme.colorScheme.secondary)
                Spacer(Modifier.height(24.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { Suggestion("Ask anything") { onPrompt("Explain ") }; Suggestion("Search the web", search) }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { Suggestion("Summarize a file", attachment); Suggestion("Create document", createDoc) }
            }
        } else {
            LazyColumn(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp), contentPadding = PaddingValues(vertical = 16.dp)) {
                items(messages.size) { index ->
                    val message = messages[index]
                    Column(Modifier.fillMaxWidth(), horizontalAlignment = if (message.user) Alignment.End else Alignment.Start) {
                        val sourceMarker = message.body.lastIndexOf("\n\nSources:\n")
                        val failureMarker = message.body.lastIndexOf("\n\nWeb search status:")
                        val marker = maxOf(sourceMarker, failureMarker)
                        val visibleBody = if (marker >= 0) message.body.substring(0, marker) else message.body
                        Surface(color = if (message.user) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant, shape = RoundedCornerShape(18.dp)) {
                            Text(visibleBody, Modifier.widthIn(max = 310.dp).padding(14.dp))
                        }
                        if (!message.user && sourceMarker >= 0) {
                            val sourceBlock = message.body.substring(sourceMarker + "\n\nSources:\n".length)
                            val sourceLines = sourceBlock.lines().filter { it.startsWith("[") && it.contains(" — https://") || it.startsWith("[") && it.contains(" — http://") }
                            if (sourceLines.isNotEmpty()) {
                                Column(Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, top = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text("WEB SOURCES · ${sourceLines.size}", fontSize = 10.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.secondary)
                                    sourceLines.forEach { line ->
                                        val url = Regex("https?://\\S+").find(line)?.value?.trimEnd('.', ',', ')', ']') ?: ""
                                        val title = line.substringAfter("] ").substringBefore(" — ")
                                        if (url.isNotBlank()) Surface(
                                            color = MaterialTheme.colorScheme.surface,
                                            shape = RoundedCornerShape(10.dp),
                                            modifier = Modifier.fillMaxWidth().clickable { runCatching { openUrl(context, url) } }
                                        ) {
                                            Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                                                Icon(Icons.Outlined.Language, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(16.dp))
                                                Spacer(Modifier.width(8.dp))
                                                Text(title, Modifier.weight(1f), fontSize = 12.sp, maxLines = 2, color = MaterialTheme.colorScheme.primary)
                                                Icon(Icons.Outlined.OpenInNew, "Open source", modifier = Modifier.size(14.dp), tint = MaterialTheme.colorScheme.secondary)
                                            }
                                        }
                                    }
                                    Text(sourceBlock.lineSequence().firstOrNull { it.startsWith("Search status:") }.orEmpty(), fontSize = 10.sp, color = MaterialTheme.colorScheme.secondary)
                                }
                            }
                        } else if (!message.user && failureMarker >= 0) {
                            Text(message.body.substring(failureMarker + 2), Modifier.padding(start = 6.dp), fontSize = 11.sp, color = MaterialTheme.colorScheme.error)
                        }
                        if (!message.user) {
                            Row(Modifier.padding(start = 4.dp, top = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                                IconButton(onClick = { clipboard.setPrimaryClip(ClipData.newPlainText("Local AI response", message.body)) }, modifier = Modifier.size(32.dp)) { Icon(Icons.Outlined.ContentCopy, "Copy response", modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.secondary) }
                                IconButton(onClick = { editingIndex = index; editedResponse = message.body }, modifier = Modifier.size(32.dp)) { Icon(Icons.Outlined.Edit, "Edit response", modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.secondary) }
                                IconButton(onClick = { val retry = onRegenerate(index); if (retry != null) { onPrompt(retry); scope.launch { delay(120); send() } } }, enabled = !generating, modifier = Modifier.size(32.dp)) { Icon(Icons.Outlined.Refresh, "Regenerate response", modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.secondary) }
                            }
                        }
                    }
                }
                if (generating) item {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp), modifier = Modifier.padding(vertical = 4.dp)) {
                        CircularProgressIndicator(modifier = Modifier.size(15.dp), strokeWidth = 2.dp)
                        Text(activityStatus.ifBlank { "Thinking…" }, color = MaterialTheme.colorScheme.secondary, fontSize = 12.sp)
                    }
                }
            }
        }
        if (editingIndex >= 0) {
            AlertDialog(
                onDismissRequest = { editingIndex = -1 },
                title = { Text("Edit response") },
                text = { OutlinedTextField(value = editedResponse, onValueChange = { editedResponse = it }, modifier = Modifier.fillMaxWidth(), minLines = 4, maxLines = 12) },
                confirmButton = { TextButton(onClick = { onEdit(editingIndex, editedResponse); editingIndex = -1 }) { Text("Save") } },
                dismissButton = { TextButton(onClick = { editingIndex = -1 }) { Text("Cancel") } }
            )
        }
        Surface(tonalElevation = 2.dp) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Context", fontSize = 11.sp, color = MaterialTheme.colorScheme.secondary)
                    Spacer(Modifier.width(8.dp))
                    LinearProgressIndicator(progress = { (contextUsed.toFloat() / contextLimit.coerceAtLeast(2048)).coerceIn(0f, 1f) }, modifier = Modifier.weight(1f).height(4.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("$contextUsed / $contextLimit tokens · ${(contextUsed * 100 / contextLimit.coerceAtLeast(2048)).coerceIn(0,100)}%", fontSize = 11.sp)
                }
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box {
                        IconButton(onClick = { plusMenu = true }, enabled = !generating) { Icon(Icons.Outlined.AddCircleOutline, "More options", tint = MaterialTheme.colorScheme.primary) }
                        DropdownMenu(expanded = plusMenu, onDismissRequest = { plusMenu = false }) {
                            DropdownMenuItem(text = { Text("Add file") }, leadingIcon = { Icon(Icons.Outlined.AttachFile, null) }, onClick = { plusMenu = false; attachment() })
                            DropdownMenuItem(text = { Text("Insert image") }, leadingIcon = { Icon(Icons.Outlined.Image, null) }, onClick = { plusMenu = false; imageAttachment() })
                            HorizontalDivider()
                            DropdownMenuItem(text = { Text(if (searchEnabled) "Web search · On" else "Web search · Off") }, leadingIcon = { Icon(Icons.Outlined.Language, null) }, trailingIcon = { Switch(checked = searchEnabled, onCheckedChange = setSearchEnabled) }, onClick = { setSearchEnabled(!searchEnabled) })
                            DropdownMenuItem(text = { Text(if (thinkingEnabled) "Thinking mode · On" else "Thinking mode · Off") }, leadingIcon = { Icon(Icons.Outlined.Psychology, null) }, trailingIcon = { Switch(checked = thinkingEnabled, onCheckedChange = setThinkingEnabled) }, onClick = { setThinkingEnabled(!thinkingEnabled) })
                            DropdownMenuItem(text = { Text("Thinking level · " + thinkingLevel) }, leadingIcon = { Icon(Icons.Outlined.Tune, null) }, onClick = { plusMenu = false; thinkingMenu = true })
                            DropdownMenuItem(text = { Text("Create document") }, leadingIcon = { Icon(Icons.Outlined.Description, null) }, onClick = { plusMenu = false; createDoc() })
                        }
                        DropdownMenu(expanded = thinkingMenu, onDismissRequest = { thinkingMenu = false }) {
                            listOf("Low", "Medium", "High").forEach { level -> DropdownMenuItem(text = { Text(if (thinkingLevel == level) "✓ " + level else level) }, onClick = { setThinkingLevel(level); thinkingMenu = false; plusMenu = false }) }
                        }
                    }
                    OutlinedTextField(value = prompt, onValueChange = onPrompt, modifier = Modifier.weight(1f), placeholder = { Text("Message Local AI…") }, shape = RoundedCornerShape(24.dp), maxLines = 5)
                    IconButton(onClick = send, enabled = prompt.isNotBlank() && !generating) { Icon(Icons.Outlined.Send, "Send") }
                }
                Row(Modifier.fillMaxWidth().padding(start = 4.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(if (searchEnabled) "Web search on" else "Web search off", fontSize = 10.sp, color = MaterialTheme.colorScheme.secondary)
                    Text(if (thinkingEnabled) "Thinking: " + thinkingLevel else "Thinking off", fontSize = 10.sp, color = MaterialTheme.colorScheme.secondary)
                }
            }
        }
    }
}
@Composable private fun Suggestion(label: String, onClick: () -> Unit) {
    OutlinedButton(onClick = onClick, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)) { Text(label, fontSize = 12.sp) }
}

@Composable
private fun ModelsPage(models: List<LocalModel>, active: String, onImport: () -> Unit, onDownload: (String, String) -> Unit, onOpenDownloads: () -> Unit, onAddMmproj: (LocalModel) -> Unit, onRemoveMmproj: (LocalModel) -> Unit, onActivate: (LocalModel) -> Unit, onRemove: (LocalModel) -> Unit) {
    val context = LocalContext.current
    var tab by remember { mutableIntStateOf(0) }
    var editingModel by remember { mutableStateOf<LocalModel?>(null) }
    Column(Modifier.fillMaxSize().padding(18.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) { Text("Model manager", fontSize = 22.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f)); OutlinedButton(onClick = onOpenDownloads) { Icon(Icons.Outlined.Download, null); Spacer(Modifier.width(4.dp)); Text("Downloads") } }
        TabRow(selectedTabIndex = tab) { Tab(selected = tab == 0, onClick = { tab = 0 }, text = { Text("Installed") }); Tab(selected = tab == 1, onClick = { tab = 1 }, text = { Text("Model sources") }) }
        if (tab == 0) {
            if (models.isEmpty()) EmptyState("No models installed", "Import a GGUF file from your device.")
            LazyColumn(Modifier.weight(1f)) {
                items(models) { model ->
                    ListItem(headlineContent = { Text(model.name) }, supportingContent = { Text("${formatBytes(model.size)} · ${model.quant} · context ${model.context}" + if (model.mmprojPath != null) " · Vision ready" else "") }, overlineContent = { Text(if (active == model.name) "ACTIVE" else "INSTALLED") }, trailingContent = {
                        Row { IconButton(onClick = { editingModel = model }) { Icon(Icons.Outlined.Edit, "Edit model") }; if (active != model.name) IconButton(onClick = { onActivate(model) }) { Icon(Icons.Outlined.CheckCircleOutline, "Activate") }; IconButton(onClick = { onRemove(model) }) { Icon(Icons.Outlined.DeleteOutline, "Remove") } }
                    })
                    HorizontalDivider()
                }
            }
            Button(onClick = onImport, modifier = Modifier.fillMaxWidth()) { Icon(Icons.Outlined.Add, null); Spacer(Modifier.width(8.dp)); Text("Import GGUF model") }
            editingModel?.let { model ->
                AlertDialog(
                    onDismissRequest = { editingModel = null },
                    title = { Text("Edit model") },
                    text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(model.name, fontWeight = FontWeight.SemiBold)
                        Text(if (model.mmprojPath.isNullOrBlank()) "No vision projector attached." else "Vision projector: ${File(model.mmprojPath).name}")
                        OutlinedButton(onClick = { editingModel = null; onAddMmproj(model) }, modifier = Modifier.fillMaxWidth()) { Icon(Icons.Outlined.Add, null); Spacer(Modifier.width(6.dp)); Text(if (model.mmprojPath.isNullOrBlank()) "Add / import mmproj" else "Replace mmproj") }
                        if (!model.mmprojPath.isNullOrBlank()) OutlinedButton(onClick = { editingModel = null; onRemoveMmproj(model) }, modifier = Modifier.fillMaxWidth()) { Icon(Icons.Outlined.DeleteOutline, null); Spacer(Modifier.width(6.dp)); Text("Remove mmproj") }
                    } },
                    confirmButton = { TextButton(onClick = { editingModel = null }) { Text("Done") } }
                )
            }
        } else {
            var query by remember { mutableStateOf("Qwen 3") }
            var results by remember { mutableStateOf<List<HfModel>>(emptyList()) }
            var busy by remember { mutableStateOf(false) }
            var status by remember { mutableStateOf("") }
            val scope = rememberCoroutineScope()
            OutlinedTextField(value = query, onValueChange = { query = it }, modifier = Modifier.fillMaxWidth(), singleLine = true, label = { Text("Search Hugging Face GGUF models") })
            Button(onClick = {
                busy = true; status = "Searching…"
                scope.launch {
                    val found = withContext(Dispatchers.IO) { runCatching { HuggingFaceRepository.search(query) } }
                    found.onSuccess { results = it; status = if (it.isEmpty()) "No GGUF repositories found." else "${it.size} repositories found." }
                        .onFailure { status = it.message ?: "Search failed" }
                    busy = false
                }
            }, enabled = query.isNotBlank() && !busy, modifier = Modifier.fillMaxWidth()) { Text(if (busy) "Searching…" else "Search") }
            Text(status, fontSize = 12.sp, color = MaterialTheme.colorScheme.secondary)
            LazyColumn(Modifier.weight(1f)) {
                items(results) { repo ->
                    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                        Text(repo.id, fontWeight = FontWeight.SemiBold)
                        if (repo.files.isEmpty()) Text("No GGUF files listed.", fontSize = 12.sp, color = MaterialTheme.colorScheme.secondary)
                        repo.files.take(5).forEach { file ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(file, Modifier.weight(1f), fontSize = 11.sp, maxLines = 2)
                                TextButton(onClick = {
                                    onDownload(repo.id, file)
                                    status = "Added to background download manager."
                                }) { Text("Download") }
                            }
                        }
                    }
                    HorizontalDivider()
                }
            }
            OutlinedButton(onClick = { openUrl(context, "https://modelscope.cn/models?tasks=text-generation") }, modifier = Modifier.fillMaxWidth()) { Text("Browse ModelScope") }
        }
    }
}

@Composable
private fun DownloadsPage(infos: List<WorkInfo>, onCancel: (UUID) -> Unit) {
    val active = infos.filter { it.state == WorkInfo.State.RUNNING || it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED }
    val finished = infos.filter { it.state == WorkInfo.State.SUCCEEDED || it.state == WorkInfo.State.FAILED || it.state == WorkInfo.State.CANCELLED }
    LazyColumn(Modifier.fillMaxSize().padding(18.dp)) {
        item {
            Text("Download manager", fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
            Text("Model downloads continue in the background with a persistent Android notification.", fontSize = 12.sp, color = MaterialTheme.colorScheme.secondary)
            SectionTitle("ACTIVE & QUEUED")
        }
        if (active.isEmpty()) item { EmptyState("No active downloads", "Start a model download from Model manager.") }
        items(active, key = { it.id.toString() }) { info ->
            val progress = info.progress.getInt("progress", 0)
            val file = info.progress.getString(ModelDownloadWorker.KEY_FILE) ?: info.tags.firstOrNull { it.startsWith("model-file:") }?.removePrefix("model-file:") ?: "Model"
            Column(Modifier.fillMaxWidth().padding(vertical = 10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(file, fontWeight = FontWeight.Medium)
                        Text(if (info.state == WorkInfo.State.ENQUEUED) "Queued" else if (info.state == WorkInfo.State.BLOCKED) "Waiting" else "Downloading · $progress%", fontSize = 12.sp, color = MaterialTheme.colorScheme.secondary)
                    }
                    TextButton(onClick = { onCancel(info.id) }) { Text("Cancel") }
                }
                LinearProgressIndicator(progress = { progress / 100f }, modifier = Modifier.fillMaxWidth())
                val downloaded = info.progress.getLong("downloaded", 0L)
                val total = info.progress.getLong("total", -1L)
                Text(if (total > 0) "${formatBytes(downloaded)} / ${formatBytes(total)}" else formatBytes(downloaded), fontSize = 11.sp, color = MaterialTheme.colorScheme.secondary)
            }
            HorizontalDivider()
        }
        item { SectionTitle("RECENT") }
        items(finished, key = { "finished-${it.id}" }) { info ->
            val file = info.outputData.getString(ModelDownloadWorker.KEY_FILE) ?: info.tags.firstOrNull { it.startsWith("model-file:") }?.removePrefix("model-file:") ?: "Model"
            ListItem(
                headlineContent = { Text(file) },
                supportingContent = { Text(when (info.state) {
                    WorkInfo.State.SUCCEEDED -> "Completed"
                    WorkInfo.State.FAILED -> info.outputData.getString("error") ?: "Failed"
                    else -> "Cancelled"
                }) },
                leadingContent = { Icon(if (info.state == WorkInfo.State.SUCCEEDED) Icons.Outlined.CheckCircleOutline else Icons.Outlined.Download, null) }
            )
            HorizontalDivider()
        }
    }
}

@Composable
private fun SettingsPage(dark: Boolean, setDark: (Boolean) -> Unit, fontScale: Float, setFontScale: (Float) -> Unit, temperature: Float, setTemperature: (Float) -> Unit, maxTokens: Int, setMaxTokens: (Int) -> Unit, context: Int, setContext: (Int) -> Unit, cpuThreads: Int, setCpuThreads: (Int) -> Unit, search: Boolean, setSearch: (Boolean) -> Unit, searchEngine: String, setSearchEngine: (String) -> Unit, exaApiKey: String, setExaApiKey: (String) -> Unit, auto: Boolean, setAuto: (Boolean) -> Unit, citations: Boolean, setCitations: (Boolean) -> Unit, onImport: () -> Unit) {
    val appContext = LocalContext.current
    val activityManager = appContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
    val memoryInfo = ActivityManager.MemoryInfo().also { activityManager.getMemoryInfo(it) }
    val availableRam = formatBytes(memoryInfo.availMem)
    val totalRam = formatBytes(memoryInfo.totalMem)
    val maxThreads = Runtime.getRuntime().availableProcessors().coerceAtLeast(1).coerceAtMost(8)
    LazyColumn(Modifier.fillMaxSize().padding(18.dp)) {
        item { Text("Settings", fontSize = 22.sp, fontWeight = FontWeight.SemiBold); Spacer(Modifier.height(16.dp)); SectionTitle("MODEL & AI") }
        item { SettingRow("Active model", "Manage local GGUF models", onImport) }
        item { Text("Temperature · " + "%.2f".format(temperature)); Slider(value = temperature, onValueChange = setTemperature, valueRange = 0f..2f) }
        item { Text("Maximum output tokens · $maxTokens"); Slider(value = maxTokens.toFloat(), onValueChange = { setMaxTokens(it.toInt()) }, valueRange = 128f..4096f, steps = 30) }
        item { Spacer(Modifier.height(16.dp)); SectionTitle("PERFORMANCE & MEMORY") }
        item {
            Text("CPU threads · $cpuThreads / $maxThreads")
            Slider(value = cpuThreads.toFloat(), onValueChange = { setCpuThreads(it.toInt().coerceIn(1, maxThreads)) }, valueRange = 1f..maxThreads.toFloat(), steps = (maxThreads - 2).coerceAtLeast(0))
            Text("More threads can improve generation speed, but may increase heat and battery use. Applies when the model is next activated.", fontSize = 12.sp, color = MaterialTheme.colorScheme.secondary)
        }
        item {
            Text("Context / RAM allocation · $context tokens")
            Slider(value = context.toFloat(), onValueChange = { setContext(it.toInt()) }, valueRange = 2048f..16384f, steps = 6)
            Text("Available RAM: $availableRam · Total RAM: $totalRam", fontSize = 12.sp, color = MaterialTheme.colorScheme.secondary)
            Text("Larger context uses more memory. This is not a hard RAM cap; actual use also depends on model size and quantization.", fontSize = 12.sp, color = MaterialTheme.colorScheme.secondary)
        }
        item { Spacer(Modifier.height(16.dp)); SectionTitle("WEB SEARCH") }
        item { SwitchRow("Enable web search", "Use web search in chat when requested", search, setSearch) }
        item {
            Text("Search engine", fontWeight = FontWeight.Medium, modifier = Modifier.padding(top = 8.dp))
            Text("Choose a provider. Automatic tries You.com first, then DuckDuckGo. Exa requires your API key.", fontSize = 12.sp, color = MaterialTheme.colorScheme.secondary)
            Column {
                Row(Modifier.fillMaxWidth().clickable { setSearchEngine("AUTO") }.padding(vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = searchEngine == "AUTO", onClick = { setSearchEngine("AUTO") })
                    Column(Modifier.padding(start = 8.dp)) { Text("Automatic (recommended)"); Text("You.com → DuckDuckGo fallback", fontSize = 11.sp, color = MaterialTheme.colorScheme.secondary) }
                }
                Row(Modifier.fillMaxWidth().clickable { setSearchEngine("EXA") }.padding(vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = searchEngine == "EXA", onClick = { setSearchEngine("EXA") })
                    Text("Exa · API key required", modifier = Modifier.padding(start = 8.dp))
                }
                Row(Modifier.fillMaxWidth().clickable { setSearchEngine("YOU") }.padding(vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = searchEngine == "YOU", onClick = { setSearchEngine("YOU") })
                    Text("You.com · Free MCP, no key", modifier = Modifier.padding(start = 8.dp))
                }
                Row(Modifier.fillMaxWidth().clickable { setSearchEngine("DUCKDUCKGO") }.padding(vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = searchEngine == "DUCKDUCKGO", onClick = { setSearchEngine("DUCKDUCKGO") })
                    Text("DuckDuckGo · No key", modifier = Modifier.padding(start = 8.dp))
                }
            }
            OutlinedTextField(
                value = exaApiKey,
                onValueChange = setExaApiKey,
                modifier = Modifier.fillMaxWidth(),
                label = { Text("Exa API key") },
                placeholder = { Text("Paste Exa API key") },
                singleLine = true,
                visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                supportingText = { Text("Stored encrypted on this device. Only used when Exa is selected.", fontSize = 11.sp) }
            )
        }
        item { SwitchRow("Automatic search", "Search when current information is requested", auto, setAuto) }
        item { SwitchRow("Citations", "Show source references where available", citations, setCitations) }
        item { Spacer(Modifier.height(16.dp)); SectionTitle("APP APPEARANCE") }
        item { SwitchRow("Dark appearance", "Use a dark colour scheme", dark, setDark) }
        item { Text("App font size · " + (fontScale * 100).toInt() + "%", modifier = Modifier.padding(top = 12.dp)); Slider(value = fontScale, onValueChange = setFontScale, valueRange = 0.8f..1.4f, steps = 5); Text("Adjusts text size throughout the app.", fontSize = 12.sp, color = MaterialTheme.colorScheme.secondary) }
        item { Spacer(Modifier.height(16.dp)); SectionTitle("STORAGE & PRIVACY") }
        item { SettingRow("Language", "Bangla · Banglish · English") {} }
        item { SettingRow("Privacy & storage", "Local model and chat data are stored on device") {} }
        item { SettingRow("Background execution", "Android battery settings control background limits") {} }
    }
}
@Composable private fun ChatsPage(chats: List<String>, query: String, setQuery: (String) -> Unit, onOpen: (String) -> Unit, onDelete: (String) -> Unit) {
    Column(Modifier.fillMaxSize().padding(18.dp)) {
        Text("Chat history", fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
        OutlinedTextField(query, setQuery, Modifier.fillMaxWidth(), placeholder = { Text("Search conversations") }, leadingIcon = { Icon(Icons.Outlined.Search, null) }, singleLine = true)
        if (chats.isEmpty()) EmptyState("No conversations yet", "Your chats will appear here.")
        LazyColumn { items(chats.filter { it.contains(query, true) }) { title -> ListItem(headlineContent = { Text(title) }, supportingContent = { Text("Conversation") }, leadingContent = { Icon(Icons.Outlined.ChatBubbleOutline, null) }, trailingContent = { IconButton(onClick = { onDelete(title) }) { Icon(Icons.Outlined.DeleteOutline, "Delete") } }, modifier = Modifier.clickable { onOpen(title) }); HorizontalDivider() } }
    }
}

@Composable private fun DocumentsPage(docs: List<String>, onAdd: () -> Unit, onCreatePdf: () -> Unit, onCreateDocx: () -> Unit, onCreateXlsx: () -> Unit, onCreatePptx: () -> Unit, onOpen: (String) -> Unit) {
    Column(Modifier.fillMaxSize().padding(18.dp)) {
        Text("Files & documents", fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(12.dp))
        SettingRow("Generate PDF", "Create a printable conversation PDF", onCreatePdf)
        SettingRow("Create DOCX", "Editable Word document", onCreateDocx)
        SettingRow("Build XLSX", "Spreadsheet export", onCreateXlsx)
        SettingRow("Create PPTX", "PowerPoint presentation draft", onCreatePptx)
        SettingRow("Add file", "Attach PDF, DOCX, XLSX, PPTX, images or text", onAdd)
        SectionTitle("RECENT FILES")
        docs.forEach { ListItem(headlineContent = { Text(it) }, leadingContent = { Icon(Icons.Outlined.Description, null) }, modifier = Modifier.clickable { onOpen(it) }) }
    }
}

@Composable private fun AboutPage() {
    Column(Modifier.fillMaxSize().padding(24.dp)) { Text("Local AI", fontSize = 24.sp, fontWeight = FontWeight.SemiBold); Text("Version 0.2.0 · Android · ARM64"); Spacer(Modifier.height(12.dp)); Text("Offline-first local AI workspace. Model inference and advanced document formats are still under development.") }
}
@Composable private fun EmptyState(title: String, subtitle: String) { Column(Modifier.fillMaxWidth().padding(28.dp), horizontalAlignment = Alignment.CenterHorizontally) { Text(title, fontWeight = FontWeight.SemiBold); Text(subtitle, color = MaterialTheme.colorScheme.secondary, fontSize = 13.sp) } }
@Composable private fun SectionTitle(text: String) { Text(text, fontSize = 11.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.secondary, modifier = Modifier.padding(vertical = 10.dp)) }
@Composable private fun SettingRow(title: String, subtitle: String, onClick: () -> Unit) { ListItem(headlineContent = { Text(title) }, supportingContent = { Text(subtitle) }, trailingContent = { Icon(Icons.Outlined.ChevronRight, null) }, modifier = Modifier.clickable(onClick = onClick)) }
@Composable private fun SwitchRow(title: String, subtitle: String, checked: Boolean, onChange: (Boolean) -> Unit) { ListItem(headlineContent = { Text(title) }, supportingContent = { Text(subtitle) }, trailingContent = { Switch(checked, onChange) }) }


private fun encryptSecret(context: Context, value: String): String {
    if (value.isBlank()) return ""
    return runCatching {
        val keyStore = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val alias = "local_ai_exa_key"
        val key = if (keyStore.containsAlias(alias)) keyStore.getKey(alias, null) as java.security.Key else {
            val generator = javax.crypto.KeyGenerator.getInstance(android.security.keystore.KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            val spec = android.security.keystore.KeyGenParameterSpec.Builder(alias,
                android.security.keystore.KeyProperties.PURPOSE_ENCRYPT or android.security.keystore.KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true).build()
            generator.init(spec)
            generator.generateKey()
        }
        val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, key)
        val encrypted = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        android.util.Base64.encodeToString(cipher.iv + encrypted, android.util.Base64.NO_WRAP)
    }.getOrDefault("")
}
private fun decryptSecret(context: Context, stored: String): String {
    if (stored.isBlank()) return ""
    return runCatching {
        val keyStore = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val key = keyStore.getKey("local_ai_exa_key", null) as java.security.Key
        val payload = android.util.Base64.decode(stored, android.util.Base64.NO_WRAP)
        val iv = payload.copyOfRange(0, 12)
        val encrypted = payload.copyOfRange(12, payload.size)
        val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(javax.crypto.Cipher.DECRYPT_MODE, key, javax.crypto.spec.GCMParameterSpec(128, iv))
        String(cipher.doFinal(encrypted), Charsets.UTF_8)
    }.getOrDefault("")
}

private fun copyImageForVision(context: Context, uri: Uri, target: File) {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) } ?: error("Cannot read image.")
    require(bounds.outWidth > 0 && bounds.outHeight > 0) { "Unsupported or corrupt image." }
    var sample = 1
    while (bounds.outWidth / sample > 2400 || bounds.outHeight / sample > 2400) sample *= 2
    val options = BitmapFactory.Options().apply { inSampleSize = sample; inPreferredConfig = Bitmap.Config.RGB_565 }
    val decoded = context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) } ?: error("Could not decode image.")
    val scale = minOf(1.0, 1600.0 / maxOf(decoded.width, decoded.height))
    val resized = if (scale < 1.0) Bitmap.createScaledBitmap(decoded, (decoded.width * scale).toInt().coerceAtLeast(1), (decoded.height * scale).toInt().coerceAtLeast(1), true) else decoded
    target.outputStream().use { out -> if (!resized.compress(Bitmap.CompressFormat.JPEG, 88, out)) error("Could not encode resized image.") }
    if (resized !== decoded) resized.recycle()
    decoded.recycle()
}
private fun readModel(file: File): LocalModel {
    val header = ByteArray(4096)
    val n = file.inputStream().use { it.read(header) }
    val magic = if (n >= 4) String(header, 0, 4, Charsets.US_ASCII) else ""
    require(magic == "GGUF") { "Invalid GGUF file header" }
    val sample = String(header, 0, n.coerceAtLeast(0), Charsets.ISO_8859_1)
    val ctx = Regex("context_length.{0,16}?([0-9]{3,6})").find(sample)?.groupValues?.get(1)?.toIntOrNull() ?: 4096
    val quant = Regex("Q[0-9]_[A-Z0-9_]+").find(sample)?.value ?: "GGUF"
    val mmproj = File(file.parentFile, file.nameWithoutExtension + ".mmproj.gguf").takeIf { it.isFile }?.absolutePath
    return LocalModel(file.nameWithoutExtension, file.absolutePath, file.length(), quant, ctx.coerceIn(2048, 131072), mmproj)
}
private fun queryName(context: Context, uri: Uri): String? = context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
private fun formatBytes(bytes: Long): String = if (bytes >= 1024L*1024*1024) "${"%.1f".format(bytes / (1024.0*1024*1024))} GB" else "${"%.0f".format(bytes / (1024.0*1024))} MB"
private fun saveStringList(prefs: android.content.SharedPreferences, key: String, list: List<String>) { val a = JSONArray(); list.forEach { a.put(it) }; prefs.edit().putString(key, a.toString()).apply() }
private fun openUrl(context: Context, url: String) { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
private fun writePdf(context: Context, uri: Uri, title: String, content: String) {
    val pdf = PdfDocument()
    val paint = Paint().apply { textSize = 12f; color = android.graphics.Color.BLACK }
    val lines = content.lines().flatMap { line -> if (line.length < 90) listOf(line) else line.chunked(88) }
    var pageNumber = 1
    var y = 52
    var pageInfo = PdfDocument.PageInfo.Builder(595, 842, pageNumber).create()
    var currentPage = pdf.startPage(pageInfo)
    var canvas = currentPage.canvas
    canvas.drawText(title, 40f, 40f, Paint(paint).apply { textSize = 18f; isFakeBoldText = true })
    for (line in lines) {
        if (y > 800) {
            pdf.finishPage(currentPage)
            pageNumber++
            pageInfo = PdfDocument.PageInfo.Builder(595, 842, pageNumber).create()
            currentPage = pdf.startPage(pageInfo)
            canvas = currentPage.canvas
            y = 48
        }
        canvas.drawText(line.take(100), 40f, y.toFloat(), paint)
        y += 18
    }
    pdf.finishPage(currentPage)
    context.contentResolver.openOutputStream(uri)?.use { pdf.writeTo(it) } ?: error("Cannot write output file")
    pdf.close()
}
