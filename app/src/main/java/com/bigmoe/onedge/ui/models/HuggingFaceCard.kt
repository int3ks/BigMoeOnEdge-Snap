package com.bigmoe.onedge.ui.models

import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import java.io.File
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import com.bigmoe.onedge.core.t
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import kotlinx.coroutines.delay
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.foundation.background
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

/** One GGUF file of a Hugging Face repo. */
internal data class HfFile(val path: String, val bytes: Long, val date: String? = null)

/** A repo found by the search, with the GGUF files that match the chosen formats (all GGUFs when none is chosen). */
private data class HfRepo(val id: String, val downloads: Long, val files: List<HfFile>?, val moe: Boolean? = null, val params: Long? = null)

/** Formats to filter by; matched in the file name, case-insensitive, as a whole token. */
private val HF_FORMATS = listOf("Q4_0", "Q4_1", "Q4_K_S", "Q4_K_M", "Q4_K_XL", "IQ4_NL", "IQ4_XS", "Q5_K_M", "Q6_K", "Q8_0", "Q3_K_M", "Q2_K", "IQ2_XS", "MXFP4")

/**
 * Format guide, best start first. t/s and seconds are from the performance log (Qwen4-35B-A3B, 8.18); "error" is the
 * mean KL divergence bartowski measured for his Qwen4-35B-A3B files. "NPU" = the Hexagon backend takes the format as an
 * expert weight (htp_is_tiled_weight_type in ggml-hexagon/htp-repack.h): keep it in step when llama.cpp moves.
 */
private val HF_LEGEND = listOf(
    "IQ4_XS" to "4.25 bit · best start · smallest of the 4-bit formats: more experts fit the cache, the NPU has less to read · NPU yes since 8.18 (before, its experts ran on the CPU) · error 0.066 · as fast as Q4_0 on an S25 Ultra: 6.0–6.2 t/s, 500 tokens read in 15–17 s",
    "IQ4_NL" to "4.5 bit · decode like Q4_0 · NPU yes · error 0.064 · Unsloth's UD-IQ4_NL is a mix whose experts are Q4_K, IQ4_XS and Q5_K",
    "Q4_K_S" to "~4.6 bit · NPU yes · error 0.063",
    "Q4_K_M" to "~4.85 bit · about 15 % more to read than IQ4_XS · NPU yes · error 0.059 · a good choice with plenty of RAM: UD-Q4_K_M reached 9.8 t/s on a 16 GB tablet with a fan",
    "Q4_K_L / Q4_K_XL" to "~5 bit · Q4_K_M with more sensitive tensors in Q5_K/Q6_K/Q8_0 · NPU yes · error 0.053 (Q4_K_L) · a bit bigger, a bit better",
    "Q4_0" to "4.5 bit · S25 Ultra without a fan: 5.7–6.7 t/s, 500 tokens read in 15–17 s, no faster than IQ4_XS · NPU yes · clearly the worst of the 4-bit formats: error 0.153, more than twice that of IQ4_XS at the same size",
    "Q4_1" to "5.0 bit · 11 % more to read than Q4_0 · NPU yes · error 0.099",
    "Q5_K_M / Q6_K" to "5.7 / 6.6 bit · much bigger: more flash reads, fewer experts in the cache · NPU yes · error 0.038 / 0.031, near lossless",
    "Q5_0 / Q5_1" to "5.5 / 6 bit · NPU yes since 8.18 · slower on the CPU than Q5_K, rarely offered",
    "Q8_0" to "8.5 bit · twice the bytes of a 4-bit file · NPU yes · error 0.029, lossless for practical use",
    "MXFP4" to "4.25 bit · good where the model was trained for it (gpt-oss) · NPU yes",
    "Q3_K_M / Q2_K" to "~3.9 / ~3 bit · NPU yes · error 0.129 (Q3_K_M), twice that of IQ4_XS · only when nothing bigger fits",
    "IQ3_S / IQ3_XXS" to "3.4 / 3.1 bit · NPU no: the CPU reads the prompt (S25 Ultra: 500 tokens in 39–40 s instead of 15–17 s) · decode slower too (3–4 t/s instead of about 6): more than twice the CPU work per weight",
    "IQ2_XXS / IQ2_XS" to "2.1 / 2.3 bit · NPU yes since 8.18 for IQ2_XXS, no for IQ2_XS · last resort for models that do not fit otherwise",
)

private fun httpGet(url: String): String {
    val c = HfAuth.open(url) {
        it.connectTimeout = 15000
        it.readTimeout = 30000
        it.setRequestProperty("User-Agent", "BigMoeOnEdge2")
    }
    try {
        if (c.responseCode !in 200..299) error(HfAuth.refused(c.responseCode))
        return c.inputStream.bufferedReader().use { it.readText() }
    } finally {
        c.disconnect()
    }
}

/**
 * The date of each file's last commit ("2026-12-07"), by Hugging Face's paths-info API (one POST for all paths).
 * Unknown dates stay null; a failure changes nothing.
 */
