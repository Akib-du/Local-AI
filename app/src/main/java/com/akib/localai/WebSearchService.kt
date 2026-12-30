package com.akib.localai

import org.jsoup.Jsoup
import org.jsoup.parser.Parser
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class WebSource(val title: String, val url: String, val snippet: String, val provider: String = "DuckDuckGo")

object WebSearchService {
    private const val MAX_RESULTS = 6
    private const val MAX_BODY = 768_000

    fun search(query: String, engine: String = "AUTO"): List<WebSource> {
        require(query.isNotBlank()) { "Enter a search query." }
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        val failures = mutableListOf<String>()
        val selected = engine.uppercase()
        val providers = when (selected) {
            "DUCKDUCKGO" -> listOf("DUCKDUCKGO")
            "BING" -> listOf("BING")
            else -> listOf("DUCKDUCKGO", "BING")
        }
        for (provider in providers) {
            try {
                val results = if (provider == "DUCKDUCKGO") searchDuckDuckGo(encoded) else searchBingRss(encoded)
                if (results.isNotEmpty()) return results
                failures += "${if (provider == "DUCKDUCKGO") "DuckDuckGo" else "Bing"} returned no parseable results"
            } catch (e: Exception) {
                failures += "${if (provider == "DUCKDUCKGO") "DuckDuckGo" else "Bing"}: ${e.message ?: e.javaClass.simpleName}"
            }
        }
        throw IOException("Web search failed. " + failures.joinToString(" · ").take(260))
    }

    private fun searchDuckDuckGo(encoded: String): List<WebSource> {
        val html = request("https://html.duckduckgo.com/html/?q=$encoded")
        val doc = Jsoup.parse(html)
        return doc.select(".result").mapNotNull { block ->
            val anchor = block.selectFirst("a.result__a") ?: return@mapNotNull null
            val target = resolveDuckUrl(anchor.attr("href"))
            val title = anchor.text().trim()
            if (!validResult(title, target)) return@mapNotNull null
            val snippet = block.selectFirst(".result__snippet")?.text()?.trim().orEmpty()
            WebSource(title.take(180), target, snippet.take(500), "DuckDuckGo")
        }.distinctBy { it.url }.take(MAX_RESULTS)
    }

    private fun searchBingRss(encoded: String): List<WebSource> {
        val xml = request("https://www.bing.com/search?format=rss&q=$encoded")
        val doc = Jsoup.parse(xml, "", Parser.xmlParser())
        return doc.select("item").mapNotNull { item ->
            val title = item.selectFirst("title")?.text()?.trim().orEmpty()
            val target = item.selectFirst("link")?.text()?.trim().orEmpty()
            val snippet = item.selectFirst("description")?.text()?.trim().orEmpty()
            if (!validResult(title, target)) return@mapNotNull null
            WebSource(title.take(180), target, snippet.take(500), "Bing")
        }.distinctBy { it.url }.take(MAX_RESULTS)
    }

    private fun request(address: String): String {
        val connection = (URL(address).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 7000
            readTimeout = 10000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/131.0 Mobile Safari/537.36")
            setRequestProperty("Accept", "text/html,application/rss+xml,application/xml;q=0.9,*/*;q=0.8")
        }
        try {
            val code = connection.responseCode
            if (code !in 200..299) throw IOException("HTTP $code")
            return connection.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                val out = StringBuilder()
                val buffer = CharArray(8192)
                while (out.length < MAX_BODY) {
                    val n = reader.read(buffer, 0, minOf(buffer.size, MAX_BODY - out.length))
                    if (n < 0) break
                    out.append(buffer, 0, n)
                }
                out.toString()
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun resolveDuckUrl(raw: String): String {
        val absolute = when {
            raw.startsWith("//") -> "https:$raw"
            raw.startsWith("/") -> "https://duckduckgo.com$raw"
            else -> raw
        }
        val parsed = runCatching { URL(absolute) }.getOrNull() ?: return absolute
        if (parsed.host.endsWith("duckduckgo.com", true)) {
            val target = parsed.query?.split("&")?.firstOrNull { it.startsWith("uddg=") }
                ?.substringAfter("uddg=")?.let { java.net.URLDecoder.decode(it, "UTF-8") }
            if (!target.isNullOrBlank()) return target
        }
        return absolute
    }

    private fun validResult(title: String, address: String): Boolean {
        if (title.isBlank()) return false
        val uri = runCatching { URL(address) }.getOrNull() ?: return false
        return (uri.protocol == "http" || uri.protocol == "https") &&
            uri.host.isNotBlank() && !uri.host.endsWith("duckduckgo.com", true) &&
            !uri.host.endsWith("bing.com", true)
    }
}
