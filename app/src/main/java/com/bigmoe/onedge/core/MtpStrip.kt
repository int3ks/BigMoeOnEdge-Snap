package com.bigmoe.onedge.core

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

/**
 * A model's own MTP (nextn) head and its removal.
 *
 * llama.cpp counts the head in `<arch>.block_count`; `<arch>.nextn_predict_layers` says how many of the last layers are
 * the head (`n_layer = block_count - nextn`). A file without the head's tensors but with that metadata unchanged is a
 * "trunk-only" GGUF, which llama.cpp loads as it is (`nextn_flags`: a missing `blk.<n_layer>.nextn.eh_proj` makes the
 * MTP tensors not required); a separate MTP drafter can still be attached to it.
 *
 * Removal therefore copies the file byte for byte, metadata unchanged, without the tensors of layers >= n_layer. A split
 * model becomes one file (its split.* keys dropped). Tensor sizes come from the offsets (each tensor's span up to the
 * next one), so no quant type needs to be known.
 */
object MtpStrip {

    /** The head as the files show it. [present] = its tensors are in the file(s); [layers] = the metadata's count. */
    data class Head(val layers: Int, val present: Boolean, val tensors: Int, val bytes: Long)

    data class Plan(
        val shards: List<File>,
        val arch: String,
        val blockCount: Int,
        val head: Head,
        val keptTensors: Int,
        val output: File,
        /** Size of the new file. */
        val outputBytes: Long,
        /** Free space where the new file goes. */
        val freeBytes: Long
    ) {
        val inputBytes: Long get() = shards.sumOf { it.length() }
        val enoughSpace: Boolean get() = freeBytes > outputBytes + RESERVE
    }

    private const val RESERVE = 256L shl 20
    private const val MAX_HEADER = 512L shl 20
    private val SHARD = Regex("-(\\d{5})-of-(\\d{5})\\.gguf$", RegexOption.IGNORE_CASE)
    private val SPLIT_KEYS = setOf("split.no", "split.count", "split.tensors.count")

    internal class Tensor(val name: String, val infoBytes: ByteArray, val type: Int, val offset: Long, var span: Long, val shard: Int) {
        val layer: Int = if (name.startsWith("blk.")) name.substring(4).substringBefore('.').toIntOrNull() ?: -1 else -1
    }

    internal class Header(
        val version: Int,
        val kvs: List<Pair<String, ByteArray>>, // key -> raw record (key + type + value)
        val tensors: List<Tensor>,
        val strings: Map<String, String>,
        val ints: Map<String, Long>,
        val dataStart: Long
    )

    /**
     * Metadata of the output: a merged split set drops its split.* keys; a single file keeps them (a model without its
     * engram table is part 1 of 2) with split.tensors.count lowered by the [removed] tensors.
     */
    private fun outKvs(h0: Header, shardCount: Int, removed: Int): List<Pair<String, ByteArray>> =
        if (shardCount > 1) h0.kvs.filter { it.first !in SPLIT_KEYS }
        else h0.kvs.map { kv ->
            if (kv.first == "split.tensors.count") kv.first to kvI32(kv.first, ((h0.ints[kv.first] ?: 0L) - removed).toInt()) else kv
        }

    /** The model's name without the split suffix and ".gguf". */
    internal fun baseName(first: File): String =
        SHARD.find(first.name)?.let { first.name.substring(0, it.range.first) } ?: first.name.removeSuffix(".gguf")

    /** All files of the model: the shards in order for a split model, else the file itself. */
    fun shardsOf(first: File): List<File> {
        val m = SHARD.find(first.name) ?: return listOf(first)
        val n = m.groupValues[2].toInt()
        val base = first.name.substring(0, m.range.first)
        return (1..n).map { File(first.parentFile, "%s-%05d-of-%05d.gguf".format(base, it, n)) }
    }

