package com.oneui.dsumanager

import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.util.Locale

data class DsuStatus(
    val hasRoot: Boolean = false,
    val loaded: Boolean = false,
    val installed: Boolean = false,
    val enabled: Boolean = false,
    val inUse: Boolean = false,
    val oneShot: Boolean = true,
    val sticky: Boolean = false,
    val activeSlot: String = "",
    val userdataBytes: Long = 0L,
    val dataFreeBytes: Long = 0L,
    val dataTotalBytes: Long = 0L,
    val partitions: String = "",
    val hasMetaEnc: Boolean = false,
    val error: String? = null,
)

data class DsuFileInfo(
    val format: String = "unknown",
    val fileSize: Long = 0L,
    val osBytes: Long = 0L,
    val partitions: String = "",
)

object DsuController {
    private const val HELPER_ASSET = "dsu_helper.dex"
    private const val HELPER_DEST = "/data/local/tmp/oneui_dsu_helper.dex"
    private const val HELPER_CLASS = "com.oneui.dsumanager.root.DsuHelper"

    fun ensureHelperDeployed(context: Context): Boolean {
        return try {
            val localDex = File(context.cacheDir, HELPER_ASSET)
            context.assets.open(HELPER_ASSET).use { input ->
                FileOutputStream(localDex).use { output ->
                    input.copyTo(output)
                }
            }
            val cmd = "cp ${shellQuote(localDex.absolutePath)} ${shellQuote(HELPER_DEST)} " +
                "&& chmod 644 ${shellQuote(HELPER_DEST)} && id"
            val p = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText()
            p.waitFor() == 0 && out.contains("uid=0")
        } catch (_: Throwable) {
            false
        }
    }

    fun runHelper(args: String, onLine: ((String) -> Unit)? = null): Int {
        val cmd = "CLASSPATH=$HELPER_DEST /system/bin/app_process /system/bin $HELPER_CLASS $args"
        return try {
            val p = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
            BufferedReader(InputStreamReader(p.inputStream)).use { br ->
                var line = br.readLine()
                while (line != null) {
                    onLine?.invoke(line)
                    line = br.readLine()
                }
            }
            p.waitFor()
        } catch (t: Throwable) {
            onLine?.invoke("ERROR ${t.message ?: t.javaClass.simpleName}")
            -1
        }
    }

    fun fetchStatus(context: Context): DsuStatus {
        if (!ensureHelperDeployed(context)) {
            return DsuStatus(hasRoot = false, loaded = true, error = "Root permission required")
        }
        val map = mutableMapOf<String, String>()
        var inStatus = false
        var err: String? = null
        val rc = runHelper("status") { line ->
            when {
                line == "STATUS_BEGIN" -> inStatus = true
                line == "STATUS_END" -> inStatus = false
                inStatus -> {
                    val eq = line.indexOf('=')
                    if (eq > 0) map[line.substring(0, eq)] = line.substring(eq + 1)
                }
                line.startsWith("ERROR ") -> err = line.removePrefix("ERROR ")
            }
        }
        if (rc != 0 || map.isEmpty()) {
            return DsuStatus(hasRoot = true, loaded = true, error = err ?: "Failed to read dynamic_system")
        }
        return DsuStatus(
            hasRoot = true,
            loaded = true,
            installed = map["installed"].equals("true", ignoreCase = true),
            enabled = map["enabled"].equals("true", ignoreCase = true),
            inUse = map["in_use"].equals("true", ignoreCase = true),
            oneShot = map["one_shot"].equals("true", ignoreCase = true),
            sticky = map["sticky"].equals("true", ignoreCase = true),
            activeSlot = map["active_slot"].orEmpty(),
            userdataBytes = map["userdata_bytes"]?.toLongOrNull() ?: 0L,
            dataFreeBytes = map["data_free_bytes"]?.toLongOrNull() ?: 0L,
            dataTotalBytes = map["data_total_bytes"]?.toLongOrNull() ?: 0L,
            partitions = map["partitions"].orEmpty(),
            hasMetaEnc = map["has_meta_enc"].equals("true", ignoreCase = true),
        )
    }

    fun inspectFile(context: Context, path: String): DsuFileInfo? {
        if (!ensureHelperDeployed(context)) return null
        val map = mutableMapOf<String, String>()
        var inInspect = false
        val rc = runHelper("inspect ${shellQuote(path)}") { line ->
            when {
                line == "INSPECT_BEGIN" -> inInspect = true
                line == "INSPECT_END" -> inInspect = false
                inInspect -> {
                    val eq = line.indexOf('=')
                    if (eq > 0) map[line.substring(0, eq)] = line.substring(eq + 1)
                }
            }
        }
        if (rc != 0 || map.isEmpty()) return null
        return DsuFileInfo(
            format = map["format"].orEmpty(),
            fileSize = map["file_size"]?.toLongOrNull() ?: 0L,
            osBytes = map["os_bytes"]?.toLongOrNull() ?: 0L,
            partitions = map["partitions"].orEmpty(),
        )
    }

    fun resolveUriToPath(context: Context, uri: Uri): String? {
        return try {
            if ("file".equals(uri.scheme, ignoreCase = true)) {
                return uri.path
            }
            if (DocumentsContract.isDocumentUri(context, uri)) {
                val docId = DocumentsContract.getDocumentId(uri)
                when (uri.authority) {
                    "com.android.externalstorage.documents" -> {
                        val parts = docId.split(":", limit = 2)
                        val type = parts[0]
                        val rel = parts.getOrElse(1) { "" }
                        return if ("primary".equals(type, ignoreCase = true)) {
                            "${Environment.getExternalStorageDirectory().absolutePath}/$rel"
                        } else {
                            "/storage/$type/$rel"
                        }
                    }
                    "com.android.providers.downloads.documents" -> {
                        if (docId.startsWith("raw:")) return docId.removePrefix("raw:")
                        val name = queryDisplayName(context, uri)
                        if (name != null) {
                            return "${Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).absolutePath}/$name"
                        }
                    }
                }
            }
            val name = queryDisplayName(context, uri) ?: return null
            val dl = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), name)
            if (dl.exists()) dl.absolutePath else null
        } catch (_: Throwable) {
            null
        }
    }

    private fun queryDisplayName(context: Context, uri: Uri): String? {
        return try {
            val cursor: Cursor? = context.contentResolver.query(
                uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null
            )
            cursor?.use { if (it.moveToFirst()) it.getString(0) else null }
        } catch (_: Throwable) {
            null
        }
    }

    fun shellQuote(s: String): String = "'" + s.replace("'", "'\"'\"'") + "'"

    fun formatGiB(bytes: Long): String {
        return if (bytes >= 1024L * 1024L * 1024L) {
            String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
        } else {
            String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
        }
    }
}
