package com.mtarjma.app

import android.content.Context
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
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

object Engine {
    const val TARGET = TranslateLanguage.ARABIC

    /** The only language models the app ever downloads (about 30 MB each), once, when it is opened. */
    val LANGS = listOf(
        TranslateLanguage.ARABIC, TranslateLanguage.ENGLISH, TranslateLanguage.FRENCH, TranslateLanguage.SPANISH,
        TranslateLanguage.GERMAN, TranslateLanguage.ITALIAN, TranslateLanguage.PORTUGUESE, TranslateLanguage.TURKISH
    )
    val progress = MutableStateFlow(0 to LANGS.size)
    val online = MutableStateFlow(true)

    private lateinit var app: Context
    private val ready: MutableSet<String> = ConcurrentHashMap.newKeySet<String>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: Job? = null
    private val langId = LanguageIdentification.getClient()
    private val cache = LruCache<String, String>(800)
    private var offlineUntil = 0L

    // ML Kit translators use 30-150 MB of memory each, so only the two most recent stay loaded.
    private val clients = object : LinkedHashMap<String, Translator>(4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Translator>): Boolean {
            val drop = size > 2
            if (drop) eldest.value.close()
            return drop
        }
    }

    fun init(c: Context) {
        if (::app.isInitialized) return
        app = c.applicationContext
        online.value = app.getSharedPreferences("m", Context.MODE_PRIVATE).getBoolean("online", true)
        refreshReady()
    }

    fun setOnline(v: Boolean) {
        online.value = v
        app.getSharedPreferences("m", Context.MODE_PRIVATE).edit().putBoolean("online", v).apply()
    }

    private fun refreshReady() {
        RemoteModelManager.getInstance().getDownloadedModels(TranslateRemoteModel::class.java)
            .addOnSuccessListener { ms -> ready.clear(); ready.addAll(ms.map { it.language }) }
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
                    ready.add(l)
                    done++
                } catch (e: Exception) {
                    // offline: retried on the next open or with the retry button
                }
                progress.value = done to LANGS.size
            }
        }
    }

    /** Dominant language of the whole page: short snippets (DAC, u_k...) are never reliable on their own. */
    suspend fun pageLang(sample: String): String? =
        if (sample.length < 20) null
        else TranslateLanguage.fromLanguageTag(langId.identifyLanguage(sample.take(800)).await())

    suspend fun translate(raw: String, hint: String?): String? {
        val text = clean(raw)
        if (!prose(text)) return null
        cache.get(text)?.let { return it }
        val out = (if (online.value) runCatching { google(text) }.getOrNull() else null) ?: offline(text, hint)
        if (out != null) cache.put(text, out)
        return out
    }

    /** Google Translate web endpoint (unofficial). Any failure pauses it for a minute and the offline engine takes over. */
    private suspend fun google(text: String): String? {
        if (System.currentTimeMillis() < offlineUntil) return null
        return withContext(Dispatchers.IO) {
            try {
                val q = URLEncoder.encode(text.take(1500), "UTF-8")
                val c = URL("https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&tl=ar&dt=t&q=" + q).openConnection() as HttpURLConnection
                c.connectTimeout = 4000
                c.readTimeout = 6000
                c.setRequestProperty("User-Agent", "Mozilla/5.0")
                try {
                    if (c.responseCode != 200) throw IOException("http " + c.responseCode)
                    val parts = JSONArray(c.inputStream.bufferedReader().readText()).getJSONArray(0)
                    buildString {
                        for (i in 0 until parts.length()) {
                            val e = parts.getJSONArray(i)
                            if (!e.isNull(0)) append(e.getString(0))
                        }
                    }.ifBlank { null }
                } finally {
                    c.disconnect()
                }
            } catch (e: IOException) {
                offlineUntil = System.currentTimeMillis() + 60_000
                null
            } catch (e: org.json.JSONException) {
                null
            }
        }
    }

    /** On-device translation. Never downloads anything: a language that is not already on the phone is skipped. */
    private suspend fun offline(text: String, hint: String?): String? {
        var src = hint
        if (text.length >= 40) {
            TranslateLanguage.fromLanguageTag(langId.identifyLanguage(text).await())?.let { src = it }
        }
        val s = src ?: return null
        if (s == TARGET || s !in ready || TARGET !in ready) return null
        if (s != TranslateLanguage.ENGLISH && TranslateLanguage.ENGLISH !in ready) return null
        val t = synchronized(clients) {
            clients.getOrPut(s) {
                Translation.getClient(TranslatorOptions.Builder().setSourceLanguage(s).setTargetLanguage(TARGET).build())
            }
        }
        return t.translate(text).await()
    }

    private fun clean(raw: String): String {
        var s = raw.replace(Regex("-\n(?=[a-z])"), "").replace('\n', ' ')
        s = s.split(' ').filter { it.isNotEmpty() }.joinToString(" ")
        s = stripBullet(s)
        // OCR reads an italic z as 2 in G(z), U(z)...
        return s.replace(Regex("(?<![A-Za-z])([A-Za-z]) ?[(]2[)]"), "$1(z)")
    }

    private fun stripBullet(s: String): String {
        val f = s.firstOrNull() ?: return s
        val bullet = f == 'o' || f == 'O' || f == '*' || f == '-' ||
            f.code in 0x2022..0x2023 || f.code in 0x25A0..0x25FF || f.code in 0x2610..0x2612
        return if (bullet && s.length > 2 && s[1] == ' ') s.substring(2) else s
    }

    /** Only real sentences are translated. Formulas and diagram labels (DAC +hold, u(t)...) are left untouched. */
    private fun prose(t: String): Boolean {
        val letters = t.count { it.isLetter() }
        val total = t.count { !it.isWhitespace() }
        if (total == 0 || letters * 10 < total * 6) return false
        val tokens = t.split(' ')
        val words = tokens.count { w ->
            val x = w.trim(',', '.', ':', ';', '?', '!', '"')
            x.length >= 3 && x[0].isLetter() && x.drop(1).all { it.isLowerCase() || it == '-' }
        }
        return words >= 2 || (words >= 1 && t.endsWith(":") && tokens.size <= 3)
    }
}
