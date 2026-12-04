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
import java.io.File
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

    // Translation memory: good (online) translations, kept on disk and reused offline. low = on-device results, RAM only.
    private val cache = LruCache<String, String>(3000)
    private val low = LruCache<String, String>(1000)
    private val memLock = Any()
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
        loadMemory()
    }

    fun setOnline(v: Boolean) {
        online.value = v
        app.getSharedPreferences("m", Context.MODE_PRIVATE).edit().putBoolean("online", v).apply()
    }

    private fun refreshReady() {
        RemoteModelManager.getInstance().getDownloadedModels(TranslateRemoteModel::class.java)
            .addOnSuccessListener { ms -> ready.clear(); ready.addAll(ms.map { it.language }) }
    }

    private fun memFile() = File(app.filesDir, "tm.tsv")

    private fun loadMemory() {
        scope.launch {
            runCatching {
                val f = memFile()
                if (!f.exists()) return@runCatching
                f.forEachLine { l ->
                    val i = l.indexOf('\t')
                    if (i > 0) cache.put(l.substring(0, i), l.substring(i + 1))
                }
                if (f.length() > 2_000_000) {
                    synchronized(memLock) {
                        f.writeText(cache.snapshot().entries.joinToString("") { it.key + "\t" + it.value + "\n" })
                    }
                }
            }
        }
    }

    private fun remember(k: String, v: String) {
        synchronized(memLock) {
            runCatching {
                memFile().appendText(k.replace('\t', ' ') + "\t" + v.replace('\n', ' ').replace('\t', ' ') + "\n")
            }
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
        val net = if (online.value) runCatching { google(text) }.getOrNull() else null
        if (net != null) {
            val good = tidy(net)
            cache.put(text, good)
            remember(text, good)
            return good
        }
        low.get(text)?.let { return it }
        val off = offline(text, hint)?.let { tidy(it) } ?: return null
        low.put(text, off)
        return off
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

    /**
     * On-device translation. Never downloads anything. Quality boosters: sentence by sentence (the model is trained
     * on sentences), and technical terms are protected with placeholders and put back from a glossary.
     */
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
        suspend fun run(x: String): String =
            sentences(x).filter { it.isNotBlank() }.map { t.translate(it).await() }.joinToString(" ")
        if (s == TranslateLanguage.ENGLISH) {
            val (guarded, subs) = protect(text)
            if (subs.isNotEmpty()) restore(run(guarded), subs)?.let { return it }
        }
        return run(text)
    }

    private val abbr = setOf("fig", "figs", "eq", "e.g", "i.e", "al", "vs", "etc", "no", "dr", "sec", "ref")

    private fun sentences(t: String): List<String> {
        val out = ArrayList<String>()
        var start = 0
        for (i in 0 until t.length - 2) {
            val c = t[i]
            if ((c == '.' || c == '!' || c == '?') && t[i + 1] == ' ' && (t[i + 2].isUpperCase() || t[i + 2] == '(' || t[i + 2] == '[')) {
                val w = t.substring(start, i).substringAfterLast(' ').lowercase()
                if (c != '.' || (w.length > 1 && w !in abbr)) {
                    out.add(t.substring(start, i + 1))
                    start = i + 2
                }
            }
        }
        out.add(t.substring(start))
        return out
    }

    private val GLOSSARY = listOf(
        "point of common coupling" to "نقطة الاقتران المشتركة",
        "distribution network operator" to "مشغّل شبكة التوزيع",
        "model predictive control" to "التحكم التنبؤي النموذجي",
        "hierarchical control" to "التحكم الهرمي",
        "primary control" to "التحكم الأولي",
        "secondary control" to "التحكم الثانوي",
        "tertiary control" to "التحكم الثالثي",
        "droop control" to "التحكم بالانحدار (Droop)",
        "energy storage systems" to "أنظمة تخزين الطاقة",
        "energy storage system" to "نظام تخزين الطاقة",
        "renewable energy systems" to "أنظمة الطاقة المتجددة",
        "renewable energy" to "الطاقة المتجددة",
        "distributed generations" to "وحدات التوليد الموزّع",
        "distributed generation" to "التوليد الموزّع",
        "power electronics" to "إلكترونيات القدرة",
        "photovoltaic" to "الكهروضوئية",
        "wind turbine systems" to "أنظمة توربينات الرياح",
        "wind turbines" to "توربينات الرياح",
        "wind turbine" to "توربين الرياح",
        "electric vehicle" to "المركبة الكهربائية",
        "utility grid" to "شبكة الكهرباء العامة",
        "microgrids" to "الشبكات المصغّرة",
        "microgrid" to "الشبكة المصغّرة",
        "islanded mode" to "وضع الجزيرة",
        "grid-tied" to "المتصل بالشبكة",
        "power flow" to "تدفق القدرة",
        "power sharing" to "تقاسم القدرة",
        "sampled-data systems" to "أنظمة البيانات المعيّنة",
        "zero-order hold" to "ماسك الرتبة صفر",
        "pulse transfer function" to "دالة نقل النبضة",
        "transfer function" to "دالة النقل",
        "pulse response" to "استجابة النبضة",
        "step response" to "استجابة الخطوة",
        "unit step" to "الخطوة الوحدوية",
        "laplace transform" to "تحويل لابلاس",
        "artificial neural networks" to "الشبكات العصبية الاصطناعية",
        "artificial neural network" to "الشبكة العصبية الاصطناعية",
        "neural networks" to "الشبكات العصبية",
        "neural network" to "الشبكة العصبية",
        "activation function" to "دالة التفعيل",
        "hidden layer" to "الطبقة المخفية",
        "backpropagation" to "الانتشار العكسي",
        "gradient descent" to "الانحدار التدريجي"
    )

    private val glossRx = GLOSSARY.sortedByDescending { it.first.length }.map {
        Regex("(?i)(?<![A-Za-z])" + it.first.replace("-", " ").replace(" ", "[ -]") + "(?![A-Za-z])") to it.second
    }

    /** Replaces glossary terms with X0, X1... which the model leaves alone; restore() puts the Arabic terms back. */
    private fun protect(text: String): Pair<String, List<String>> {
        val subs = ArrayList<String>()
        var s = text
        for ((rx, ar) in glossRx) s = rx.replace(s) { subs.add(ar); "X" + (subs.size - 1) }
        return s to subs
    }

    private fun restore(out: String, subs: List<String>): String? {
        var s = out
        for (i in subs.indices.reversed()) {
            if (!s.contains("X" + i)) return null
            s = s.replace("X" + i, subs[i])
        }
        return s
    }

    private fun tidy(s: String) = s.replace(" ،", "،").replace(" .", ".").replace("( ", "(").replace(" )", ")").trim()

    private fun clean(raw: String): String {
        var s = raw.replace(Regex("-\n(?=[a-z])"), "").replace('\n', ' ')
        s = s.split(' ').filter { it.isNotEmpty() }.joinToString(" ")
        // OCR reads an italic z as 2 in G(z), U(z)...
        return s.replace(Regex("(?<![A-Za-z])([A-Za-z]) ?[(]2[)]"), "$1(z)")
    }

    /** Only real sentences and plain labels are translated. Formulas and diagram labels (DAC +hold, u(t)...) are left untouched. */
    private fun prose(t: String): Boolean {
        val letters = t.count { it.isLetter() }
        val total = t.count { !it.isWhitespace() }
        if (total == 0 || letters * 10 < total * 6) return false
        val tokens = t.split(' ').map { it.trim(',', '.', ':', ';', '?', '!', '"', '(', ')') }.filter { it.isNotEmpty() }
        fun word(x: String) = x.length >= 3 && x[0].isLetter() && x.drop(1).all { it.isLowerCase() || it == '-' || it == '\'' }
        val words = tokens.count { word(it) }
        return words >= 2 || (words >= 1 && tokens.size <= 3 && tokens.all { word(it) })
    }
}