private fun withDates(repo: String, files: List<HfFile>): List<HfFile> = runCatching {
    if (files.isEmpty()) return files
    // A POST with a body: HfAuth.open reads the response before a body could be written, so it is opened here.
    val c = java.net.URL("https://huggingface.co/api/models/$repo/paths-info/main").openConnection() as java.net.HttpURLConnection
    try {
        c.connectTimeout = 15000
        c.readTimeout = 30000
        c.requestMethod = "POST"
        c.doOutput = true
        c.setRequestProperty("User-Agent", "BigMoeOnEdge2")
        c.setRequestProperty("Content-Type", "application/json")
        if (HfAuth.token.isNotBlank()) c.setRequestProperty("Authorization", "Bearer ${HfAuth.token}")
        val body = JSONObject().put("paths", JSONArray(files.map { it.path })).put("expand", true).toString()
        c.outputStream.use { it.write(body.toByteArray()) }
        if (c.responseCode !in 200..299) return files
        val arr = JSONArray(c.inputStream.bufferedReader().use { it.readText() })
        val dates = HashMap<String, String>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            o.optJSONObject("lastCommit")?.optString("date")?.takeIf { it.length >= 10 }?.let { dates[o.optString("path")] = it.substring(0, 10) }
        }
        files.map { f -> dates[f.path]?.let { f.copy(date = it) } ?: f }
    } finally {
        c.disconnect()
    }
}.getOrDefault(files)

/**
 * MoE or dense, from the GGUF header: reads the first MiB of the file with an HTTP range request and walks
 * the metadata for `<arch>.expert_count` (> 0 = MoE). True/false, or null when the header could not be
 * read or the key lies beyond the first MiB (behind a large array).
 */
private fun probeMoe(repo: String, path: String): Boolean? = runCatching {
    val url = "https://huggingface.co/$repo/resolve/main/" + path.split('/').joinToString("/") { Uri.encode(it) }
    val c = HfAuth.open(url) {
        it.connectTimeout = 15000
        it.readTimeout = 30000
        it.setRequestProperty("User-Agent", "BigMoeOnEdge2")
        it.setRequestProperty("Range", "bytes=0-1048575")
    }
    val bytes = try {
        if (c.responseCode !in 200..299) return@runCatching null
        val out = java.io.ByteArrayOutputStream()
        c.inputStream.use { ins ->
            val buf = ByteArray(65536)
            while (out.size() < 1048576) {
                val n = ins.read(buf); if (n < 0) break
                out.write(buf, 0, n)
            }
        }
        out.toByteArray()
    } finally { c.disconnect() }
    val b = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
    if (b.int != 0x46554747) return@runCatching null // "GGUF"
    b.int; b.long
    val nKv = b.long
    fun str(): String { val n = b.long.toInt(); val a = ByteArray(n); b.get(a); return String(a) }
    fun skip(type: Int) {
        when (type) {
            0, 1, 7 -> b.get()
            2, 3 -> b.short
            4, 5, 6 -> b.int
            10, 11, 12 -> b.long
            8 -> b.position(b.position() + b.long.toInt())
            9 -> { val t = b.int; val n = b.long; for (i in 0 until n) skip(t) }
            else -> error("type $type")
        }
    }
    for (i in 0 until nKv) {
        val key = str()
        val type = b.int
        if (key.endsWith(".expert_count")) {
            val v = when (type) { 4, 5 -> b.int.toLong(); 10, 11 -> b.long; 2, 3 -> b.short.toLong(); else -> { skip(type); 0L } }
            return@runCatching v > 0
        }
        skip(type)
    }
    false // every key read, none says experts: dense
}.getOrNull()

/** Parameter count from a repo name ("Qwen3.6-35B-A3B" -> 35e9, "Gemma-4-E4B" -> 4e9); the first "<n>B" token. */
private fun paramsFromName(id: String): Long? {
    val m = Regex("""(?:^|[-_/. ])[Ee]?(\d+(?:\.\d+)?)[Bb](?:$|[-_. ])""").find(id.substringAfter('/')) ?: return null
    return (m.groupValues[1].toDouble() * 1e9).toLong()
}

/** (id, downloads, parameter count): the count from the API's GGUF summary, else from the repo name. */
private fun searchRepos(query: String, sort: String): List<Triple<String, Long, Long?>> {
    val q = URLEncoder.encode(query.trim(), "UTF-8")
    val base = "https://huggingface.co/api/models?search=$q&filter=gguf&sort=$sort&direction=-1&limit=60"
    val text = runCatching { httpGet("$base&expand%5B%5D=gguf&expand%5B%5D=downloads") }.getOrElse { httpGet(base) }
    val arr = JSONArray(text)
    return (0 until arr.length()).map { i ->
        val o = arr.getJSONObject(i)
        val id = o.getString("id")
        val total = o.optJSONObject("gguf")?.optLong("total", 0L)?.takeIf { it > 0 }
        Triple(id, o.optLong("downloads", 0), total ?: paramsFromName(id))
    }
}

