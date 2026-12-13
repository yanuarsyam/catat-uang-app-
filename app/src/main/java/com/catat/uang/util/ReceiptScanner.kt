package com.catat.uang.util

import android.content.Context
import android.net.Uri
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.Message
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import kotlin.coroutines.resume

data class ParsedReceiptItem(
    val name: String,
    val amount: Long,
    val suggestedCategory: String
)

data class ParsedReceipt(
    val totalAmount: Long,
    val merchant: String,
    val sourceEngine: String,
    val items: List<ParsedReceiptItem> = emptyList()
)

object ReceiptScanner {
    private var cachedEngine: Engine? = null
    private var cachedModelPath: String? = null
    private var cachedBackendLabel: String = "LiteRT-LM"
    private val engineLock = Any()

    private const val PREF_NAME = "catat_uang_prefs"
    private const val KEY_GEMINI = "gemini_api_key"
    private const val KEY_MODEL_PATH = "local_llm_model_path"
    private const val DEFAULT_MODEL_PATH = "/storage/emulated/0/Download/Qwen3-0.6B.litertlm"

    private val llmExecutor = Executors.newSingleThreadExecutor()

    fun getApiKey(context: Context): String {
        return context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_GEMINI, "")?.trim().orEmpty()
    }

    fun saveApiKey(context: Context, key: String) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_GEMINI, key.trim()).apply()
    }

    fun getModelPath(context: Context): String {
        val saved = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_MODEL_PATH, DEFAULT_MODEL_PATH)?.trim()
        return if (saved.isNullOrEmpty()) DEFAULT_MODEL_PATH else saved
    }

    fun saveModelPath(context: Context, path: String) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_MODEL_PATH, path.trim()).apply()
    }

    suspend fun parseFromUri(
        context: Context,
        uri: Uri,
        availableCategories: List<String> = emptyList()
    ): ParsedReceipt = withContext(Dispatchers.IO) {
        val ocrText = runMlKitOcr(context, uri)
        if (ocrText.isBlank()) {
            return@withContext ParsedReceipt(0L, "Struk", "LLM Lokal (OCR kosong)")
        }

        val modelFile = File(getModelPath(context))
        if (modelFile.exists() && modelFile.length() > 0L) {
            val parsed = runLocalLlmJson(modelFile.absolutePath, ocrText, availableCategories)
            if (parsed != null && parsed.totalAmount > 0L) {
                return@withContext parsed
            }
            return@withContext parseRegexFallback(ocrText, "Regex (LLM gagal/kosong)")
        }

        parseRegexFallback(ocrText, "Regex (Model belum ada)")
    }

    private suspend fun runMlKitOcr(context: Context, uri: Uri): String {
        return try {
            suspendCancellableCoroutine { cont ->
                TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
                    .process(InputImage.fromFilePath(context, uri))
                    .addOnSuccessListener { cont.resume(it.text) }
                    .addOnFailureListener { cont.resume("") }
            }
        } catch (_: Exception) {
            ""
        }
    }

    private fun cleanOcrForPrompt(raw: String): String {
        val junkRegex = Regex("^[-=*_~.#]{3,}$")
        val cleaned = raw.lines()
            .map { it.trim() }
            .filter { line -> line.isNotEmpty() && !junkRegex.matches(line) }
            .joinToString("\n")
        return if (cleaned.length > 1400) cleaned.take(1400) else cleaned
    }

    private fun getOrCreateEngine(modelPath: String): Pair<Engine, String>? {
        synchronized(engineLock) {
            val existing = cachedEngine
            if (existing != null && cachedModelPath == modelPath) {
                return existing to cachedBackendLabel
            }

            if (existing != null) {
                try { existing.close() } catch (_: Throwable) {}
                cachedEngine = null
                cachedModelPath = null
            }

            val cachePath = File(modelPath).parentFile?.let {
                File(it, "litert_cache").apply { mkdirs() }.path
            }

            val candidates = listOf(
                Backend.GPU() to "LiteRT-LM GPU",
                Backend.CPU() to "LiteRT-LM CPU"
            )

            for ((backend, label) in candidates) {
                try {
                    val config = EngineConfig(
                        modelPath = modelPath,
                        backend = backend,
                        cacheDir = cachePath
                    )
                    val eng = Engine(config)
                    eng.initialize()
                    cachedEngine = eng
                    cachedModelPath = modelPath
                    cachedBackendLabel = label
                    return eng to label
                } catch (_: Throwable) {
                    // Coba kandidat backend berikutnya
                }
            }
            return null
        }
    }

    private fun resetCachedEngine() {
        synchronized(engineLock) {
            try { cachedEngine?.close() } catch (_: Throwable) {}
            cachedEngine = null
            cachedModelPath = null
        }
    }

    private fun runLocalLlmJson(
        modelPath: String,
        ocrText: String,
        availableCategories: List<String>
    ): ParsedReceipt? {
        val compactOcr = cleanOcrForPrompt(ocrText)
        if (compactOcr.isBlank()) return null

        val categoryHint = if (availableCategories.isNotEmpty()) {
            "Kategori: ${availableCategories.joinToString(", ")}."
        } else {
            ""
        }

        val prompt = """
            Ubah struk berikut ke JSON valid satu baris tanpa penjelasan.
            Format: {"merchant":"toko","items":[{"name":"item","price":10000,"suggestedCategory":"kategori"}],"total":10000}
            $categoryHint
            Struk:
            $compactOcr
        """.trimIndent()

        val (eng, engineLabel) = getOrCreateEngine(modelPath) ?: return null

        return try {
            eng.createConversation(ConversationConfig()).use { conv ->
                val resp = conv.sendMessage(Message.of(prompt))
                val raw = resp.toString()
                val startIdx = raw.indexOf('{')
                val endIdx = raw.lastIndexOf('}')
                if (startIdx >= 0 && endIdx > startIdx) {
                    val obj = JSONObject(raw.substring(startIdx, endIdx + 1))
                    val merchant = obj.optString("merchant", "Belanja").ifBlank { "Belanja" }
                    val itemsArr = obj.optJSONArray("items")
                    val items = mutableListOf<ParsedReceiptItem>()

                    if (itemsArr != null) {
                        for (i in 0 until itemsArr.length()) {
                            val item = itemsArr.optJSONObject(i) ?: continue
                            val name = item.optString("name", "").trim()
                            val price = parseAmount(item, "price")
                            val cat = item.optString("suggestedCategory", "Lainnya").ifBlank { "Lainnya" }
                            if (name.isNotEmpty() && price > 0L) {
                                items.add(ParsedReceiptItem(name = name, amount = price, suggestedCategory = cat))
                            }
                        }
                    }

                    val total = if (items.isNotEmpty()) items.sumOf { it.amount } else parseAmount(obj, "total")
                    if (items.isNotEmpty() || total > 0L) {
                        return ParsedReceipt(
                            merchant = merchant,
                            totalAmount = total,
                            items = items,
                            sourceEngine = engineLabel
                        )
                    }
                }
            }
            null
        } catch (_: Throwable) {
            resetCachedEngine()
            null
        }
    }

    private fun parseAmount(obj: JSONObject, key: String): Long {
        return when (val v = obj.opt(key)) {
            is Number -> v.toLong()
            is String -> v.replace(Regex("[^0-9]"), "").toLongOrNull() ?: 0L
            else -> 0L
        }
    }

    private fun parseRegexFallback(raw: String, label: String): ParsedReceipt {
        val lines = raw.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val merchant = lines.firstOrNull { it.length > 2 && !it.all { c -> c.isDigit() } } ?: "Struk Lokal"
        val rx = Regex("""\b\d{1,3}(?:[.,]\d{3})+\b""")
        var total: Long? = null
        for (i in lines.indices) {
            val u = lines[i].uppercase()
            if (u.contains("TOTAL") && !u.contains("SUB") && !u.contains("HEMAT")) {
                total = rx.findAll(lines.subList(i, minOf(i + 2, lines.size)).joinToString(" "))
                    .mapNotNull { it.value.replace(".", "").replace(",", "").toLongOrNull() }
                    .filter { it in 500L..500_000_000L }.maxOrNull()
                if (total != null) break
            }
        }
        val fb = rx.findAll(raw)
            .mapNotNull { it.value.replace(".", "").replace(",", "").toLongOrNull() }
            .filter { it in 500L..500_000_000L }.maxOrNull() ?: 0L
        return ParsedReceipt(total ?: fb, merchant, label)
    }
}
