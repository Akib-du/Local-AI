package com.akib.localai

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import androidx.work.Data
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlinx.coroutines.CancellationException
import android.os.SystemClock
import android.util.Log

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
        val repo = inputData.getString(KEY_REPO)?.trim()?.trim('/') ?: return Result.failure()
        val fileName = inputData.getString(KEY_FILE)?.trim()?.trimStart('/') ?: return Result.failure()
        if (repo.isBlank() || fileName.isBlank() || !fileName.endsWith(".gguf", true)) {
            return Result.failure(Data.Builder().putString("error", "Invalid model repository or GGUF filename").build())
        }
        val safeName = (repo.replace("/", "_") + "_" + fileName.substringAfterLast("/"))
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
        val directory = File(applicationContext.filesDir, "models").apply { mkdirs() }
        val target = File(directory, safeName)
        val partial = File(directory, "$safeName.part")
        return try {
            try {
                setForeground(foregroundInfo("Connecting to Hugging Face", 0, false))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("LocalAI.Download", "Foreground notification unavailable; continuing as WorkManager work", e)
            }
            val encoded = fileName.split("/").joinToString("/") {
                URLEncoder.encode(it, "UTF-8").replace("+", "%20")
            }
            val url = URL("https://huggingface.co/$repo/resolve/main/$encoded?download=true")
            val existing = if (partial.isFile) partial.length() else 0L
            val connection = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 30000
                readTimeout = 120000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "LocalAI-Android/0.2")
                setRequestProperty("Accept-Encoding", "identity")
                if (existing > 0L) setRequestProperty("Range", "bytes=$existing-")
            }
            try {
                val code = connection.responseCode
                if (code == 404 || code == 401 || code == 403 || code == 400) {
                    partial.delete()
                    return Result.failure(Data.Builder().putString("error", "Hugging Face returned HTTP $code. Check repository access and filename.").build())
                }
                if (code == 408 || code == 429 || code >= 500) return Result.retry()
                if (code != HttpURLConnection.HTTP_OK && code != HttpURLConnection.HTTP_PARTIAL) {
                    return Result.failure(Data.Builder().putString("error", "Unexpected download response: HTTP $code").build())
                }
                val append = code == HttpURLConnection.HTTP_PARTIAL && existing > 0L
                if (existing > 0L && !append) partial.delete()
                val contentLength = connection.getHeaderFieldLong("Content-Length", -1L)
                val total = if (contentLength >= 0L) contentLength + if (append) existing else 0L else -1L
                var downloaded = if (append) existing else 0L
                var lastProgressPercent = -1
                var lastProgressTime = 0L
                connection.inputStream.use { input ->
                    java.io.FileOutputStream(partial, append).buffered(1024 * 1024).use { output ->
                        val buffer = ByteArray(256 * 1024)
                        while (true) {
                            if (isStopped) throw InterruptedException("Download cancelled")
                            val n = input.read(buffer)
                            if (n < 0) break
                            output.write(buffer, 0, n)
                            downloaded += n
                            val now = SystemClock.elapsedRealtime()
                            val percent = if (total > 0L) ((downloaded * 100L) / total).toInt().coerceIn(0, 99) else -1
                            if (percent != lastProgressPercent || now - lastProgressTime >= 1500L) {
                                setProgress(Data.Builder().putString(KEY_FILE, fileName).putInt("progress", percent.coerceAtLeast(0)).putLong("downloaded", downloaded).putLong("total", total).build())
                                val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                                runCatching {
                                    manager.notify(NOTIFICATION_ID, buildNotification("Downloading $fileName · ${if (percent >= 0) "$percent%" else formatDownloadBytes(downloaded)}", percent.coerceAtLeast(0), total > 0L))
                                }.onFailure { Log.w("LocalAI.Download", "Progress notification failed", it) }
                                lastProgressPercent = percent
                                lastProgressTime = now
                            }
                        }
                        output.flush()
                    }
                }
                if (total > 0L && downloaded != total) {
                    return Result.retry()
                }
            } finally { connection.disconnect() }
            if (isStopped) throw InterruptedException("Download cancelled")
            val valid = partial.length() >= 4L && partial.inputStream().use { input ->
                val magic = ByteArray(4)
                input.read(magic) == 4 && String(magic, Charsets.US_ASCII) == "GGUF"
            }
            if (!valid) {
                partial.delete()
                return Result.failure(Data.Builder().putString("error", "Downloaded file is not a valid GGUF model. The selected file may be a Git LFS pointer or non-model file.").build())
            }
            if (target.exists() && !target.delete()) error("Could not replace existing model file")
            if (!partial.renameTo(target)) {
                partial.copyTo(target, overwrite = true)
                if (!partial.delete()) partial.deleteOnExit()
            }
            Result.success(Data.Builder().putString(KEY_PATH, target.absolutePath).putString(KEY_FILE, fileName).build())
        } catch (e: InterruptedException) {
            Result.failure()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("LocalAI.Download", "Model download failed", e)
            Result.failure(Data.Builder().putString("error", e.message ?: "Download failed").build())
        }
    }

    private fun foregroundInfo(text: String, progress: Int, determinate: Boolean): ForegroundInfo {
        val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "Model downloads", NotificationManager.IMPORTANCE_LOW))
        }
        val notification = buildNotification(text, progress, determinate)
        return if (Build.VERSION.SDK_INT >= 29) {
            ForegroundInfo(NOTIFICATION_ID, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else ForegroundInfo(NOTIFICATION_ID, notification)
    }

    private fun buildNotification(text: String, progress: Int, determinate: Boolean) =
        NotificationCompat.Builder(applicationContext, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Local AI · Model download")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, progress, !determinate)
            .build()

    private fun formatDownloadBytes(bytes: Long): String =
        if (bytes >= 1024L * 1024L * 1024L) "${"%.1f".format(bytes / (1024.0 * 1024.0 * 1024.0))} GB"
        else "${"%.0f".format(bytes / (1024.0 * 1024.0))} MB"
}
