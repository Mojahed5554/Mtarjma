package com.mtarjma.app

import android.util.LruCache
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await

object Engine {
    const val TARGET = TranslateLanguage.ARABIC

    /** Models downloaded at first open (about 30 MB each) so translation works offline from the start. */
    val LANGS = listOf(
        TranslateLanguage.ARABIC, TranslateLanguage.ENGLISH, TranslateLanguage.FRENCH, TranslateLanguage.SPANISH,
        TranslateLanguage.GERMAN, TranslateLanguage.ITALIAN, TranslateLanguage.PORTUGUESE, TranslateLanguage.TURKISH
    )
    val progress = MutableStateFlow(0 to LANGS.size)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: Job? = null
    private val langId = LanguageIdentification.getClient()
    private val cache = LruCache<String, String>(800)
    // ML Kit translators use 30-150 MB of memory each, so only the two most recent stay loaded.
    private val clients = object : LinkedHashMap<String, Translator>(4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Translator>): Boolean {
            val drop = size > 2
            if (drop) eldest.value.close()
            return drop
        }
    }

    fun prefetch() {
        if (job?.isActive == true) return
        job = scope.launch {
            val mm = RemoteModelManager.getInstance()
            var done = 0
            for (l in LANGS) {
                val m = TranslateRemoteModel.Builder(l).build()
                try {
                    if (!mm.isModelDownloaded(m).await()) mm.download(m, DownloadConditions.Builder().build()).await()
                    done++
                } catch (e: Exception) {
                    // offline: retried on the next open or with the retry button
                }
                progress.value = done to LANGS.size
            }
        }
    }

    suspend fun translate(raw: String): String? {
        val text = raw.replace(Regex("-\n(?=[a-z])"), "").replace('\n', ' ').trim()
        if (text.count { it.isLetter() } < 3) return null
        cache.get(text)?.let { return it }
        val src = TranslateLanguage.fromLanguageTag(langId.identifyLanguage(text).await()) ?: return null
        if (src == TARGET) return null
        val t = synchronized(clients) {
            clients.getOrPut(src) {
                Translation.getClient(TranslatorOptions.Builder().setSourceLanguage(src).setTargetLanguage(TARGET).build())
            }
        }
        t.downloadModelIfNeeded().await()
        return t.translate(text).await().also { cache.put(text, it) }
    }
}