private fun listGguf(repo: String): List<HfFile> {
    val arr = JSONArray(httpGet("https://huggingface.co/api/models/$repo/tree/main?recursive=true"))
    val out = ArrayList<HfFile>()
    for (i in 0 until arr.length()) {
        val o = arr.getJSONObject(i)
        val path = o.optString("path")
        val lower = path.lowercase(Locale.ROOT)
        // Unsloth's engram tables end in .gguf_file so model scanners skip them.
        if (o.optString("type") != "file" || !(lower.endsWith(".gguf") || (lower.endsWith(".gguf_file") && fileType(path) == "engram"))) continue
        val lfs = o.optJSONObject("lfs")
        out += HfFile(path, lfs?.optLong("size", 0) ?: o.optLong("size", 0))
    }
    return out.sortedBy { it.path }
}

/** What a GGUF file is, from its name: "mmproj", "mtp", "engram", "lora" or "model". */
private fun fileType(path: String): String {
    val name = path.substringAfterLast('/').lowercase(Locale.ROOT)
    fun word(w: String) = Regex("(^|[^a-z0-9])$w([^a-z0-9]|$)").containsMatchIn(name)
    return when {
        name.contains("mmproj") -> "mmproj"
        word("engram") -> "engram"
        word("mtp") || word("nextn") -> "mtp"
        word("lora") -> "lora"
        else -> "model"
    }
}

private val FILE_TYPES = listOf("model" to "Model", "mmproj" to "Vision (mmproj)", "mtp" to "MTP", "engram" to "Engram", "lora" to "LoRA")

/** Whether a file name carries the format as its own token (Q4_K does not match Q4_K_M, Q4_0 not Q4_0_4_8). */
private fun matchesFormat(path: String, format: String): Boolean {
    val name = path.substringAfterLast('/').uppercase(Locale.ROOT)
    val f = format.uppercase(Locale.ROOT)
    var from = 0
    while (true) {
        val i = name.indexOf(f, from)
        if (i < 0) return false
        val before = if (i == 0) '.' else name[i - 1]
        val after = if (i + f.length >= name.length) '.' else name[i + f.length]
        val sep = { ch: Char -> !ch.isLetterOrDigit() || ch == '-' }
        // "_" after the token means a longer format (Q4_K + _M), except the UD/XL suffixes Unsloth adds.
        val afterOk = sep(after) && (after != '_' || name.startsWith("_XL", i + f.length))
        if (sep(before) && afterOk) return true
        from = i + 1
    }
}

private fun sizeText(bytes: Long): String =
    if (bytes <= 0) "?" else String.format(Locale.ROOT, "%.1f GB", bytes / 1_000_000_000.0)

/** A model: one file, or the parts of a split GGUF (name-00001-of-00003.gguf), with their total size. */
private data class HfModel(val name: String, val parts: List<HfFile>) {
    val bytes: Long get() = parts.sumOf { it.bytes }
}

private val PART_RE = Regex("""-(\d{5})-of-(\d{5})\.gguf$""", RegexOption.IGNORE_CASE)

private fun groupModels(files: List<HfFile>): List<HfModel> =
    files.groupBy { PART_RE.replace(it.path, ".gguf") }
        .map { (key, parts) -> HfModel(key.substringAfterLast('/'), parts.sortedBy { it.path }) }
        .sortedBy { it.name }

private const val PREFS = "hf_downloads"

/**
 * Downloads run through Android's DownloadManager (it survives the app being closed) into the Download
 * folder, and are moved into the models folder once finished: by the receiver below while the app runs,
 * otherwise at the next start (moveFinished from OnEdgeApplication). DownloadManager itself may not write
 * outside the standard folders.
 */
object HfDownloads {
    internal fun enqueue(context: Context, repo: String, file: HfFile, modelsDir: String) {
        val name = file.path.substringAfterLast('/')
        val url = "https://huggingface.co/$repo/resolve/main/" + file.path.split('/').joinToString("/") { Uri.encode(it) } + "?download=true"
        val req = DownloadManager.Request(Uri.parse(url))
            .setTitle(name)
            .setDescription("$repo → Models")
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
            .setAllowedOverMetered(true)
        val id = (context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager).enqueue(req)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(id.toString(), File(modelsDir, name).absolutePath).apply()
    }

    /** Move every finished download of ours into the models folder; forget failed ones. Returns how many moved. */
    fun moveFinished(context: Context): Int {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        var moved = 0
        for ((key, target) in prefs.all) {
            val id = key.toLongOrNull() ?: continue
            val dest = target as? String ?: continue
            dm.query(DownloadManager.Query().setFilterById(id))?.use { c ->
                if (!c.moveToFirst()) { prefs.edit().remove(key).apply(); return@use }
                val st = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                if (st == DownloadManager.STATUS_FAILED) { prefs.edit().remove(key).apply(); return@use }
                if (st != DownloadManager.STATUS_SUCCESSFUL) return@use
                val local = c.getString(c.getColumnIndexOrThrow(DownloadManager.COLUMN_LOCAL_URI))?.let { Uri.parse(it).path }
                val src = local?.let { File(it) }
                if (src == null || !src.exists()) { prefs.edit().remove(key).apply(); return@use }
                val out = File(dest).also { it.parentFile?.mkdirs() }
                val ok = src.renameTo(out) || runCatching { src.copyTo(out, overwrite = true); src.delete(); true }.getOrDefault(false)
                if (ok) {
                    moved++
                    prefs.edit().remove(key).apply()
                    // The finished entry pointed at the Download copy, which is gone now.
                    runCatching { dm.remove(id) }
                }
            }
        }
        return moved
    }

