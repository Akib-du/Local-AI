package com.akib.localai

import org.jsoup.Jsoup
import org.jsoup.parser.Parser
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.UUID

data class WebSource(val title: String, val url: String, val snippet: String, val provider: String = "DuckDuckGo")

object WebSearchService {
    private const val MAX_RESULTS = 6
    private const val MAX_BODY = 1_500_000
    private const val YOU_MCP = "https://api.you.com/mcp/free"

    fun search(query: String, engine: String = "AUTO", exaApiKey: String = ""): List<WebSource> {
        require(query.isNotBlank()) { "Enter a search query." }
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        val selected = engine.uppercase()
        val providers = when (selected) {
            "EXA" -> listOf("EXA")
            "YOU" -> listOf("YOU")
            "DUCKDUCKGO" -> listOf("DUCKDUCKGO")
            else -> listOf("YOU", "DUCKDUCKGO")
        }
        val failures = mutableListOf<String>()
        for (provider in providers) {
            try {
                val results = when (provider) {
                    "EXA" -> {
                        if (exaApiKey.isBlank()) throw IOException("Exa API key is missing. Add it in Settings → Web Search.")
                        searchExa(query, exaApiKey)
                    }
                    "YOU" -> searchYouMcp(query)
                    else -> searchDuckDuckGo(encoded)
                }
                if (results.isNotEmpty()) return results
                failures += "$provider returned no results"
            } catch (e: Exception) {
                failures += "$provider: ${e.message ?: e.javaClass.simpleName}"
            }
        }
        throw IOException("Web search failed. " + failures.joinToString(" · ").take(280))
    }

    private fun searchExa(query: String, apiKey: String): List<WebSource> {
        val body = JSONObject()
            .put("query", query)
            .put("type", "auto")
            .put("numResults", MAX_RESULTS)
            .put("contents", JSONObject().put("text", JSONObject().put("maxCharacters", 700)))
        val json = postJson("https://api.exa.ai/search", body, mapOf("x-api-key" to apiKey))
        val results = json.optJSONArray("results") ?: JSONArray()
        return (0 until results.length()).mapNotNull { i ->
            val item = results.optJSONObject(i) ?: return@mapNotNull null
            val title = item.optString("title")
            val url = item.optString("url")
            val snippet = item.optJSONObject("text")?.optString("text")
                ?: item.optString("text").ifBlank { item.optString("highlights") }
            if (!validResult(title, url)) null else WebSource(title.take(180), url, snippet.take(500), "Exa")
        }.distinctBy { it.url }.take(MAX_RESULTS)
    }

    private fun searchYouMcp(query: String): List<WebSource> {
        val session = UUID.randomUUID().toString()
        val initialize = JSONObject()
            .put("jsonrpc", "2.0").put("id", 1).put("method", "initialize")
            .put("params", JSONObject()
                .put("protocolVersion", "2025-03-26")
                .put("capabilities", JSONObject())
                .put("clientInfo", JSONObject().put("name", "LocalAI Android").put("version", "0.2.0")))
        val initResponse = mcpPost(initialize, null)
        val sessionId = initResponse.second.ifBlank { session }
        mcpPost(JSONObject().put("jsonrpc", "2.0").put("method", "notifications/initialized"), sessionId)
        val call = JSONObject()
            .put("jsonrpc", "2.0").put("id", 2).put("method", "tools/call")
            .put("params", JSONObject()
                .put("name", "you-search")
                .put("arguments", JSONObject().put("query", query).put("count", MAX_RESULTS)))
        val response = mcpPost(call, sessionId).first
        response.optJSONObject("error")?.let { throw IOException(it.optString("message", "You.com MCP search failed")) }
        val result = response.optJSONObject("result") ?: throw IOException("You.com returned an empty MCP response.")
        if (result.optBoolean("isError")) {
            val message = result.optJSONArray("content")?.optJSONObject(0)?.optString("text").orEmpty()
            throw IOException(message.ifBlank { "You.com search tool returned an error." })
        }
        val found = mutableListOf<WebSource>()
        collectYouSources(result, found)
        return found.distinctBy { it.url }.take(MAX_RESULTS)
    }

