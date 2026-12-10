package com.catat.uang.ui.components

import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.catat.uang.util.ReceiptScanner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@Composable
fun LocalModelConfigDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var pathInput by remember { mutableStateOf(ReceiptScanner.getModelPath(context)) }
    var isCopying by remember { mutableStateOf(false) }
    var statusMsg by remember { mutableStateOf<String?>(null) }

    val fileObj = remember(pathInput) { File(pathInput.trim()) }
    val exists = fileObj.exists() && fileObj.length() > 0L
    val sizeMb = if (exists) fileObj.length() / (1024 * 1024) else 0L

    val picker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            isCopying = true
            statusMsg = "Menyalin model ke penyimpanan privat aplikasi..."
            scope.launch {
                val copiedPath = withContext(Dispatchers.IO) {
                    try {
                        var fileName = "local_model.litertlm"
                        context.contentResolver.query(uri, null, null, null, null)?.use { c ->
                            val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                            if (idx >= 0 && c.moveToFirst()) {
                                fileName = c.getString(idx) ?: fileName
                            }
                        }
                        val dir = File(context.filesDir, "models").apply { mkdirs() }
                        dir.listFiles()?.forEach { if (it.name != fileName) it.delete() }
                        val dest = File(dir, fileName)
                        context.contentResolver.openInputStream(uri)?.use { input ->
                            dest.outputStream().use { output -> input.copyTo(output) }
                        }
                        dest.absolutePath
                    } catch (_: Exception) {
                        null
                    }
                }
                isCopying = false
                if (copiedPath != null) {
                    pathInput = copiedPath
                    ReceiptScanner.saveModelPath(context, copiedPath)
                    statusMsg = "Model siap digunakan secara offline!"
                } else {
                    statusMsg = "Gagal menyalin file model."
                }
            }
        }
    }

    AlertDialog(
        onDismissRequest = { if (!isCopying) onDismiss() },
        title = { Text("Pengaturan AI Lokal (.litertlm)", fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "Status: " + if (exists) "Tersedia ($sizeMb MB)" else "File tidak ditemukan",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (exists) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                )

                OutlinedButton(
                    onClick = { picker.launch(arrayOf("*/*")) },
                    enabled = !isCopying,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(if (isCopying) "Menyalin Model..." else "Pilih File .litertlm dari Perangkat")
                }

                OutlinedTextField(
                    value = pathInput,
                    onValueChange = { newText: String ->
                        pathInput = newText
                        statusMsg = null
                    },
                    label = { Text("Jalur Absolut File Model") },
                    singleLine = true,
                    enabled = !isCopying,
                    modifier = Modifier.fillMaxWidth()
                )

                if (statusMsg != null) {
                    Text(text = statusMsg!!, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !isCopying,
                onClick = {
                    ReceiptScanner.saveModelPath(context, pathInput)
                    onDismiss()
                }
            ) { Text("Simpan") }
        },
        dismissButton = {
            TextButton(enabled = !isCopying, onClick = onDismiss) { Text("Tutup") }
        }
    )
}