    /** One of our downloads as the DownloadManager reports it. */
    data class Item(val id: Long, val name: String, val done: Long, val total: Long, val status: Int)

    fun items(context: Context): List<Item> {
        val ids = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).all.keys.mapNotNull { it.toLongOrNull() }
        if (ids.isEmpty()) return emptyList()
        val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val out = ArrayList<Item>()
        dm.query(DownloadManager.Query().setFilterById(*ids.toLongArray()))?.use { c ->
            while (c.moveToNext()) {
                out += Item(
                    c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_ID)),
                    c.getString(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TITLE)) ?: "?",
                    c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)),
                    c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)),
                    c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                )
            }
        }
        return out.sortedBy { it.name }
    }

    fun cancel(context: Context, id: Long) {
        (context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager).remove(id)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(id.toString()).apply()
    }

    private var receiver: BroadcastReceiver? = null

    /** While the app runs, move each download as soon as it finishes. */
    fun register(context: Context, onMoved: () -> Unit = {}) {
        val app = context.applicationContext
        moveFinished(app)
        if (receiver != null) return
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                Thread { if (moveFinished(app) > 0) onMoved() }.start()
            }
        }
        val filter = IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE)
        if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(r, filter, Context.RECEIVER_EXPORTED)
        else app.registerReceiver(r, filter)
        receiver = r
    }
}

