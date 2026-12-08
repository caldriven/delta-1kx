package com.alex.mfppro.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.alex.mfppro.data.FileLog
import com.alex.mfppro.data.Log
import com.alex.mfppro.data.Repo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.FileDialog
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/** "Logs" in the top bar: export the kept days to one file, open the folder, or clear them. */
@Composable
fun LogsMenu(repo: Repo) {
    var open by remember { mutableStateOf(false) }
    var clearAsk by remember { mutableStateOf(false) }
    var size by remember { mutableLongStateOf(0L) }
    val scope = rememberCoroutineScope()

    fun export() {
        val name = "delta1kx-logs-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd-HHmm")) + ".txt"
        val d = FileDialog(null as java.awt.Frame?, "Export logs", FileDialog.SAVE).apply { file = name; isVisible = true }
        val to = d.file?.let { File(d.directory, it) } ?: return
        scope.launch {
            val ok = withContext(Dispatchers.IO) { runCatching { to.outputStream().use { FileLog.export(it) } } }
            ok.onFailure { Log.w("Logs", "export failed: ${it.message}") }
            repo.postMessage(if (ok.isSuccess) "Logs saved to ${to.name}" else "Export failed: ${ok.exceptionOrNull()?.message}")
        }
    }

    Box {
        Btn("Logs") { open = true; scope.launch { size = withContext(Dispatchers.IO) { FileLog.size() } } }
        DropdownMenu(open, { open = false }) {
            Text("Kept ${FileLog.KEEP_DAYS} days · " + mb(size), style = label, modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp))
            DropdownMenuItem(text = { Text("Export logs…", fontSize = 13.sp) }, onClick = { open = false; export() })
            DropdownMenuItem(text = { Text("Open log folder", fontSize = 13.sp) }, onClick = {
                open = false
                FileLog.dir?.let { runCatching { it.mkdirs(); java.awt.Desktop.getDesktop().open(it) }.onFailure { e -> repo.postMessage("Can't open ${it.path}: ${e.message}") } }
            })
            DropdownMenuItem(text = { Text("Clear logs", fontSize = 13.sp, color = D.down) }, onClick = { open = false; clearAsk = true })
        }
    }
    if (clearAsk) AlertDialog(
        onDismissRequest = { clearAsk = false },
        title = { Text("Clear logs?") },
        text = { Text("Deletes every kept log file, today's too. Export first if you want to send them.") },
        confirmButton = {
            TextButton({
                clearAsk = false
                scope.launch {
                    val ok = withContext(Dispatchers.IO) { FileLog.clear() }
                    Log.i("Logs", "logs cleared")
                    repo.postMessage(if (ok) "Logs cleared" else "Couldn't clear the logs")
                }
            }) { Text("Clear", color = D.down) }
        },
        dismissButton = { TextButton({ clearAsk = false }) { Text("Cancel") } },
    )
}

private fun mb(b: Long) = if (b < 1_048_576) "${(b + 1023) / 1024} KB" else String.format(Locale.US, "%.1f MB", b / 1_048_576.0)