    /** The head of the model starting at [first], or null when the header cannot be read. Reads headers only. */
    fun head(first: File): Head? = runCatching { plan(first).head }.getOrNull()

    fun plan(file: File): Plan {
        val first = file.absoluteFile
        val shards = shardsOf(first)
        shards.forEach { if (!it.isFile) throw IOException("Missing part: ${it.name}") }
        val headers = shards.mapIndexed { i, f -> readHeader(f, i) }
        val h0 = headers[0]
        val arch = h0.strings["general.architecture"] ?: throw IOException("No general.architecture")
        val blockCount = (h0.ints["$arch.block_count"] ?: throw IOException("No $arch.block_count")).toInt()
        val nextn = (h0.ints["$arch.nextn_predict_layers"] ?: 0L).toInt()
        val nLayer = blockCount - nextn
        val tensors = headers.flatMap { it.tensors }
        val dropped = if (nextn > 0) tensors.filter { it.layer >= nLayer } else emptyList()
        val head = Head(nextn, dropped.isNotEmpty(), dropped.size, dropped.sumOf { it.span })
        val kept = tensors.filter { nextn <= 0 || it.layer < nLayer }
        val align = alignment(h0)
        val kvs = outKvs(h0, shards.size, tensors.size - kept.size)
        val outBytes = fileBytes(kvs.map { it.second }, kept, align)
        val baseName = baseName(first)
        val out = File(first.parentFile, "$baseName-noMTP.gguf")
        return Plan(shards, arch, blockCount, head, kept.size, out, outBytes, first.parentFile?.usableSpace ?: 0L)
    }

    /**
     * Writes [Plan.output] (via a .partial file, renamed at the end; the source stays). [progress] gets 0..1;
     * [cancelled] is asked between pieces. Returns null on success or the error.
     */
    fun strip(plan: Plan, progress: (Float) -> Unit, cancelled: () -> Boolean): String? {
        if (!plan.head.present) return "This model has no MTP head to remove."
        if (plan.output.exists()) return "${plan.output.name} already exists."
        if (!plan.enoughSpace) return "Not enough free space: ${plan.outputBytes shr 20} MiB needed, ${plan.freeBytes shr 20} MiB free."
        val headers = plan.shards.mapIndexed { i, f -> readHeader(f, i) }
        val h0 = headers[0]
        val nLayer = plan.blockCount - plan.head.layers
        val all = headers.flatMap { it.tensors }
        val kept = all.filter { it.layer < nLayer }
        val align = alignment(h0)
        val kvs = outKvs(h0, plan.shards.size, all.size - kept.size)
        val partial = File(plan.output.path + ".partial")
        try {
            val total = writeGguf(partial, h0.version, kvs.map { it.second }, kept, headers, plan.shards, align,
                { done, all -> progress(done.toFloat() / all) }, cancelled)
            if (total != plan.outputBytes) throw IOException("Size check failed: $total != ${plan.outputBytes}")
            if (!partial.renameTo(plan.output)) throw IOException("Could not rename ${partial.name}")
            return null
        } catch (e: InterruptedException) {
            partial.delete()
            return "Cancelled."
        } catch (e: Throwable) {
            partial.delete()
            return e.message ?: e.javaClass.simpleName
        }
    }

    /** Header size of a GGUF with these metadata records and tensors (padded to [align]). */
    internal fun headerBytes(kvs: List<ByteArray>, tensors: List<Tensor>, align: Int): Long =
        alignUp(4L + 4 + 8 + 8 + kvs.sumOf { it.size.toLong() } + tensors.sumOf { it.infoBytes.size.toLong() + 8 }, align)

    /** Size of a GGUF written by [writeGguf] with these records and tensors. */
    internal fun fileBytes(kvs: List<ByteArray>, tensors: List<Tensor>, align: Int): Long =
        headerBytes(kvs, tensors, align) + tensors.sumOf { alignUp(it.span, align) }