/**
 * Hugging Face search on the Models page: search GGUF repos by name, optionally only those that hold a
 * file of one format (Q4_0, Q4_K_M, ...), and download a file to the Download folder.
 */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun HuggingFaceCard(modelsDir: String, startOpen: Boolean = false, onMoved: () -> Unit = {}) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var open by remember { mutableStateOf(startOpen) }
    remember { HfAuth.load(context) }
    var tokenText by remember { mutableStateOf(HfAuth.token) }
    var tokenOpen by remember { mutableStateOf(false) }
    // The last search (text and parameters) comes back when the page opens again.
    val searchPrefs = remember { context.getSharedPreferences("hf_search", Context.MODE_PRIVATE) }
    var query by remember { mutableStateOf(searchPrefs.getString("query", "") ?: "") }
    var formats by remember { mutableStateOf<Set<String>>(searchPrefs.getStringSet("formats", emptySet())?.toSet() ?: emptySet()) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var repos by remember { mutableStateOf<List<HfRepo>>(emptyList()) }
    var expanded by remember { mutableStateOf<String?>(null) }
    var legend by remember { mutableStateOf(false) }
    var downloads by remember { mutableStateOf<List<HfDownloads.Item>>(emptyList()) }
    val prefs = remember { context.getSharedPreferences("hf_dl", Context.MODE_PRIVATE) }
    var conns by remember { mutableStateOf(prefs.getInt("connections", 5)) }
    HfDl.connections = conns
    val own by HfDl.items.collectAsState()
    val landed by HfDl.finished.collectAsState()
    LaunchedEffect(landed) { if (landed > 0) onMoved() }
    // Resume interrupted jobs now that the app is in the foreground (a foreground service cannot be
    // started from Application.onCreate on recent Android, so the resume there may have been refused).
    LaunchedEffect(Unit) { runCatching { HfDl.resume(context) } }
    // Progress of our downloads, every 2 s; finished ones are moved into the models folder here too, so
    // that works even where the completion broadcast does not arrive.
    LaunchedEffect(Unit) {
        while (true) {
            val (list, moved) = withContext(Dispatchers.IO) {
                val m = runCatching { HfDownloads.moveFinished(context) }.getOrDefault(0)
                runCatching { HfDownloads.items(context) }.getOrDefault(emptyList()) to m
            }
            downloads = list
            if (moved > 0) onMoved()
            delay(2000)
        }
    }
    // File types to show (none = all): models, vision projectors, MTP drafters, engram tables, LoRA adapters.
    var types by remember { mutableStateOf<Set<String>>(searchPrefs.getStringSet("types", emptySet())?.toSet() ?: emptySet()) }
    fun typeOk(path: String) = types.isEmpty() || fileType(path) in types
    // The model waiting for "Where to?": its repo and files.
    var askTarget by remember { mutableStateOf<Pair<String, HfModel>?>(null) }
    askTarget?.let { (repo, m) ->
        DownloadTargetDialog(modelsDir, searchPrefs.getString("lastFolder", "") ?: "", m.name, onDismiss = { askTarget = null }) { sub ->
            askTarget = null
            searchPrefs.edit().putString("lastFolder", sub).apply()
            val dir = if (sub.isBlank()) File(modelsDir) else File(modelsDir, sub)
            if (!dir.isDirectory && !dir.mkdirs()) {
                Toast.makeText(context, "Could not create folder ${dir.path}", Toast.LENGTH_LONG).show()
            } else {
                m.parts.forEach { f ->
                    val url = "https://huggingface.co/$repo/resolve/main/" + f.path.split('/').joinToString("/") { Uri.encode(it) }
                    HfDl.enqueue(context, url, File(dir, f.path.substringAfterLast('/')), f.bytes)
                }
                Toast.makeText(context, "Download started: ${m.name}" + (if (m.parts.size > 1) " (${m.parts.size} parts)" else "") +
                    " → " + (sub.ifBlank { "Models" }), Toast.LENGTH_SHORT).show()
            }
        }
    }
    var sortBy by remember { mutableStateOf(searchPrefs.getString("sort", "downloads") ?: "downloads") } // downloads | createdAt | size
    var minB by remember { mutableStateOf(searchPrefs.getInt("minB", 0)) }   // parameter range in billions, 0 = no lower bound
    var maxB by remember { mutableStateOf(searchPrefs.getInt("maxB", 0)) }   // 0 = no upper bound

    fun search() {
        if (query.isBlank() || busy) return
        searchPrefs.edit().putString("query", query).putStringSet("formats", formats).putStringSet("types", types).putString("sort", sortBy)
            .putInt("minB", minB).putInt("maxB", maxB).apply()
        busy = true
        status = "Searching..."
        repos = emptyList()
        expanded = null
        val fmt = formats
        val typeSet = types
        val sort = sortBy
        val lo = minB.toLong() * 1_000_000_000L
        val hi = if (maxB == 0) Long.MAX_VALUE else maxB.toLong() * 1_000_000_000L
        scope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    val found = searchRepos(query, if (sort == "createdAt") "createdAt" else "downloads")
                        .filter { (minB == 0 && maxB == 0) || (it.third != null && it.third!! in lo..hi) }
                    // Sorting by size needs every repo's file list, as a format filter does.
                    val list = if (fmt.isEmpty() && typeSet.isEmpty() && sort != "size") {
                        found.map { HfRepo(it.first, it.second, null, params = it.third) }
                    } else {
                        // Look into every repo's file list and keep the ones that hold the format.
                        found.map { (id, dl, pc) ->
                            async {
                                val files = runCatching { listGguf(id) }.getOrDefault(emptyList())
                                val kept = files
                                    .filter { f -> fmt.isEmpty() || fmt.any { matchesFormat(f.path, it) } }
                                    .filter { f -> typeSet.isEmpty() || fileType(f.path) in typeSet }
                                HfRepo(id, dl, kept, null, pc)
                            }
                        }.awaitAll().filter { !it.files.isNullOrEmpty() }
                    }
                    if (sort == "size") list.sortedBy { r -> groupModels(r.files.orEmpty()).minOfOrNull { it.bytes } ?: Long.MAX_VALUE } else list
                }
            }
            busy = false
            result.onSuccess {
                repos = it
                status = if (it.isEmpty()) "Nothing found" + (if (fmt.isEmpty()) "" else " with " + fmt.joinToString()) else "${it.size} repos"
            }.onFailure { status = "Search failed: ${it.message}" }
        }
    }
    // Shows the last search's results again on opening (they are not stored, so it is run once more).
    LaunchedEffect(Unit) { if (query.isNotBlank()) search() }

    fun openRepo(r: HfRepo) {
        if (expanded == r.id) { expanded = null; return }
        expanded = r.id
        if (r.files != null && r.files.any { it.date != null }) return
        scope.launch {
            val files = runCatching { withContext(Dispatchers.IO) { withDates(r.id, r.files ?: listGguf(r.id)) } }
            files.onSuccess { list -> repos = repos.map { if (it.id == r.id) it.copy(files = list) else it } }
                .onFailure { status = "Could not list ${r.id}: ${it.message}" }
        }
    }

    com.bigmoe.onedge.ui.theme.AppCard(base = MaterialTheme.colorScheme.surfaceContainerLow, outline = true, modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            // Not collapsible: the search is all this page has. The token sits next to the title.
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Hugging Face search", style = MaterialTheme.typography.titleMedium, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold, modifier = Modifier.weight(1f))
                com.bigmoe.onedge.ui.common.Tip("Access token for gated or private repositories") {
                    TextButton(onClick = { tokenOpen = !tokenOpen }) {
                        Text(if (HfAuth.token.isBlank()) "Token for gated models…" else "Token: set (gated models)")
                    }
                }
            }
            if (tokenOpen) TokenEditor(tokenText, { tokenText = it }, { HfAuth.save(context, tokenText); tokenOpen = false }, { tokenText = ""; HfAuth.save(context, "") })
            own.forEachIndexed { i, d ->
                val frac = if (d.total > 0) (d.done.toFloat() / d.total).coerceIn(0f, 1f) else 0f
                Column(Modifier.fillMaxWidth().then(stripe(i))) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(d.name, style = MaterialTheme.typography.bodySmall)
                            Text(
                                String.format(Locale.ROOT, "%.0f %% · %s of %s · %.1f MB/s · %s", frac * 100, sizeText(d.done), sizeText(d.total), d.bytesPerSec / 1e6, d.state),
                                style = MaterialTheme.typography.labelSmall
                            )
                        }
                        if (d.state == "paused")
                            com.bigmoe.onedge.ui.common.Tip("Continue this download") {
                                TextButton(onClick = { runCatching { HfDl.resumeJob(context, d.id) } }) { Text("Resume") }
                            }
                        else
                            com.bigmoe.onedge.ui.common.Tip("Pause this download; Resume goes on where it stopped") {
                                TextButton(onClick = { runCatching { HfDl.pause(context, d.id) } }) { Text("Pause") }
                            }
                        com.bigmoe.onedge.ui.common.Tip("Stop this download and delete what was loaded") {
                            TextButton(onClick = { HfDl.cancel(context, d.id) }) { Text("Cancel") }
                        }
                    }
                    LinearProgressIndicator(progress = { frac }, modifier = Modifier.fillMaxWidth())
                }
            }
            downloads.forEachIndexed { i, d ->
                val frac = if (d.total > 0) (d.done.toFloat() / d.total).coerceIn(0f, 1f) else 0f
                val state = when (d.status) {
                    DownloadManager.STATUS_PENDING -> "waiting"
                    DownloadManager.STATUS_PAUSED -> "paused (network?)"
                    DownloadManager.STATUS_FAILED -> "failed"
                    DownloadManager.STATUS_SUCCESSFUL -> "done, moving to Models"
                    else -> String.format(Locale.ROOT, "%.0f %%", frac * 100)
                }
                Column(Modifier.fillMaxWidth().then(stripe(own.size + i))) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(d.name, style = MaterialTheme.typography.bodySmall)
                            Text("${sizeText(d.done)} of ${sizeText(d.total)} · $state", style = MaterialTheme.typography.labelSmall)
                        }
                        if (d.status != DownloadManager.STATUS_SUCCESSFUL)
                            TextButton(onClick = { HfDownloads.cancel(context, d.id); downloads = downloads.filter { it.id != d.id } }) { Text("Cancel") }
                    }
                    LinearProgressIndicator(progress = { frac }, modifier = Modifier.fillMaxWidth())
                }
            }
            OutlinedTextField(
                value = query, onValueChange = { query = it }, singleLine = true,
                label = { Text("Model (e.g. Qwen3.6 35B)") },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { search() }),
                modifier = Modifier.fillMaxWidth()
            )
            // Groups side by side where they fit (tablet), wrapped onto further lines on a phone.
            val flowGap = Arrangement.spacedBy(12.dp)
            androidx.compose.foundation.layout.FlowRow(horizontalArrangement = flowGap, verticalArrangement = Arrangement.Center) {
                QuantPicker(formats) { formats = it }
                com.bigmoe.onedge.ui.common.Tip("How fast and how good the formats are, and which ones the NPU takes") {
                    TextButton(onClick = { legend = !legend }) { Text(if (legend) t("Hide format guide") else t("Format guide (speed and quality)")) }
                }
            }
            if (legend) {
                Text(t("Decode: the 4-bit formats and Q5_K cost the CPU about the same per weight. What decides is the RAM left for the expert cache, so a smaller file helps. Prefill: every NPU pass reads most of the experts from flash, so the file size decides here too, and only formats the NPU takes are fast. Speeds were measured with Qwen4-35B-A3B; \"error\" is how far the answers drift from the original model (KL divergence, measured by bartowski on Qwen4-35B-A3B, lower is better)."), style = MaterialTheme.typography.bodySmall)
                HF_LEGEND.forEach { (f, d) ->
                    Row(Modifier.fillMaxWidth()) {
                        Text(f, style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(end = 8.dp).weight(0.3f))
                        Text(t(d), style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(0.7f))
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.horizontalScroll(androidx.compose.foundation.rememberScrollState())) {
                Text(t("Type:"), style = MaterialTheme.typography.bodySmall)
                FILE_TYPES.forEach { (k, l) ->
                    com.bigmoe.onedge.ui.common.Tip("Show only files of the chosen types (none chosen = all)") {
                        FilterChip(selected = k in types, onClick = {
                            types = if (k in types) types - k else types + k
                            searchPrefs.edit().putStringSet("types", types).apply()
                        }, label = { Text(t(l)) })
                    }
                }
            }
            androidx.compose.foundation.layout.FlowRow(horizontalArrangement = flowGap) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Params", style = MaterialTheme.typography.bodySmall)
                    ParamPicker("from", minB, listOf(0, 1, 2, 4, 8, 12, 20, 24, 30, 35, 60, 80, 100, 120, 200)) { minB = it }
                    ParamPicker("to", maxB, listOf(4, 8, 12, 16, 24, 32, 40, 60, 80, 100, 130, 200, 250, 400, 0)) { maxB = it }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Connections per file:", style = MaterialTheme.typography.bodySmall)
                    listOf(1, 3, 5, 8, 12).forEach { n ->
                        FilterChip(selected = conns == n, onClick = { conns = n; prefs.edit().putInt("connections", n).apply() }, label = { Text("$n") })
                    }
                }
            }
            androidx.compose.foundation.layout.FlowRow(horizontalArrangement = flowGap) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    com.bigmoe.onedge.ui.common.Tip("Search Hugging Face for GGUF repositories") {
                        OutlinedButton(onClick = { search() }, enabled = !busy && query.isNotBlank()) { Text("Search") }
                    }
                    Text(status, style = MaterialTheme.typography.bodySmall)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Sort:", style = MaterialTheme.typography.bodySmall)
                    listOf("downloads" to "Downloads", "createdAt" to "Newest", "size" to "Size (smallest)").forEach { (k, l) ->
                        FilterChip(selected = sortBy == k, onClick = { sortBy = k }, label = { Text(l) })
                    }
                }
            }
            Text(
                "Several formats can be chosen; then only repos holding a file of one of them are listed (each repo's file list is read, so it takes a few seconds). Downloads go straight into $modelsDir with several connections per file and resume after a network drop or an app restart. Fewer connections if Hugging Face answers 429.",
                style = MaterialTheme.typography.bodySmall
            )
            repos.forEachIndexed { ri, r ->
                // Alternating light / dark rows, so a button on the far right is seen to belong to its row.
                Column(Modifier.fillMaxWidth().then(stripe(ri))) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).clickable { openRepo(r) }.padding(vertical = 4.dp)) {
                        Text(r.id, style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "${r.downloads} downloads" + (r.files?.let { " · ${groupModels(it).size} model(s)" } ?: "") +
                                (r.params?.let { String.format(Locale.ROOT, " · %.1fB params", it / 1e9) } ?: ""),
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    com.bigmoe.onedge.ui.common.Tip("Open the repository on huggingface.co") {
                        TextButton(onClick = {
                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://huggingface.co/${r.id}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        }) { Text("Open") }
                    }
                }
                if (expanded == r.id) {
                    if (modelsDir.isBlank()) Text("Choose a model folder on the Models page first: downloads go there.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    val files = r.files?.filter { typeOk(it.path) }
                    if (files == null) Text("Loading files...", style = MaterialTheme.typography.bodySmall)
                    else if (files.isEmpty()) Text("No GGUF files", style = MaterialTheme.typography.bodySmall)
                    else groupModels(files).forEachIndexed { fi, m ->
                        // The files of the open repository alternate too, a shade darker than the repository rows.
                        Row(
                            Modifier.fillMaxWidth().padding(start = 12.dp).then(stripe(fi, strong = true)),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(m.name, style = MaterialTheme.typography.bodySmall)
                                // Same name in two folders of a repo: the folder and the date tell them apart.
                                val folder = m.parts.first().path.substringBeforeLast('/', "")
                                val date = m.parts.mapNotNull { it.date }.maxOrNull()
                                Text(
                                    listOfNotNull(
                                        sizeText(m.bytes) + if (m.parts.size > 1) " in ${m.parts.size} parts" else "",
                                        date,
                                        folder.takeIf { it.isNotEmpty() }?.let { "📁 $it" }
                                    ).joinToString(" · "),
                                    style = MaterialTheme.typography.labelSmall
                                )
                            }
                            com.bigmoe.onedge.ui.common.Tip("Download into the model folder or one of its subfolders (asked next)") { TextButton(enabled = modelsDir.isNotBlank(), onClick = {
                                askTarget = r.id to m
                            }) { Text(if (m.parts.size > 1) "Download all parts" else "Download") } }
                        }
                    }
                }
                }
            }
        }
    }
}

