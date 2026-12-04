package com.faissal.waai

import android.content.Context
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

/** Downloads and locates the offline models (speech recognition + language model). */
class ModelManager(private val ctx: Context) {
    companion object {
        const val LLM_URL = "https://huggingface.co/litert-community/Qwen2.5-1.5B-Instruct/resolve/main/" +
            "Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.task"
        fun voskUrl(lang: String) = if (lang == "it")
            "https://alphacephei.com/vosk/models/vosk-model-small-it-0.22.zip"
        else "https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip"
    }

    private val root = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "models").apply { mkdirs() }
    val llmFile = File(root, "qwen2.5-1.5b-instruct-q8.task")
    fun voskDir(lang: String) = File(root, "vosk-$lang")

    fun llmReady() = llmFile.exists() && llmFile.length() > 500_000_000L
    /** The unzipped Vosk model folder (the one that contains "am" or "conf"). */
    fun voskModelPath(lang: String): String? {
        val d = voskDir(lang)
        if (!d.exists()) return null
        if (File(d, "conf").exists() || File(d, "am").exists()) return d.absolutePath
        return d.listFiles()?.firstOrNull { File(it, "conf").exists() || File(it, "am").exists() }?.absolutePath
    }
    fun ready(lang: String) = llmReady() && voskModelPath(lang) != null

    private val client = OkHttpClient.Builder().readTimeout(60, TimeUnit.SECONDS).build()

    /** Blocking; call from a background thread. progress(label, fraction 0..1). */
    fun downloadAll(lang: String, progress: (String, Float) -> Unit) {
        if (voskModelPath(lang) == null) {
            val zip = File(root, "vosk-$lang.zip")
            download(voskUrl(lang), zip) { progress("Speech recognition ($lang)", it) }
            progress("Unpacking speech model…", 1f)
            unzip(zip, voskDir(lang))
            zip.delete()
        }
        if (!llmReady()) download(LLM_URL, llmFile) { progress("Language model (1.6 GB)", it) }
        progress("All offline models ready", 1f)
    }

    private fun download(url: String, dest: File, onProgress: (Float) -> Unit) {
        val tmp = File(dest.path + ".part")
        client.newCall(Request.Builder().url(url).build()).execute().use { resp ->
            if (!resp.isSuccessful) throw RuntimeException("Download failed (${resp.code}) for $url")
            val body = resp.body ?: throw RuntimeException("Empty download")
            val total = body.contentLength().toFloat()
            var done = 0L
            var lastReport = 0L
            body.byteStream().use { input ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(1 shl 16)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (total > 0 && done - lastReport > 4_000_000) { lastReport = done; onProgress(done / total) }
                    }
                }
            }
        }
        if (dest.exists()) dest.delete()
        if (!tmp.renameTo(dest)) throw RuntimeException("Could not save ${dest.name}")
        onProgress(1f)
    }

    private fun unzip(zip: File, dir: File) {
        dir.mkdirs()
        val base = dir.canonicalPath
        ZipInputStream(zip.inputStream().buffered()).use { zis ->
            while (true) {
                val e = zis.nextEntry ?: break
                val out = File(dir, e.name)
                if (!out.canonicalPath.startsWith(base)) continue // ignore paths escaping the folder
                if (e.isDirectory) out.mkdirs() else {
                    out.parentFile?.mkdirs()
                    out.outputStream().use { zis.copyTo(it) }
                }
            }
        }
    }
}
