package com.akib.localai

import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.net.URLDecoder

data class WebSource(val title: String, val url: String, val snippet: String)

object WebSearchService {
    fun search(query: String): List<WebSource> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val connection = URL("https://html.duckduckgo.com/html/?q=$encoded").openConnection() as HttpURLConnection
        connection.connectTimeout = 8000
        connection.readTimeout = 12000
        connection.setRequestProperty("User-Agent", "Mozilla/5.0 (Android) LocalAI/1.0")
        try {
            if (connection.responseCode !in 200..299) return emptyList()
            val html = connection.inputStream.bufferedReader().use { reader ->
                val buffer = CharArray(8192)
                val output = StringBuilder()
                while (output.length < 512_000) {
                    val count = reader.read(buffer, 0, minOf(buffer.size, 512_000 - output.length))
                    if (count < 0) break
                    output.append(buffer, 0, count)
                }
                output.toString()
            }
            val blocks = Regex("(?is)<div[^>]+class=\"result[^\"]*\"[^>]*>(.*?)</div>\\s*</div>").findAll(html)
            val results = mutableListOf<WebSource>()
            for (block in blocks) {
                val part = block.groupValues[1]
                val link = Regex("(?is)<a[^>]+class=\"result__a\"[^>]+href=\"([^\"]+)\"[^>]*>(.*?)</a>").find(part) ?: continue
                val rawUrl = link.groupValues[1]
                val target = Regex("[?&]uddg=([^&]+)").find(rawUrl)?.groupValues?.get(1)?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrNull() } ?: rawUrl
                val snippet = Regex("(?is)class=\"result__snippet\"[^>]*>(.*?)</").find(part)?.groupValues?.get(1).orEmpty()
                results.add(WebSource(clean(link.groupValues[2]), target, clean(snippet)))
                if (results.size >= 6) break
            }
            return results
        } finally { connection.disconnect() }
    }
    private fun clean(value: String): String = value.replace(Regex("(?is)<[^>]+>"), " ")
        .replace("&amp;", "&").replace("&quot;", "\"").replace("&#x27;", "'")
        .replace("&lt;", "<").replace("&gt;", ">").replace("&#39;", "'")
        .replace(Regex("\\s+"), " ").trim()
}