/** The Hugging Face page (top-bar button): search, format guide and downloads in one scrolling column. */
@Composable
fun HuggingFaceScreen(modelsDir: String, onMoved: () -> Unit) {
    val context = LocalContext.current
    LaunchedEffect(Unit) { HfDownloads.register(context) { onMoved() } }
    androidx.compose.material3.Scaffold(
        topBar = {
            androidx.compose.material3.TopAppBar(
                title = { Text("HUGGING FACE", style = MaterialTheme.typography.headlineMedium, fontWeight = androidx.compose.ui.text.font.FontWeight.ExtraBold) },
                actions = { com.bigmoe.onedge.ui.navigation.MainNavButtons(com.bigmoe.onedge.ui.navigation.TopTab.HUB) }
            )
        }
    ) { padding ->
        androidx.compose.foundation.lazy.LazyColumn(Modifier.padding(padding)) {
            item { HuggingFaceCard(modelsDir, startOpen = true, onMoved = onMoved) }
        }
    }
}


/** The access token for gated / private repositories: explanation, field, Save and Remove. */
@Composable
private fun TokenEditor(text: String, onText: (String) -> Unit, onSave: () -> Unit, onRemove: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            "Gated or private repos (you accepted their terms on huggingface.co) need your Hugging Face access token: huggingface.co → Settings → Access Tokens, type Read. It is kept on this device and, with OneDrive sync on, in your own OneDrive (so your other devices get it); never in the settings export. An empty token never replaces a set one: Remove clears it here only, and with sync on the synced token comes back.",
            style = MaterialTheme.typography.bodySmall
        )
        OutlinedTextField(
            value = text, onValueChange = onText, singleLine = true,
            label = { Text("Hugging Face token (hf_…)") },
            visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth()
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            androidx.compose.material3.Button(onClick = onSave) { Text("Save") }
            OutlinedButton(onClick = onRemove) { Text("Remove") }
        }
    }
}

