package com.catat.uang.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import com.catat.uang.BuildConfig
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlin.coroutines.resume

data class ParsedReceiptItem(val name: String, val amount: Long, val suggestedCategory: String)
data class ParsedReceipt(
    val totalAmount: Long,
    val merchant: String,
    val sourceEngine: String,
    val items: List<ParsedReceiptItem> = emptyList()
)

object ReceiptScanner {
    private const val PREF_NAME = "catat_uang_prefs"
    private const val KEY_GEMINI = "gemini_api_key"

    fun getApiKey(context: Context): String {
        val saved = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_GEMINI, "")?.trim().orEmpty()
        return saved.ifEmpty { BuildConfig.GEMINI_API_KEY.trim() }
    }

    fun saveApiKey(context: Context, key: String) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_GEMINI, key.trim()).apply()
    }

    suspend fun parseFromUri(
        context: Context,
        uri: Uri,
        availableCategories: List<String> = emptyList()
    ): ParsedReceipt = withContext(Dispatchers.IO) {
        val apiKey = getApiKey(context)
        var reason = "API Key kosong"
        if (apiKey.isNotEmpty()) {
            val base64 = encodeUriToBase64(context, uri)
            if (base64 == null) {
                reason = "Gagal baca gambar"
            } else {
                val models = listOf(
                    "gemini-3.5-flash-lite" to "Gemini 3.5 Flash-Lite",
                    "gemini-3.1-flash-lite" to "Gemini 3.1 Flash-Lite",
                    "gemini-3.6-flash" to "Gemini 3.6 Flash",
                    "gemini-3.8-flash" to "Gemini 3.8 Flash"
                )
                for ((modelId, label) in models) {
                    val (res, err) = callGemini(base64, apiKey, modelId, label, availableCategories)
                    if (res != null && res.totalAmount > 0L) return@withContext res
                    reason = err
                }
            }
        }
        parseWithMlKit(context, uri, reason)
    }

    private fun encodeUriToBase64(context: Context, uri: Uri): String? = try {
        val bmp = context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) } ?: return null
        val scale = minOf(1280f / bmp.width, 1280f / bmp.height, 1f)
        val outBmp = if (scale < 1f) Bitmap.createScaledBitmap(bmp, (bmp.width * scale).toInt(), (bmp.height * scale).toInt(), true) else bmp
        val baos = ByteArrayOutputStream()
        outBmp.compress(Bitmap.CompressFormat.JPEG, 80, baos)
        Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
    } catch (_: Exception) { null }

    private fun parseAmount(obj: JSONObject, key: String): Long = when (val v = obj.opt(key)) {
        is Number -> v.toLong()
        is String -> v.replace(Regex("[^0-9]"), "").toLongOrNull() ?: 0L
        else -> 0L
    }

    private fun callGemini(
        base64: String, apiKey: String, modelId: String, label: String, cats: List<String>
    ): Pair<ParsedReceipt?, String> = try {
        val catHint = if (cats.isNotEmpty()) "Pilih 'category' dari: ${cats.joinToString(", ")}." else "Isi 'category' bahasa Indonesia."
        val prompt = """Ekstrak struk ke JSON: {"merchant":"Nama toko","total":0,"items":[{"name":"Barang","amount":0,"category":"Kategori"}]}. 'total' adalah total akhir bayar (abaikan SKU/barcode). 'amount' harga integer Rupiah setelah diskon. $catHint"""
        val payload = JSONObject().put("contents", JSONArray().put(JSONObject().put("parts", JSONArray()
            .put(JSONObject().put("text", prompt))
            .put(JSONObject().put("inline_data", JSONObject().put("mime_type", "image/jpeg").put("data", base64))))))
            .put("generationConfig", JSONObject().put("responseMimeType", "application/json"))

        val conn = (URL("https://generativelanguage.googleapis.com/v1beta/models/$modelId:generateContent?key=$apiKey").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            setRequestProperty("Content-Type", "application/json")
            connectTimeout = 20000; readTimeout = 35000; doOutput = true
        }
        conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }

        if (conn.responseCode != 200) return null to "HTTP ${conn.responseCode}"
        val parts = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            .getJSONArray("candidates").getJSONObject(0).getJSONObject("content").getJSONArray("parts")
        var raw = ""
        for (i in 0 until parts.length()) {
            val p = parts.getJSONObject(i)
            if (!p.optBoolean("thought", false) && p.has("text")) { raw = p.getString("text"); break }
        }
        val s = raw.indexOf('{'); val e = raw.lastIndexOf('}')
        if (s == -1 || e <= s) return null to "Format JSON tidak valid"

        val obj = JSONObject(raw.substring(s, e + 1))
        val merchant = obj.optString("merchant", "Belanja Struk").trim().ifEmpty { "Belanja Struk" }
        var total = parseAmount(obj, "total")
        val items = mutableListOf<ParsedReceiptItem>()
        val arr = obj.optJSONArray("items")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val it = arr.optJSONObject(i) ?: continue
                val n = it.optString("name", "").trim()
                val a = parseAmount(it, "amount")
                if (n.isNotEmpty() && a > 0L) items.add(ParsedReceiptItem(n, a, it.optString("category", "").trim()))
            }
        }
        if (total <= 0L && items.isNotEmpty()) total = items.sumOf { it.amount }
        if (total <= 0L) return null to "Total terbaca 0"
        ParsedReceipt(total, merchant, label, items) to ""
    } catch (e: Exception) { null to e.javaClass.simpleName }

    private suspend fun parseWithMlKit(context: Context, uri: Uri, reason: String): ParsedReceipt = try {
        val raw = suspendCancellableCoroutine { cont ->
            TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS).process(InputImage.fromFilePath(context, uri))
                .addOnSuccessListener { cont.resume(it.text) }.addOnFailureListener { cont.resume("") }
        }
        val lines = raw.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val merchant = lines.firstOrNull { it.length > 2 && !it.all { c -> c.isDigit() } } ?: "Struk Offline"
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
        val fb = rx.findAll(raw).mapNotNull { it.value.replace(".", "").replace(",", "").toLongOrNull() }
            .filter { it in 500L..500_000_000L }.maxOrNull() ?: 0L
        ParsedReceipt(total ?: fb, merchant, "OCR Offline ($reason)")
    } catch (_: Exception) { ParsedReceipt(0L, "Struk", "OCR Offline ($reason)") }
}
