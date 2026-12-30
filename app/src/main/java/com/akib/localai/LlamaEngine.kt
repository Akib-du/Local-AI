package com.akib.localai

class LlamaEngine {
    companion object {
        private var libraryLoaded = false
        init {
            libraryLoaded = try { System.loadLibrary("localai"); true } catch (_: UnsatisfiedLinkError) { false }
        }
    }
    external fun nativeLoad(path: String, context: Int, gpuLayers: Int, threads: Int): Boolean
    external fun nativeGenerate(prompt: String, maxTokens: Int, temperature: Float): String
    external fun nativeCountTokens(text: String): Int\n    external fun nativeContextLength(): Int\n    external fun nativeUnload()
    fun isAvailable(): Boolean = libraryLoaded
    fun load(path: String, context: Int, gpuLayers: Int = 0, threads: Int = 4): Boolean =
        libraryLoaded && nativeLoad(path, context, gpuLayers, threads)
    fun generate(prompt: String, maxTokens: Int, temperature: Float): String =
        if (libraryLoaded) nativeGenerate(prompt, maxTokens, temperature) else "Native llama.cpp engine is unavailable in this build."
    fun countTokens(text: String): Int = if (libraryLoaded) nativeCountTokens(text) else -1\n    fun contextLength(): Int = if (libraryLoaded) nativeContextLength() else 0\n    fun unload() { if (libraryLoaded) nativeUnload() }
}
