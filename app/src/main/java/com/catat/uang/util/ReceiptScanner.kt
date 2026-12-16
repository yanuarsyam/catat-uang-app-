package com.catat.uang.util

import android.content.Context
import android.net.Uri
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.coroutines.resume
import kotlin.math.min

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
    private const val DEFAULT_MODEL_PATH = ""

    // Model utama di urutan pertama, diikuti cadangan model cloud
    private val CLOUD_MODELS = listOf(
        "gemini-3.5-flash-lite",
        "gemini-2.5-flash-lite",
        "gemini-2.5-flash",
        "gemini-2.0-flash-lite"
    )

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
            return@withContext ParsedReceipt(0L, "Struk", "Cloud (OCR kosong)")
        }

        val apiKey = getApiKey(context)
        if (apiKey.isBlank()) {
            return@withContext parseRegexFallback(ocrText, "Regex (API Key kosong)")
        }

        val cloudParsed = runCloudGeminiChain(apiKey, ocrText, availableCategories)
        if (cloudParsed != null && (cloudParsed.totalAmount > 0L || cloudParsed.items.isNotEmpty())) {
            return@withContext cloudParsed
        }

        parseRegexFallback(ocrText, "Regex (Cloud gagal/offline)")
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
        val junkRegex = Regex("^[-=*_.~#]{3,}$")
        val cleaned = raw.lines()
            .map { it.trim() }
            .filter { line -> line.isNotEmpty() && !junkRegex.matches(line) }
            .joinToString("\n")
        return if (cleaned.length > 1800) cleaned.take(1800) else cleaned
    }

    private fun runCloudGeminiChain(
        apiKey: String,
        ocrText: String,
        availableCategories: List<String>
    ): ParsedReceipt? {
        val compactOcr = cleanOcrForPrompt(ocrText)
        if (compactOcr.isBlank()) return null

        val categoryHint = if (availableCategories.isNotEmpty()) {
            "Gunakan kategori yang paling sesuai dari daftar berikut jika cocok: ${availableCategories.joinToString(", ")}."
        } else {
            ""
        }

        val prompt = """
            Ekstrak data struk belanja berikut menjadi JSON valid satu baris saja tanpa markdown atau penjelasan tambahan.
            Format: {"merchant":"nama_toko","items":[{"name":"nama_item","price":10000,"suggestedCategory":"kategori"}],"total":10000}
            $categoryHint
            Teks struk:
            $compactOcr
        """.trimIndent()

        for (model in CLOUD_MODELS) {
            try {
                val rawText = callGeminiGenerateContent(apiKey, model, prompt) ?: continue
                val parsed = parseReceiptJson(rawText, "Gemini Cloud ($model)")
                if (parsed != null && (parsed.totalAmount > 0L || parsed.items.isNotEmpty())) {
                    return parsed
                }
            } catch (_: Exception) {
                // Lanjut ke model cadangan berikutnya di CLOUD_MODELS
            }
        }
        return null
    }

    private fun callGeminiGenerateContent(
        apiKey: String,
        model: String,
        prompt: String
    ): String? {
        val encodedKey = URLEncoder.encode(apiKey, "UTF-8")
        val endpoint = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$encodedKey"
        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15_000
            readTimeout = 25_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
        }

        val payload = JSONObject().apply {
            put(
                "contents",
                JSONArray().put(
                    JSONObject().put(
                        "parts",
                        JSONArray().put(JSONObject().put("text", prompt))
                    )
                )
            )
            put(
                "generationConfig",
                JSONObject().apply {
                    put("temperature", 0.1)
                    put("responseMimeType", "application/json")
                }
            )
        }

        return try {
            OutputStreamWriter(conn.outputStream, "UTF-8").use { writer ->
                writer.write(payload.toString())
                writer.flush()
            }

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.let { s ->
                BufferedReader(InputStreamReader(s, "UTF-8")).use { it.readText() }
            }.orEmpty()

            if (code !in 200..299 || body.isBlank()) {
                return null
            }

            extractTextFromGeminiResponse(body)
        } finally {
            conn.disconnect()
        }
    }

    private fun extractTextFromGeminiResponse(responseBody: String): String? {
        val root = JSONObject(responseBody)
        val candidates = root.optJSONArray("candidates") ?: return null
        if (candidates.length() == 0) return null
        val content = candidates.optJSONObject(0)?.optJSONObject("content") ?: return null
        val parts = content.optJSONArray("parts") ?: return null
        val sb = StringBuilder()
        for (i in 0 until parts.length()) {
            val partText = parts.optJSONObject(i)?.optString("text", "").orEmpty()
            if (partText.isNotEmpty()) {
                sb.append(partText)
            }
        }
        return sb.toString().takeIf { it.isNotBlank() }
    }

    private fun parseReceiptJson(raw: String, sourceLabel: String): ParsedReceipt? {
        val cleaned = raw
            .replace("```json", "", ignoreCase = true)
            .replace("```", "")
            .trim()
        val startIdx = cleaned.indexOf('{')
        val endIdx = cleaned.lastIndexOf('}')
        if (startIdx < 0 || endIdx <= startIdx) return null

        val obj = JSONObject(cleaned.substring(startIdx, endIdx + 1))
        val merchant = obj.optString("merchant", "Belanja").trim().ifBlank { "Belanja" }
        val itemsArr = obj.optJSONArray("items")
        val items = mutableListOf<ParsedReceiptItem>()

        if (itemsArr != null) {
            for (i in 0 until itemsArr.length()) {
                val item = itemsArr.optJSONObject(i) ?: continue
                val name = item.optString("name", "").trim()
                val price = parseAmount(item, "price")
                val cat = item.optString("suggestedCategory", "Lainnya").trim().ifBlank { "Lainnya" }
                if (name.isNotEmpty() && price > 0L) {
                    items.add(ParsedReceiptItem(name = name, amount = price, suggestedCategory = cat))
                }
            }
        }

        val parsedTotal = parseAmount(obj, "total")
        val total = if (parsedTotal > 0L) {
            parsedTotal
        } else if (items.isNotEmpty()) {
            items.sumOf { it.amount }
        } else {
            0L
        }

        if (items.isEmpty() && total <= 0L) return null

        return ParsedReceipt(
            totalAmount = total,
            merchant = merchant,
            sourceEngine = sourceLabel,
            items = items
        )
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
                total = rx.findAll(lines.subList(i, min(i + 2, lines.size)).joinToString(" "))
                    .mapNotNull { it.value.replace(".", "").replace(",", "").toLongOrNull() }
                    .filter { it in 500L..500_000_000L }
                    .maxOrNull()
                if (total != null) break
            }
        }
        val fb = rx.findAll(raw)
            .mapNotNull { it.value.replace(".", "").replace(",", "").toLongOrNull() }
            .filter { it in 500L..500_000_000L }
            .maxOrNull() ?: 0L
        return ParsedReceipt(total ?: fb, merchant, label)
    }
}
