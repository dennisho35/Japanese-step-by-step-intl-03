package com.dennisho35.japanesestepbystep.international

import android.content.Intent
import android.graphics.BitmapFactory
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import android.util.Base64
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import org.json.JSONObject
import java.util.Locale

class MainActivity : FlutterActivity(), TextToSpeech.OnInitListener {
    private val channelName = "com.dennisho35.japanesestepbystep/native_bridge"
    private var methodChannel: MethodChannel? = null
    private var tts: TextToSpeech? = null
    private var ttsReady: Boolean = false
    private var speechRecognizer: SpeechRecognizer? = null

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        tts = TextToSpeech(applicationContext, this)

        methodChannel = MethodChannel(flutterEngine.dartExecutor.binaryMessenger, channelName)
        methodChannel?.setMethodCallHandler { call: MethodCall, result: MethodChannel.Result ->
            val args = call.arguments as? Map<*, *> ?: emptyMap<String, Any>()
            val reqId = (args["reqId"] ?: "").toString()

            when (call.method) {
                "speakTts" -> handleSpeakTts(reqId, args, result)
                "startStt" -> handleStartStt(reqId, args, result)
                "stopStt" -> {
                    runOnUiThread { speechRecognizer?.stopListening() }
                    result.success(JSONObject().put("reqId", reqId).put("ok", true).toString())
                }
                "translateOffline" -> handleOfflineMlKitTranslate(reqId, args, result)
                "recognizeImageOcr" -> handleOfflineMlKitOcr(reqId, args, result)
                else -> result.notImplemented()
            }
        }
    }

    override fun onInit(status: Int) {
        ttsReady = (status == TextToSpeech.SUCCESS)
    }

    private fun emitNativeEvent(json: JSONObject) {
        runOnUiThread {
            methodChannel?.invokeMethod("onNativeEvent", json.toString())
        }
    }

    // 1. Dynamic BCP-47 Offline TextToSpeech (Never hardcodes ja-JP for non-Japanese languages)
    private fun handleSpeakTts(reqId: String, args: Map<*, *>, result: MethodChannel.Result) {
        val text = (args["text"] ?: "").toString()
        val langTag = (args["lang"] ?: "ja-JP").toString()
        val rate = ((args["rate"] as? Number)?.toFloat() ?: 0.8f).coerceIn(0.35f, 1.5f)

        if (!ttsReady || tts == null || text.isBlank()) {
            result.success(JSONObject().put("reqId", reqId).put("ok", false).put("error", "tts_not_ready").toString())
            return
        }

        val locale = if (langTag.equals("zh-HK", ignoreCase = true)) {
            Locale("yue", "HK")
        } else {
            Locale.forLanguageTag(langTag)
        }

        var langSupport = tts!!.setLanguage(locale)
        if (langSupport == TextToSpeech.LANG_MISSING_DATA || langSupport == TextToSpeech.LANG_NOT_SUPPORTED) {
            // Fallback for Cantonese -> Traditional Chinese HK/TW if yue-HK voice not installed
            if (langTag.equals("zh-HK", ignoreCase = true)) {
                langSupport = tts!!.setLanguage(Locale("zh", "HK"))
            }
        }

        // Prefer offline installed local voice when available
        val voices: Set<Voice>? = tts!!.voices
        if (voices != null) {
            val offlineMatch = voices.firstOrNull { v ->
                !v.isNetworkConnectionRequired &&
                v.locale.language.equals(locale.language, ignoreCase = true)
            }
            if (offlineMatch != null) {
                tts!!.voice = offlineMatch
            }
        }

        tts!!.setSpeechRate(rate)
        tts!!.speak(text, TextToSpeech.QUEUE_FLUSH, null, reqId.ifEmpty { "utt_${System.currentTimeMillis()}" })
        result.success(JSONObject().put("reqId", reqId).put("ok", true).put("lang", langTag).toString())
    }

    // 2. Real Android SpeechRecognizer with Dynamic BCP-47 & Offline Preference
    private fun handleStartStt(reqId: String, args: Map<*, *>, result: MethodChannel.Result) {
        val langTag = (args["lang"] ?: "ja-JP").toString()
        val preferOffline = (args["preferOffline"] as? Boolean) ?: false

        runOnUiThread {
            if (!SpeechRecognizer.isRecognitionAvailable(this)) {
                result.success(JSONObject().put("reqId", reqId).put("ok", false).put("error", "stt_unavailable").toString())
                emitNativeEvent(JSONObject().put("event", "stt_state").put("state", "ERROR").put("error", "stt_unavailable"))
                return@runOnUiThread
            }

            speechRecognizer?.destroy()
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this)
            speechRecognizer?.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    emitNativeEvent(JSONObject().put("event", "stt_state").put("state", "LISTENING").put("lang", langTag))
                }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {
                    emitNativeEvent(JSONObject().put("event", "stt_state").put("state", "PROCESSING"))
                }
                override fun onError(error: Int) {
                    emitNativeEvent(JSONObject().put("event", "stt_state").put("state", "ERROR").put("error", "code_$error"))
                }
                override fun onResults(results: Bundle?) {
                    val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    val scores = results?.getFloatArray(SpeechRecognizer.CONFIDENCE_SCORES)
                    val topText = matches?.firstOrNull() ?: ""
                    val conf = if (scores != null && scores.isNotEmpty()) scores[0].toDouble() else 0.92
                    emitNativeEvent(
                        JSONObject()
                            .put("event", "stt_state")
                            .put("state", "RESULT")
                            .put("transcript", topText)
                            .put("confidence", conf)
                    )
                }
                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, langTag)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, langTag)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, preferOffline)
            }
            speechRecognizer?.startListening(intent)
            result.success(JSONObject().put("reqId", reqId).put("ok", true).toString())
        }
    }

    // 3. Google ML Kit On-Device Offline Neural Translation + Auto Language Identification
    private fun mapBcp47ToMlKitCode(bcp47: String): String? {
        val primary = bcp47.lowercase(Locale.ROOT).split("-").firstOrNull() ?: return null
        return when (primary) {
            "ja" -> TranslateLanguage.JAPANESE
            "zh", "yue" -> TranslateLanguage.CHINESE
            "en" -> TranslateLanguage.ENGLISH
            "ko" -> TranslateLanguage.KOREAN
            "vi" -> TranslateLanguage.VIETNAMESE
            "th" -> TranslateLanguage.THAI
            "fr" -> TranslateLanguage.FRENCH
            "de" -> TranslateLanguage.GERMAN
            "es" -> TranslateLanguage.SPANISH
            "ru" -> TranslateLanguage.RUSSIAN
            "uk" -> TranslateLanguage.UKRAINIAN
            "it" -> TranslateLanguage.ITALIAN
            "id" -> TranslateLanguage.INDONESIAN
            "fil", "tl" -> TranslateLanguage.TAGALOG
            else -> TranslateLanguage.fromLanguageTag(primary)
        }
    }

    private fun handleOfflineMlKitTranslate(reqId: String, args: Map<*, *>, result: MethodChannel.Result) {
        val text = (args["text"] ?: "").toString()
        val rawSrc = (args["sourceLang"] ?: "auto").toString()
        val rawTgt = (args["targetLang"] ?: "ja-JP").toString()

        if (text.isBlank()) {
            result.success(JSONObject().put("reqId", reqId).put("ok", false).toString())
            return
        }

        val runTranslationWithResolvedSource = { resolvedSrcTag: String ->
            val srcMl = mapBcp47ToMlKitCode(resolvedSrcTag)
            val tgtMl = mapBcp47ToMlKitCode(rawTgt)
            if (srcMl == null || tgtMl == null) {
                result.success(JSONObject().put("reqId", reqId).put("ok", false).put("error", "unsupported_mlkit_pair").toString())
            } else {
                val options = TranslatorOptions.Builder()
                    .setSourceLanguage(srcMl)
                    .setTargetLanguage(tgtMl)
                    .build()
                val translator = Translation.getClient(options)
                val conditions = DownloadConditions.Builder().build()

                translator.downloadModelIfNeeded(conditions)
                    .addOnSuccessListener {
                        translator.translate(text)
                            .addOnSuccessListener { translated ->
                                translator.close()
                                result.success(
                                    JSONObject()
                                        .put("reqId", reqId)
                                        .put("ok", true)
                                        .put("translatedText", translated)
                                        .put("detectedSourceLang", resolvedSrcTag)
                                        .toString()
                                )
                            }
                            .addOnFailureListener { e ->
                                translator.close()
                                result.success(JSONObject().put("reqId", reqId).put("ok", false).put("error", e.message).toString())
                            }
                    }
                    .addOnFailureListener { e ->
                        translator.close()
                        result.success(JSONObject().put("reqId", reqId).put("ok", false).put("error", e.message).toString())
                    }
            }
        }

        if (rawSrc.equals("auto", ignoreCase = true)) {
            LanguageIdentification.getClient().identifyLanguage(text)
                .addOnSuccessListener { langCode ->
                    val detected = if (langCode == "und") "ja-JP" else langCode
                    runTranslationWithResolvedSource(detected)
                }
                .addOnFailureListener {
                    runTranslationWithResolvedSource("ja-JP")
                }
        } else {
            runTranslationWithResolvedSource(rawSrc)
        }
    }

    // 4. Google ML Kit On-Device Offline Camera / Image OCR
    private fun handleOfflineMlKitOcr(reqId: String, args: Map<*, *>, result: MethodChannel.Result) {
        val b64 = (args["base64"] ?: "").toString()
        val langHint = (args["lang"] ?: "ja-JP").toString().lowercase(Locale.ROOT)
        try {
            val bytes = Base64.decode(b64, Base64.DEFAULT)
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            if (bitmap == null) {
                result.success(JSONObject().put("reqId", reqId).put("ok", false).put("error", "decode_bitmap_failed").toString())
                return
            }
            val image = InputImage.fromBitmap(bitmap, 0)
            val recognizer = when {
                langHint.startsWith("zh") || langHint.startsWith("yue") ->
                    TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
                langHint.startsWith("ko") ->
                    TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
                langHint.startsWith("en") || langHint.startsWith("fr") || langHint.startsWith("de") || langHint.startsWith("es") ->
                    TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
                else ->
                    TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
            }

            recognizer.process(image)
                .addOnSuccessListener { visionText ->
                    recognizer.close()
                    result.success(
                        JSONObject()
                            .put("reqId", reqId)
                            .put("ok", true)
                            .put("text", visionText.text)
                            .toString()
                    )
                }
                .addOnFailureListener { e ->
                    recognizer.close()
                    result.success(JSONObject().put("reqId", reqId).put("ok", false).put("error", e.message).toString())
                }
        } catch (ex: Exception) {
            result.success(JSONObject().put("reqId", reqId).put("ok", false).put("error", ex.message).toString())
        }
    }

    override fun onDestroy() {
        speechRecognizer?.destroy()
        tts?.stop()
        tts?.shutdown()
        super.onDestroy()
    }
}
