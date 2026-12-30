package com.akib.localai

import org.json.JSONArray
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class HfModel(val id: String, val files: List<String>)

object HuggingFaceRepository {
    fun search(query: String): List<HfModel> {
        val q = URLEncoder.encode(query, "UTF-8")
        val endpoint = "https://huggingface.co/api/models?search=$q&filter=gguf&limit=15&expand[]=siblings"
        val json = request(endpoint)
        val array = JSONArray(json)
        val result = mutableListOf<HfModel>()
        for (i in 0 until array.length()) {
            val item = array.getJSONObject(i)
            val id = item.optString("id")
            val siblings = item.optJSONArray("siblings") ?: JSONArray()
            val files = mutableListOf<String>()
            for (j in 0 until siblings.length()) {
                val file = siblings.optJSONObject(j)?.optString("rfilename") ?: continue
                if (file.endsWith(".gguf", true)) files.add(file)
            }
            if (id.isNotBlank()) result.add(HfModel(id, files))
        }
        return result
    }

    fun download(modelId: String, filename: String, directory: File): File {
        directory.mkdirs()
        val safeName = filename.substringAfterLast('/').replace(Regex("[^A-Za-z0-9._-]"), "_")
        val target = File(directory, safeName)
        val encodedPath = filename.split("/").joinToString("/") { URLEncoder.encode(it, "UTF-8").replace("+", "%20") }
        val url = "https://huggingface.co/$modelId/resolve/main/$encodedPath?download=true"
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 20000
        connection.readTimeout = 60000
        connection.instanceFollowRedirects = true
        connection.setRequestProperty("User-Agent", "LocalAI-Android")
        try {
            if (connection.responseCode !in 200..299) error("Hugging Face download failed: HTTP ${connection.responseCode}")
            connection.inputStream.use { input -> target.outputStream().use { output -> input.copyTo(output) } }
        } finally { connection.disconnect() }
        if (target.length() < 4 || target.inputStream().use { input -> val signature = ByteArray(4); input.read(signature); String(signature, Charsets.US_ASCII) } != "GGUF") {
            target.delete()
            error("Downloaded file is not a valid GGUF model")
        }
        return target
    }

    private fun request(url: String): String {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 15000
        connection.readTimeout = 30000
        connection.setRequestProperty("User-Agent", "LocalAI-Android")
        try {
            if (connection.responseCode !in 200..299) error("Hugging Face search failed: HTTP ${connection.responseCode}")
            return connection.inputStream.bufferedReader().use { it.readText() }
        } finally { connection.disconnect() }
    }
}