/** Quants as a drop-down with check boxes (several at once, none = any) and a field for a quant not in the list. */
@Composable
private fun QuantPicker(formats: Set<String>, onChange: (Set<String>) -> Unit) {
    var open by remember { mutableStateOf(false) }
    var custom by remember { mutableStateOf("") }
    // Several quants at once: "q4_k_p q5_k_p" (spaces, commas or semicolons between them) become two entries.
    fun addCustom() {
        val add = custom.split(Regex("[\\s,;]+")).map { it.trim() }.filter { it.isNotEmpty() }
        if (add.isNotEmpty()) { onChange(formats + add); custom = "" }
    }
    Box {
        com.bigmoe.onedge.ui.common.Tip("Only repositories with a file in one of these formats; none = any") {
            OutlinedButton(onClick = { open = true }, modifier = Modifier.widthIn(min = 280.dp, max = 560.dp)) {
                // Text on the left, the arrow on the right.
                Text(
                    "Quants: " + if (formats.isEmpty()) "any" else formats.sorted().joinToString(", "),
                    maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(end = 8.dp)
                )
                Text("▼")
            }
        }
        androidx.compose.material3.DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            Row(Modifier.padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = custom, onValueChange = { custom = it }, singleLine = true,
                    label = { Text("Other quants (e.g. Mix-33G Q4_K_P)") },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { addCustom() }),
                    // Wide enough for the hint on one line.
                    modifier = Modifier.width(340.dp)
                )
                com.bigmoe.onedge.ui.common.Tip("Add the typed quants; several separated by spaces") {
                    TextButton(onClick = { addCustom() }) { Text("Add") }
                }
            }
            androidx.compose.material3.DropdownMenuItem(
                text = { Text("any") },
                leadingIcon = { androidx.compose.material3.Checkbox(checked = formats.isEmpty(), onCheckedChange = null) },
                onClick = { onChange(emptySet()) }
            )
            (HF_FORMATS + formats.filter { f -> HF_FORMATS.none { it.equals(f, true) } }).forEach { f ->
                androidx.compose.material3.DropdownMenuItem(
                    text = { Text(f) },
                    leadingIcon = { androidx.compose.material3.Checkbox(checked = f in formats, onCheckedChange = null) },
                    onClick = { onChange(if (f in formats) formats - f else formats + f) }
                )
            }
        }
    }
}

