package com.bigmoe.onedge.core

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Qwen4's engram: the per-layer n-gram embedding table `per_layer_token_embd.weight`, a tensor of its own that llama.cpp
 * can take from a second split part. Unsloth ships it as part 2 of 2 and as separate files at several precisions
 * (`.gguf_file` files in its engram folder), byte-identical to such a part apart from the split numbering.
 *
 * Here: where a model keeps its table ([inspect]); splitting a model with the table inside into `<name>-noEngram.gguf`
 * (part 1 of 2, split.* keys set) plus `<name>-engram-<TYPE>.gguf` (part 2 of 2) ([plan]/[split]); and checking or
 * stamping a table file as part 2 of 2 before it is attached ([prepare], what Unsloth's set_split.py does). The engine
 * then loads the model's part 1 together with the attached table by path (SessionConfig::extra_shards), so one table
 * file serves every quant of the same model.
 */
object Engram {
    const val TENSOR = "per_layer_token_embd.weight"
    private const val RESERVE = 256L shl 20

    // "engram" as a word of its own (Unsloth's "-engram-Q8_0.gguf_file", our "-engram-<TYPE>.gguf"); not the model
    // "-noEngram.gguf", which is a model and must stay in the model list.
    private val ENGRAM_WORD = Regex("(^|[-_.])engram([-_.]|$)", RegexOption.IGNORE_CASE)

    fun isEngramName(name: String): Boolean =
        (name.endsWith(".gguf", true) || name.endsWith(".gguf_file", true)) &&
            ENGRAM_WORD.containsMatchIn(name.substringBeforeLast('.'))

    /** Where the model keeps its table. */
    data class Info(
        /** The table's quant type, or null when the model has none of its own. */
        val type: String?,
        val bytes: Long,
        /** The table sits in a file with other tensors: it can be split off. */
        val inside: Boolean,
        /** Part 1 of 2 without the table next to it: loads only with an attached table. */
        val needsTable: Boolean
    )

    fun inspect(model: File): Info? = runCatching {
        val shards = MtpStrip.shardsOf(model.absoluteFile)
        val headers = shards.mapIndexed { i, f -> MtpStrip.readHeader(f, i) }
        val table = headers.flatMap { it.tensors }.firstOrNull { it.name == TENSOR }
        val splitCount = headers[0].ints["split.count"] ?: 1L
        Info(
            type = table?.let { typeName(it.type) },
            bytes = table?.span ?: 0L,
            inside = table != null && headers[table.shard].tensors.size > 1,
            needsTable = table == null && shards.size == 1 && splitCount >= 2
        )
    }.getOrNull()

    data class Plan(
        val shards: List<File>,
        val type: String,
        val tableBytes: Long,
        val trunk: File,
        val trunkBytes: Long,
        val table: File,
        val tableFileBytes: Long,
        val freeBytes: Long
    ) {
        val inputBytes: Long get() = shards.sumOf { it.length() }
        val enoughSpace: Boolean get() = freeBytes > trunkBytes + tableFileBytes + RESERVE
    }

    private class Layout(
        val headers: List<MtpStrip.Header>, val trunkKvs: List<ByteArray>, val tableKvs: List<ByteArray>,
        val kept: List<MtpStrip.Tensor>, val table: MtpStrip.Tensor, val align: Int, val version: Int
    )

    private fun layout(shards: List<File>): Layout {
        val headers = shards.mapIndexed { i, f -> MtpStrip.readHeader(f, i) }
        val h0 = headers[0]
        val all = headers.flatMap { it.tensors }
        val table = all.firstOrNull { it.name == TENSOR } ?: throw IOException("This model has no engram table ($TENSOR).")
        if (headers[table.shard].tensors.size == 1) throw IOException("The engram table is already a file of its own (${shards[table.shard].name}).")
        val kept = all.filter { it !== table }
        val total = kept.size + 1
        val split = setOf("split.no", "split.count", "split.tensors.count")
        val trunkKvs = h0.kvs.filter { it.first !in split }.map { it.second } +
            listOf(MtpStrip.kvU16("split.no", 0), MtpStrip.kvU16("split.count", 2), MtpStrip.kvI32("split.tensors.count", total))
        val arch = h0.strings["general.architecture"]
        val tableKvs = listOfNotNull(arch?.let { MtpStrip.kvString("general.architecture", it) }) +
            listOf(MtpStrip.kvU16("split.no", 1), MtpStrip.kvU16("split.count", 2), MtpStrip.kvI32("split.tensors.count", total))
        return Layout(headers, trunkKvs, tableKvs, kept, table, MtpStrip.alignment(h0), h0.version)
    }

    fun plan(model: File): Plan {
        val first = model.absoluteFile
        val shards = MtpStrip.shardsOf(first)
        shards.forEach { if (!it.isFile) throw IOException("Missing part: ${it.name}") }
        val l = layout(shards)
        val type = typeName(l.table.type)
        val base = MtpStrip.baseName(first)
        val dir = first.parentFile
        return Plan(
            shards, type, l.table.span,
            File(dir, "$base-noEngram.gguf"), MtpStrip.fileBytes(l.trunkKvs, l.kept, l.align),
            File(dir, "$base-engram-$type.gguf"), MtpStrip.fileBytes(l.tableKvs, listOf(l.table), l.align),
            dir?.usableSpace ?: 0L
        )
    }

    /** Writes both files (via .partial files, renamed at the end; the model stays). Null on success, else the error. */
    fun split(plan: Plan, progress: (Float) -> Unit, cancelled: () -> Boolean): String? {
        if (plan.trunk.exists()) return "${plan.trunk.name} already exists."
        if (plan.table.exists()) return "${plan.table.name} already exists."
        if (!plan.enoughSpace) return "Not enough free space: ${(plan.trunkBytes + plan.tableFileBytes) shr 20} MiB needed, ${plan.freeBytes shr 20} MiB free."
        val trunkPart = File(plan.trunk.path + ".partial")
        val tablePart = File(plan.table.path + ".partial")
        val all = (plan.trunkBytes + plan.tableFileBytes).coerceAtLeast(1L)
        return try {
            val l = layout(plan.shards)
            val a = MtpStrip.writeGguf(trunkPart, l.version, l.trunkKvs, l.kept, l.headers, plan.shards, l.align,
                { done, _ -> progress(done.toFloat() / all) }, cancelled)
            if (a != plan.trunkBytes) throw IOException("Size check failed: $a != ${plan.trunkBytes}")
            val b = MtpStrip.writeGguf(tablePart, l.version, l.tableKvs, listOf(l.table), l.headers, plan.shards, l.align,
                { done, _ -> progress((plan.trunkBytes + done).toFloat() / all) }, cancelled)
            if (b != plan.tableFileBytes) throw IOException("Size check failed: $b != ${plan.tableFileBytes}")
            if (!trunkPart.renameTo(plan.trunk)) throw IOException("Could not rename ${trunkPart.name}")
            if (!tablePart.renameTo(plan.table)) { plan.trunk.delete(); throw IOException("Could not rename ${tablePart.name}") }
            null
        } catch (e: InterruptedException) {
            trunkPart.delete(); tablePart.delete(); "Cancelled."
        } catch (e: Throwable) {
            trunkPart.delete(); tablePart.delete(); e.message ?: e.javaClass.simpleName
        }
    }

    /**
     * Checks that [file] holds only the table and is numbered part 2 of 2; stamps split.no/split.count in place when
     * not (Unsloth's set_split.py: only those two integers change). Returns null when ready, else the error.
     */
    fun prepare(file: File): String? = runCatching {
        val h = MtpStrip.readHeader(file, 0)
        if (h.tensors.none { it.name == TENSOR }) return "${file.name} holds no engram table ($TENSOR)."
        if (h.tensors.size != 1) return "${file.name} holds more than the engram table."
        val no = h.ints["split.no"]
        val count = h.ints["split.count"]
        if (no == null || count == null) return "${file.name} has no split numbering (split.no / split.count)."
        if (no != 1L || count != 2L) stamp(file)
        null
    }.getOrElse { it.message ?: it.javaClass.simpleName }

    private fun stamp(file: File) {
        RandomAccessFile(file, "rw").use { raf ->
            val head = ByteArray(minOf(raf.length(), 16L shl 20).toInt())
            raf.seek(0); raf.readFully(head)
            for ((key, v) in listOf("split.no" to 1, "split.count" to 2)) {
                val k = key.toByteArray()
                val pat = ByteBuffer.allocate(8 + k.size + 4).order(ByteOrder.LITTLE_ENDIAN).putLong(k.size.toLong()).put(k).putInt(2).array()
                val at = indexOf(head, pat)
                if (at < 0) throw IOException("${file.name}: $key is not a 16-bit value")
                raf.seek((at + pat.size).toLong())
                raf.write(byteArrayOf((v and 0xFF).toByte(), (v shr 8).toByte()))
            }
            raf.fd.sync()
        }
    }

    private fun indexOf(a: ByteArray, p: ByteArray): Int {
        outer@ for (i in 0..a.size - p.size) {
            for (j in p.indices) if (a[i + j] != p[j]) continue@outer
            return i
        }
        return -1
    }

    fun typeName(t: Int): String = when (t) {
        0 -> "F32"; 1 -> "F16"; 2 -> "Q4_0"; 3 -> "Q4_1"; 6 -> "Q5_0"; 7 -> "Q5_1"; 8 -> "Q8_0"; 9 -> "Q8_1"
        10 -> "Q2_K"; 11 -> "Q3_K"; 12 -> "Q4_K"; 13 -> "Q5_K"; 14 -> "Q6_K"; 15 -> "Q8_K"
        16 -> "IQ2_XXS"; 17 -> "IQ2_XS"; 18 -> "IQ3_XXS"; 19 -> "IQ1_S"; 20 -> "IQ4_NL"; 21 -> "IQ3_S"; 22 -> "IQ2_S"
        23 -> "IQ4_XS"; 29 -> "IQ1_M"; 30 -> "BF16"; 34 -> "TQ1_0"; 35 -> "TQ2_0"; 39 -> "MXFP4"
        else -> "TYPE$t"
    }
}