    /**
     * Writes a GGUF: [kvs] as raw records, [tensors] (from [headers]/[shards]) with new offsets in the given order,
     * each tensor's span copied byte for byte and padded to [align]. Returns the file size. Throws on error or
     * InterruptedException when [cancelled]; the caller deletes the file then.
     */
    internal fun writeGguf(
        file: File, version: Int, kvs: List<ByteArray>, tensors: List<Tensor>, headers: List<Header>, shards: List<File>,
        align: Int, progress: (Long, Long) -> Unit, cancelled: () -> Boolean
    ): Long {
        RandomAccessFile(file, "rw").use { raf ->
            raf.setLength(0)
            val out = raf.channel
            val hdr = java.io.ByteArrayOutputStream()
            fun le(v: Long, n: Int) { for (i in 0 until n) hdr.write(((v shr (8 * i)) and 0xFF).toInt()) }
            hdr.write(byteArrayOf('G'.code.toByte(), 'G'.code.toByte(), 'U'.code.toByte(), 'F'.code.toByte()))
            le(version.toLong(), 4)
            le(tensors.size.toLong(), 8)
            le(kvs.size.toLong(), 8)
            kvs.forEach { hdr.write(it) }
            var offset = 0L
            tensors.forEach { t ->
                hdr.write(t.infoBytes)
                le(offset, 8)
                offset += alignUp(t.span, align)
            }
            while (hdr.size() % align != 0) hdr.write(0)
            writeFully(out, ByteBuffer.wrap(hdr.toByteArray()))
            val total = offset.coerceAtLeast(1L)
            var done = 0L
            val zeros = ByteBuffer.allocate(align)
            val sources = shards.map { RandomAccessFile(it, "r") }
            try {
                tensors.forEach { t ->
                    if (cancelled()) throw InterruptedException()
                    val src = sources[t.shard].channel
                    var pos = headers[t.shard].dataStart + t.offset
                    var left = t.span
                    while (left > 0) {
                        if (cancelled()) throw InterruptedException()
                        val n = src.transferTo(pos, minOf(left, 64L shl 20), out)
                        if (n <= 0) throw IOException("Short read in ${shards[t.shard].name} at $pos")
                        pos += n; left -= n; done += n
                        progress(done, total)
                    }
                    val pad = (alignUp(t.span, align) - t.span).toInt()
                    if (pad > 0) { zeros.clear(); zeros.limit(pad); writeFully(out, zeros) }
                }
            } finally {
                sources.forEach { runCatching { it.close() } }
            }
            out.force(false)
        }
        return file.length()
    }

    /** A metadata record: [key] of GGUF value [type] with the little-endian [value] bytes. */
    internal fun kv(key: String, type: Int, value: ByteArray): ByteArray {
        val k = key.toByteArray(Charsets.UTF_8)
        val b = ByteBuffer.allocate(8 + k.size + 4 + value.size).order(ByteOrder.LITTLE_ENDIAN)
        b.putLong(k.size.toLong()); b.put(k); b.putInt(type); b.put(value)
        return b.array()
    }
    internal fun kvU16(key: String, v: Int) = kv(key, 2, ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(v.toShort()).array())
    internal fun kvI32(key: String, v: Int) = kv(key, 5, ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array())
    internal fun kvString(key: String, v: String): ByteArray {
        val s = v.toByteArray(Charsets.UTF_8)
        return kv(key, 8, ByteBuffer.allocate(8 + s.size).order(ByteOrder.LITTLE_ENDIAN).putLong(s.size.toLong()).put(s).array())
    }

    internal fun writeFully(ch: FileChannel, b: ByteBuffer) { while (b.hasRemaining()) ch.write(b) }

    internal fun alignUp(v: Long, a: Int): Long = (v + a - 1) / a * a

    internal fun alignment(h: Header): Int = (h.ints["general.alignment"] ?: 32L).toInt().takeIf { it > 0 } ?: 32