/** A parameter bound (billions) as a drop-down; 0 = any. */
@Composable
private fun ParamPicker(label: String, value: Int, options: List<Int>, onChange: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    fun text(b: Int) = if (b == 0) "any" else "${b}B"
    Box {
        OutlinedButton(onClick = { open = true }) { Text("$label ${text(value)} ▼") }
        androidx.compose.material3.DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEach { b ->
                androidx.compose.material3.DropdownMenuItem(
                    text = { Text(text(b) + if (b == value) "  ✓" else "") },
                    onClick = { onChange(b); open = false }
                )
            }
        }
    }
}


/** Every second row a little lighter (rounded), so a row's text and its buttons on the far right read as one. */
@Composable
private fun stripe(index: Int, strong: Boolean = false): Modifier =
    if (index % 2 == 0) Modifier
        .background(
            MaterialTheme.colorScheme.onSurface.copy(alpha = if (strong) 0.09f else 0.06f),
            androidx.compose.foundation.shape.RoundedCornerShape(8.dp)
        )
        .padding(horizontal = 8.dp)
    else Modifier.padding(horizontal = 8.dp)

/**
 * "Where to?" before a download: the model folder's top level, one of its subfolders (two levels deep), or a new
 * one. [last] (the folder chosen last time) is preselected when it still exists.
 */
@Composable
private fun DownloadTargetDialog(modelsDir: String, last: String, name: String, onDismiss: () -> Unit, onPick: (String) -> Unit) {
    val root = File(modelsDir)
    val subs = remember(modelsDir) {
        runCatching {
            root.walkTopDown().maxDepth(2).onEnter { it == root || !it.name.startsWith(".") }
                .filter { it.isDirectory && it != root && !it.name.startsWith(".") }
                .map { it.relativeTo(root).path }.sortedBy { it.lowercase() }.toList()
        }.getOrDefault(emptyList())
    }
    var chosen by remember { mutableStateOf(if (last in subs) last else "") }
    var newName by remember { mutableStateOf("") }
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(t("Where to?")) },
        text = {
            Column(Modifier.verticalScroll(androidx.compose.foundation.rememberScrollState()), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(name, style = MaterialTheme.typography.bodySmall)
                (listOf("") + subs).forEach { sub ->
                    Row(Modifier.fillMaxWidth().clickable { chosen = sub; newName = "" }, verticalAlignment = Alignment.CenterVertically) {
                        androidx.compose.material3.RadioButton(selected = newName.isBlank() && chosen == sub, onClick = { chosen = sub; newName = "" })
                        Text(if (sub.isBlank()) t("Models (top level)") else sub)
                    }
                }
                OutlinedTextField(
                    value = newName, onValueChange = { newName = it.replace("/", "").replace("\\", "") },
                    label = { Text(t("New folder")) }, singleLine = true, modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onPick(newName.trim().ifBlank { chosen }) }) { Text(t("Download")) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(t("Cancel")) } }
    )
}
