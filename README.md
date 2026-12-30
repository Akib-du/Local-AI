# Local AI

A lightweight, offline-first Android AI assistant. New native Kotlin + Jetpack Compose project; not a Jan or PocketPal fork.

## Current foundation
- Android application scaffold (min SDK 26)
- ARM64-v8a-only packaging
- Compose chat shell with context-usage indicator and document picker entry point
- Clean modular direction for local inference, model catalog, history, settings and document workflows

## Planned implementation
- llama.cpp native runtime and GGUF inference
- SAF model import plus Hugging Face and ModelScope model discovery/download
- persistent conversations and model metadata
- PDF/DOCX/XLSX/PPTX generation and reading
- offline-first behavior; network used only for explicitly requested model downloads/search

## Build
Open in Android Studio with JDK 17 and Android SDK 35, or run:
`gradle :app:assembleDebug`

The first scaffold does not yet ship the llama.cpp native library; inference integration is the next engineering milestone.
