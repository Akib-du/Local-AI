package com.akib.localai

class LlamaEngine {
    companion object {
        private var libraryLoaded = false
        private var loadError = ""
        init {
            libraryLoaded = try { System.loadLibrary("localai"); true }
            catch (e: UnsatisfiedLinkError) { loadError = e.message ?: "Native library could not be loaded."; false }
        }
    }
    external fun nativeLoad(path: String, context: Int, gpuLayers: Int, threads: Int): Boolean
    external fun nativeGenerate(prompt: String, maxTokens: Int, temperature: Float): String
    external fun nativeCountTokens(text: String): Int
    external fun nativeContextLength(): Int
    external fun nativeUnload()
    external fun nativeLastError(): String
    fun isAvailable(): Boolean = libraryLoaded
    fun load(path: String, context: Int, gpuLayers: Int = 0, threads: Int = 4): Boolean = libraryLoaded && nativeLoad(path, context, gpuLayers, threads)
    fun lastError(): String = if (libraryLoaded) runCatching { nativeLastError() }.getOrDefault("Could not retrieve native load diagnostics.") else loadError
    fun generate(prompt: String, maxTokens: Int, temperature: Float): String = if (libraryLoaded) nativeGenerate(prompt, maxTokens, temperature) else "Native llama.cpp engine is unavailable in this build."
    fun countTokens(text: String): Int = if (libraryLoaded) nativeCountTokens(text) else -1
    fun contextLength(): Int = if (libraryLoaded) nativeContextLength() else 0
    fun unload() { if (libraryLoaded) nativeUnload() }
}