    private fun collectYouSources(value: Any?, out: MutableList<WebSource>, depth: Int = 0) {
        if (depth > 8 || out.size >= MAX_RESULTS) return
        when (value) {
            is JSONObject -> {
                val title = value.optString("title")
                val url = value.optString("url").ifBlank { value.optString("link") }
                val snippet = value.optString("snippet").ifBlank {
                    value.optString("description").ifBlank { value.optString("text") }
                }
                if (validResult(title, url)) out += WebSource(title.take(180), url, snippet.take(500), "You.com")
                val keys = value.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    if (key in setOf("results", "web_results", "items", "content", "structuredContent", "data", "sources", "organic")) {
                        val child = value.opt(key)
                        if (child is String && child.trimStart().startsWith("{")) {
                            runCatching { collectYouSources(JSONObject(child), out, depth + 1) }
                        } else collectYouSources(child, out, depth + 1)
                    }
                }
            }
            is JSONArray -> for (i in 0 until value.length()) collectYouSources(value.opt(i), out, depth + 1)
            is String -> if (value.trimStart().startsWith("{") || value.trimStart().startsWith("[")) {
                runCatching {
                    if (value.trimStart().startsWith("{")) collectYouSources(JSONObject(value), out, depth + 1)
                    else collectYouSources(JSONArray(value), out, depth + 1)
                }
            }
        }
    }

    private fun mcpPost(payload: JSONObject, sessionId: String?): Pair<JSONObject, String> {
        val connection = (URL(YOU_MCP).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 12000
            readTimeout = 20000
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Accept", "application/json, text/event-stream")
            setRequestProperty("User-Agent", "LocalAI-Android/0.2.0")
            if (!sessionId.isNullOrBlank()) setRequestProperty("Mcp-Session-Id", sessionId)
        }
        try {
            connection.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            if (code !in 200..299) throw IOException("You.com MCP HTTP $code")
            val newSession = connection.getHeaderField("Mcp-Session-Id").orEmpty()
            val raw = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText().take(MAX_BODY) }
            val json = if (raw.trimStart().startsWith("{")) JSONObject(raw) else {
                val data = raw.lineSequence().filter { it.startsWith("data:") }
                    .map { it.removePrefix("data:").trim() }.lastOrNull { it.isNotBlank() }
                    ?: throw IOException("You.com MCP returned no data.")
                JSONObject(data)
            }
            return json to newSession
        } finally { connection.disconnect() }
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

    private fun postJson(address: String, body: JSONObject, headers: Map<String, String>): JSONObject {
        val connection = (URL(address).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"; connectTimeout = 10000; readTimeout = 15000; doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", "LocalAI-Android/0.2.0")
            headers.forEach { (key, value) -> setRequestProperty(key, value) }
        }
        try {
            connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            if (code !in 200..299) {
                val detail = connection.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                throw IOException("Exa HTTP $code ${detail.take(140)}")
            }
            return JSONObject(connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText().take(MAX_BODY) })
        } finally { connection.disconnect() }
    }

    private fun request(address: String): String {
        val connection = (URL(address).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"; connectTimeout = 7000; readTimeout = 10000; instanceFollowRedirects = true
            setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/131.0 Mobile Safari/537.36")
            setRequestProperty("Accept", "text/html,application/xhtml+xml")
        }
        try {
            val code = connection.responseCode
            if (code !in 200..299) throw IOException("HTTP $code")
            return connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText().take(MAX_BODY) }
        } finally { connection.disconnect() }
    }

    private fun resolveDuckUrl(raw: String): String {
        val absolute = when { raw.startsWith("//") -> "https:$raw"; raw.startsWith("/") -> "https://duckduckgo.com$raw"; else -> raw }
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
        return (uri.protocol == "http" || uri.protocol == "https") && uri.host.isNotBlank() &&
            !uri.host.endsWith("duckduckgo.com", true) && !uri.host.endsWith("bing.com", true)
    }
}