    internal fun readHeader(file: File, shard: Int): Header = RandomAccessFile(file, "r").use { raf ->
        val len = raf.length()
        val b = raf.channel.map(FileChannel.MapMode.READ_ONLY, 0, minOf(len, MAX_HEADER)).order(ByteOrder.LITTLE_ENDIAN)
        if (b.int != 0x46554747) throw IOException("${file.name} is not a GGUF file")
        val version = b.int
        if (version !in 2..3) throw IOException("${file.name}: GGUF version $version is not supported")
        val nTensors = b.long
        val nKv = b.long
        if (nTensors < 0 || nTensors > 2_000_000 || nKv < 0 || nKv > 200_000) throw IOException("${file.name}: implausible header")
        val kvs = ArrayList<Pair<String, ByteArray>>()
        val strings = HashMap<String, String>()
        val ints = HashMap<String, Long>()
        repeat(nKv.toInt()) {
            val start = b.position()
            val key = str(b)
            val type = b.int
            when (type) {
                8 -> strings[key] = str(b)
                0, 1, 7 -> ints[key] = (b.get().toLong() and 0xFF)
                2, 3 -> ints[key] = (b.short.toLong() and 0xFFFF)
                4 -> ints[key] = (b.int.toLong() and 0xFFFFFFFFL)
                5 -> ints[key] = b.int.toLong()
                10, 11 -> ints[key] = b.long
                else -> skip(b, type)
            }
            val raw = ByteArray(b.position() - start)
            b.duplicate().also { it.position(start) }.get(raw)
            kvs.add(key to raw)
        }
        val tensors = ArrayList<Tensor>()
        repeat(nTensors.toInt()) {
            val start = b.position()
            val name = str(b)
            val nd = b.int
            if (nd < 1 || nd > 4) throw IOException("${file.name}: bad tensor $name")
            repeat(nd) { b.long }
            val type = b.int
            val info = ByteArray(b.position() - start)
            b.duplicate().also { it.position(start) }.get(info)
            tensors.add(Tensor(name, info, type, b.long, 0L, shard))
        }
        val align = (ints["general.alignment"] ?: 32L).toInt().takeIf { it > 0 } ?: 32
        val dataStart = alignUp(b.position().toLong(), align)
        val dataLen = len - dataStart
        val sorted = tensors.sortedBy { it.offset }
        sorted.forEachIndexed { i, t ->
            val end = if (i + 1 < sorted.size) sorted[i + 1].offset else dataLen
            t.span = end - t.offset
            if (t.span < 0 || t.offset + t.span > dataLen) throw IOException("${file.name}: tensor ${t.name} out of range")
        }
        Header(version, kvs, tensors, strings, ints, dataStart)
    }

    private fun str(b: ByteBuffer): String {
        val n = b.long
        if (n < 0 || n > b.remaining()) throw IOException("bad string length")
        val a = ByteArray(n.toInt())
        b.get(a)
        return String(a, Charsets.UTF_8)
    }

    private fun skip(b: ByteBuffer, type: Int) {
        when (type) {
            0, 1, 7 -> b.position(b.position() + 1)
            2, 3 -> b.position(b.position() + 2)
            4, 5, 6 -> b.position(b.position() + 4)
            10, 11, 12 -> b.position(b.position() + 8)
            8 -> { val n = b.long; b.position(b.position() + n.toInt()) }
            9 -> {
                val et = b.int
                val n = b.long
                if (et == 8 || et == 9) repeat(n.toInt()) { skip(b, et) }
                else {
                    val size = when (et) { 0, 1, 7 -> 1; 2, 3 -> 2; 4, 5, 6 -> 4; 10, 11, 12 -> 8; else -> throw IOException("bad array type $et") }
                    b.position(b.position() + (n * size).toInt())
                }
            }
            else -> throw IOException("bad value type $type")
        }
    }
}
