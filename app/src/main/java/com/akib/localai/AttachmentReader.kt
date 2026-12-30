package com.akib.localai

import android.content.Context
import android.net.Uri
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import java.io.File
import java.util.zip.ZipInputStream

data class ImportedAttachment(val name: String, val path: String, val text: String)

object AttachmentReader {
    fun readAndImport(context: Context, uri: Uri): ImportedAttachment {
        val name = queryDisplayName(context, uri) ?: "attachment"
        val safe = name.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val folder = File(context.filesDir, "attachments").apply { mkdirs() }
        val target = File(folder, safe)
        context.contentResolver.openInputStream(uri)?.use { input -> target.outputStream().use { output -> input.copyTo(output) } }
            ?: error("Could not read attachment")
        val text = when (target.extension.lowercase()) {
            "pdf" -> extractPdf(context, target)
            "docx" -> extractZipXml(target, setOf("word/document.xml"))
            "xlsx" -> extractZipXml(target, setOf("xl/sharedStrings.xml", "xl/worksheets/"))
            "pptx" -> extractZipXml(target, setOf("ppt/slides/"))
            "txt", "md", "csv", "json", "xml", "html" -> target.readText().take(60000)
            else -> ""
        }
        return ImportedAttachment(name, target.absolutePath, text.take(60000))
    }

    private fun extractPdf(context: Context, file: File): String {
        PDFBoxResourceLoader.init(context)
        PDDocument.load(file).use { document -> return PDFTextStripper().getText(document).take(60000) }
    }

    private fun extractZipXml(file: File, wanted: Set<String>): String {
        val result = StringBuilder()
        ZipInputStream(file.inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (wanted.any { if (it.endsWith("/")) entry.name.startsWith(it) else entry.name == it }) {
                    val xml = zip.readBytes().toString(Charsets.UTF_8)
                    Regex("(?is)<(?:w:t|a:t|t)[^>]*>(.*?)</(?:w:t|a:t|t)>").findAll(xml).forEach { result.append(clean(it.groupValues[1])).append(' ') }
                }
                zip.closeEntry()
            }
        }
        return result.toString().take(60000)
    }

    private fun clean(value: String): String = value.replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'")
    private fun queryDisplayName(context: Context, uri: Uri): String? =
        context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
}
