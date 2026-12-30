package com.akib.localai

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import androidx.work.Data
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

class ModelDownloadWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {
    companion object {
        const val TAG = "model-download"
        const val KEY_REPO = "repo"
        const val KEY_FILE = "file"
        const val KEY_PATH = "path"
        private const val CHANNEL = "model_downloads"
        private const val NOTIFICATION_ID = 4102
    }

    override suspend fun doWork(): Result {
        val repo = inputData.getString(KEY_REPO) ?: return Result.failure()
        val fileName = inputData.getString(KEY_FILE) ?: return Result.failure()
        val safeName = (repo.replace("/", "_") + "_" + fileName.substringAfterLast("/"))
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
        val directory = File(applicationContext.filesDir, "models").apply { mkdirs() }
        val target = File(directory, safeName)
        val partial = File(directory, "$safeName.part")
        return try {
            setForeground(foregroundInfo("Connecting to Hugging Face", 0, true))
            val encoded = fileName.split("/").joinToString("/") {
                URLEncoder.encode(it, "UTF-8").replace("+", "%20")
            }
            val url = URL("https://huggingface.co/$repo/resolve/main/$encoded?download=true")
            val existing = if (partial.exists()) partial.length() else 0L
            val connection = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 30000
                readTimeout = 60000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "LocalAI-Android")
                if (existing > 0) setRequestProperty("Range", "bytes=$existing-")
            }
            try {
                val code = connection.responseCode
                if (code !in 200..299) return Result.retry()
                val append = code == HttpURLConnection.HTTP_PARTIAL && existing > 0
                val total = (connection.getHeaderFieldLong("Content-Length", -1L)).let {
                    if (it < 0) -1L else it + if (append) existing else 0L
                }
                if (!append && partial.exists()) partial.delete()
                var downloaded = if (append) existing else 0L
                connection.inputStream.use { input ->
                    partial.outputStream().buffered().use { raw ->
                        val output = if (append) java.io.FileOutputStream(partial, true).buffered() else raw
                        if (append) {
                            output.use { out ->
                                val buffer = ByteArray(256 * 1024)
                                while (true) {
                                    if (isStopped) throw InterruptedException("Download cancelled")
                                    val n = input.read(buffer)
                                    if (n < 0) break
                                    out.write(buffer, 0, n)
                                    downloaded += n
                                    val percent = if (total > 0) ((downloaded * 100) / total).toInt().coerceIn(0, 99) else 0
                                    setProgress(Data.Builder().putInt("progress", percent).putLong("downloaded", downloaded).putLong("total", total).build())
                                    setForeground(foregroundInfo("Downloading $fileName · $percent%", percent, total > 0))
                                }
                            }
                        } else {
                            val buffer = ByteArray(256 * 1024)
                            while (true) {
                                if (isStopped) throw InterruptedException("Download cancelled")
                                val n = input.read(buffer)
                                if (n < 0) break
                                raw.write(buffer, 0, n)
                                downloaded += n
                                val percent = if (total > 0) ((downloaded * 100) / total).toInt().coerceIn(0, 99) else 0
                                setProgress(Data.Builder().putInt("progress", percent).putLong("downloaded", downloaded).putLong("total", total).build())
                                setForeground(foregroundInfo("Downloading $fileName · $percent%", percent, total > 0))
                            }
                        }
                    }
                }
            } finally { connection.disconnect() }
            val valid = partial.length() >= 4 && partial.inputStream().use { input ->
                val magic = ByteArray(4); input.read(magic) == 4 && String(magic, Charsets.US_ASCII) == "GGUF"
            }
            if (!valid) {
                partial.delete()
                return Result.failure(Data.Builder().putString("error", "Downloaded file is not a valid GGUF model").build())
            }
            if (target.exists()) target.delete()
            if (!partial.renameTo(target)) {
                partial.copyTo(target, overwrite = true)
                partial.delete()
            }
            Result.success(Data.Builder().putString(KEY_PATH, target.absolutePath).build())
        } catch (e: InterruptedException) {
            Result.failure()
        } catch (e: Exception) {
            Result.failure(Data.Builder().putString("error", e.message ?: "Download failed").build())
        }
    }

    private fun foregroundInfo(text: String, progress: Int, determinate: Boolean): ForegroundInfo {
        val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "Model downloads", NotificationManager.IMPORTANCE_LOW))
        }
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Local AI · Model download")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, progress, !determinate)
            .build()
        return if (Build.VERSION.SDK_INT >= 29) {
            ForegroundInfo(NOTIFICATION_ID, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else ForegroundInfo(NOTIFICATION_ID, notification)
    }
}
