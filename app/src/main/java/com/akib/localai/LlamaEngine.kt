package com.akib.localai

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay

class LlamaEngine {
    companion object {
        private var libraryLoaded = false
        private var loadError = ""
        init {
            libraryLoaded = try { System.loadLibrary("localai"); true }
            catch (e: UnsatisfiedLinkError) { loadError = e.message ?: "Native library could not be loaded."; false }
        }
    }
    external fun nativeLoad(path: String, mmprojPath: String, context: Int, gpuLayers: Int, threads: Int): Boolean
    external fun nativeGenerate(prompt: String, maxTokens: Int, temperature: Float): String
    external fun nativeGetStreamText(): String
    external fun nativeGenerateWithImage(prompt: String, imagePath: String, maxTokens: Int, temperature: Float): String
    external fun nativeCountTokens(text: String): Int
    external fun nativeContextLength(): Int
    external fun nativeUnload()
    external fun nativeLastError(): String
    fun isAvailable(): Boolean = libraryLoaded
    fun load(path: String, context: Int, gpuLayers: Int = 0, threads: Int = 4): Boolean = load(path, "", context, gpuLayers, threads)
    fun load(path: String, mmprojPath: String, context: Int, gpuLayers: Int = 0, threads: Int = 4): Boolean = libraryLoaded && nativeLoad(path, mmprojPath, context, gpuLayers, threads)
    fun lastError(): String = if (libraryLoaded) runCatching { nativeLastError() }.getOrDefault("Could not retrieve native load diagnostics.") else loadError
    fun generate(prompt: String, maxTokens: Int, temperature: Float): String = if (libraryLoaded) nativeGenerate(prompt, maxTokens, temperature) else "Native llama.cpp engine is unavailable in this build."
    suspend fun generateStreaming(prompt: String, maxTokens: Int, temperature: Float, onUpdate: (String) -> Unit): String {
        if (!libraryLoaded) return "Native llama.cpp engine is unavailable in this build."
        return coroutineScope {
            val task = async(Dispatchers.IO) { nativeGenerate(prompt, maxTokens, temperature) }
            var last = ""
            while (!task.isCompleted) {
                val current = runCatching { nativeGetStreamText() }.getOrDefault(last)
                if (current != last) { last = current; onUpdate(current) }
                delay(70)
            }
            val final = task.await()
            if (final != last) onUpdate(final)
            final
        }
    }
    fun generateWithImage(prompt: String, imagePath: String, maxTokens: Int, temperature: Float): String = if (libraryLoaded) nativeGenerateWithImage(prompt, imagePath, maxTokens, temperature) else "Native llama.cpp engine is unavailable in this build."
    fun countTokens(text: String): Int = if (libraryLoaded) nativeCountTokens(text) else -1
    fun contextLength(): Int = if (libraryLoaded) nativeContextLength() else 0
    fun unload() { if (libraryLoaded) nativeUnload() }
}