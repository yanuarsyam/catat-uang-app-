package com.catat.uang.util

import android.content.Context
import android.net.Uri
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Contents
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

    private fun runLocalLlmJson(
        modelPath: String,
        ocrText: String,
        cats: List<String>
    ): ParsedReceipt? {
        var engine: Engine? = null
        var initialized = false
        return try {
            val future = llmExecutor.submit<ParsedReceipt?> {
                val catHint = if (cats.isNotEmpty()) {
                    "Pilih 'category' dari: ${cats.joinToString(", ")}."
                } else {
                    "Isi 'category' bahasa Indonesia."
                }
                val prompt = """
                    Ekstrak teks struk berikut menjadi JSON saja tanpa penjelasan tambahan:
                    {"merchant":"Nama toko","total":0,"items":[{"name":"Barang","amount":0,"category":"Kategori"}]}
                    'total' adalah total akhir bayar (angka integer Rupiah, abaikan SKU/barcode).
                    'amount' adalah harga akhir item dalam angka integer Rupiah.
                    $catHint
                    Teks struk:
                    $ocrText
                """.trimIndent()

                val config = EngineConfig(
                    modelPath = modelPath,
                    backend = Backend.CPU()
                )
                val eng = Engine(config)
                eng.initialize()
                engine = eng
                initialized = true

                val conv = eng.createConversation(ConversationConfig())
                try {
                    val reply = conv.sendMessage(
                        Message.of(Contents.of(listOf(Contents.Text(prompt))))
                    )
                    val raw = reply.toString()
                    val s = raw.indexOf('{')
                    val e = raw.lastIndexOf('}')
                    if (s == -1 || e <= s) return@submit null

                    val obj = JSONObject(raw.substring(s, e + 1))
                    val merchant = obj.optString("merchant", "Belanja Struk")
                        .trim().ifEmpty { "Belanja Struk" }
                    var total = parseAmount(obj, "total")
                    val items = mutableListOf<ParsedReceiptItem>()
                    val arr = obj.optJSONArray("items")
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            val it = arr.optJSONObject(i) ?: continue
                            val n = it.optString("name", "").trim()
                            val a = parseAmount(it, "amount")
                            if (n.isNotEmpty() && a > 0L) {
                                items.add(
                                    ParsedReceiptItem(
                                        name = n,
                                        amount = a,
                                        suggestedCategory = it.optString("category", "").trim()
                                    )
                                )
                            }
                        }
                    }
                    if (total <= 0L && items.isNotEmpty()) total = items.sumOf { it.amount }
                    if (total <= 0L) return@submit null

                    ParsedReceipt(
                        totalAmount = total,
                        merchant = merchant,
                        sourceEngine = "LiteRT-LM Lokal",
                        items = items
                    )
                } finally {
                    try { conv.close() } catch (_: Exception) {}
                }
            }
            future.get()
        } catch (_: Exception) {
            null
        } finally {
            if (initialized && engine != null) {
                try {
                    llmExecutor.submit {
                        try { engine?.close() } catch (_: Exception) {}
                    }.get()
                } catch (_: Exception) {}
            }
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
