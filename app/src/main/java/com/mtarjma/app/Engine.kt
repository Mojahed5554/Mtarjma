package com.mtarjma.app

import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.tasks.await
import java.util.concurrent.ConcurrentHashMap

/** Detects the language of a text and translates it to [target] (on-device after the first model download). */
object Engine {
    var target: String = TranslateLanguage.ARABIC

    private val langId = LanguageIdentification.getClient()
    private val clients = ConcurrentHashMap<String, Translator>()

    suspend fun translate(raw: String): String? {
        val text = raw.replace('\n', ' ').trim()
        if (text.length < 2) return null
        val src = TranslateLanguage.fromLanguageTag(langId.identifyLanguage(text).await()) ?: return null
        if (src == target) return null
        val t = clients.getOrPut(src) {
            Translation.getClient(
                TranslatorOptions.Builder().setSourceLanguage(src).setTargetLanguage(target).build()
            )
        }
        t.downloadModelIfNeeded().await()
        return t.translate(text).await()
    }

    fun close() {
        clients.values.forEach { it.close() }
        clients.clear()
    }
}
