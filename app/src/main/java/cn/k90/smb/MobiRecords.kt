package cn.k90.smb

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.charset.Charset

/** The primary text flow, still in bytes since KF8 section positions are byte offsets. */
internal data class MobiText(
    val bytes: ByteArray, val charset: Charset, val version: Int,
    val title: String, val author: String, val firstImage: Int,
    val fragmentIndex: Int, val skeletonIndex: Int, val tocIndex: Int,
    val flowImages: Map<Int, Int> = emptyMap()
)

internal fun mobiCheck(ok: Boolean) {
    if (!ok) throw LocalFailure(msg(R.string.mobi_invalid))
}

internal fun mobiLimit(ok: Boolean) {
    if (!ok) throw LocalFailure(msg(R.string.document_too_large))
}

internal fun ByteArray.mobiShort(at: Int): Int {
    mobiCheck(at in 0..size - 2)
    return ((this[at].toInt() and 255) shl 8) or (this[at + 1].toInt() and 255)
}

internal fun ByteArray.mobiInt(at: Int) = (mobiShort(at) shl 16) or mobiShort(at + 2)

internal fun ByteArray.mobiMagic(at: Int, signature: String) = at in 0..size - signature.length &&
    signature.indices.all { this[at + it].toInt() == signature[it].code }

/** The record table and all offsets are big-endian. Only requested records enter memory. */
internal class MobiRecords(file: File) : Closeable {
    private val input = RandomAccessFile(file, "r")
    private val offsets: LongArray

    init {
        try {
            val head = ByteArray(78).also(input::readFully)
            mobiCheck(head.mobiMagic(60, "BOOKMOBI") && head.mobiInt(72) == 0)
            val count = head.mobiShort(76)
            val length = input.length()
            mobiCheck(count >= 2 && length >= 78 + count * 8)
            val table = ByteArray(count * 8).also(input::readFully)
            offsets = LongArray(count + 1)
            var previous = 78L + table.size
            for (i in 0 until count) {
                val pos = table.mobiInt(i * 8).toLong() and 0xffffffffL
                mobiCheck(pos in previous..length)
                offsets[i] = pos
                previous = pos
            }
            offsets[count] = length
        } catch (e: Throwable) {
            input.close()
            if (e is IOException && e !is LocalFailure) throw LocalFailure(msg(R.string.mobi_invalid), e)
            throw e
        }
    }

    @Synchronized
    fun record(index: Int, limit: Int): ByteArray {
        mobiCheck(index in 0 until offsets.lastIndex)
        val count = offsets[index + 1] - offsets[index]
        mobiLimit(count <= minOf(16 * MIB, limit))
        try {
            input.seek(offsets[index])
            return ByteArray(count.toInt()).also(input::readFully)
        } catch (e: IOException) {
            throw LocalFailure(msg(R.string.mobi_invalid), e)
        }
    }

    @Synchronized
    override fun close() = input.close()

    /** All indices in a joint book are relative to that edition's header, except shared resources. */
    private inner class Header(val base: Int) {
        private val data = record(base, MIB)
        private val end: Int
        val version: Int
        val charset: Charset
        val compression: Int
        val length: Int
        val textCount: Int
        val flags: Int
        var boundary = -1
        var title = ""
        var author = ""

        init {
            mobiCheck(data.mobiMagic(16, "MOBI"))
            val headerSize = data.mobiInt(20)
            mobiCheck(headerSize in 24..data.size - 16)
            end = 16 + headerSize
            // Protected editions are never decoded, including either half of a joint book.
            if (data.mobiShort(12) != 0 || field(168) > 0 || field(172) > 0 || field(176) > 0)
                throw LocalFailure(msg(R.string.ebook_encrypted))
            version = data.mobiInt(36)
            if (version !in 1..8) throw LocalFailure(msg(R.string.mobi_unsupported))
            charset = when (data.mobiInt(28)) {
                65001 -> Charsets.UTF_8
                1252 -> Charset.forName("windows-1252")
                else -> throw LocalFailure(msg(R.string.mobi_unsupported))
            }
            compression = data.mobiShort(0)
            length = data.mobiInt(4)
            textCount = data.mobiShort(8)
            mobiCheck(textCount in 1 until offsets.lastIndex - base && length != 0)
            flags = if (end >= 244 && version >= 5) data.mobiShort(242) else 0
            if (end >= 92) title = metadata(data.mobiInt(84), data.mobiInt(88))
            if (field(128) and 0x40 != 0) readExth()
        }

        fun field(at: Int): Int = if (at <= end - 4) data.mobiInt(at) else 0
        fun index(at: Int): Int {
            val relative = field(at)
            return if (relative in textCount + 1 until offsets.lastIndex - base) base + relative else -1
        }

        private fun metadata(at: Int, count: Int): String {
            if (at < 0 || count !in 1..data.size - at) return ""
            val value = String(data, at, minOf(count, 1024), charset).take(160)
                .filterNot { it.isISOControl() }.trim()
            return if (value.lastOrNull()?.isHighSurrogate() == true) value.dropLast(1) else value
        }

        private fun readExth() {
            mobiCheck(data.mobiMagic(end, "EXTH"))
            val size = data.mobiInt(end + 4)
            val entries = data.mobiInt(end + 8)
            mobiCheck(size in 12..data.size - end && entries in 0..(size - 12) / 8)
            mobiLimit(entries <= 4096)
            var at = end + 12
            repeat(entries) {
                val count = data.mobiInt(at + 4)
                mobiCheck(count in 8..end + size - at)
                when (data.mobiInt(at)) {
                    100 -> if (author.isEmpty()) author = metadata(at + 8, count - 8)
                    121 -> if (count == 12) boundary = data.mobiInt(at + 8)
                    503 -> title = metadata(at + 8, count - 8).ifBlank { title }
                }
                at += count
            }
        }

        /** Exclude KF8 stylesheets and other auxiliary flows before handing bytes to the reader. */
        fun endpoints(): IntArray {
            val flows = field(196)
            if (version < 8 || flows <= 1) return intArrayOf(length)
            mobiLimit(flows <= 16384)
            val table = record(index(192), MIB)
            mobiCheck(table.mobiMagic(0, "FDST") && table.mobiInt(4) == 12 && table.mobiInt(8) == flows)
            mobiCheck(flows <= (table.size - 12) / 8)
            var previous = 0
            val ends = IntArray(flows)
            for (i in ends.indices) {
                val at = 12 + i * 8
                mobiCheck(table.mobiInt(at) == previous)
                val stop = table.mobiInt(at + 4)
                mobiCheck(stop >= previous)
                ends[i] = stop
                previous = stop
            }
            // Some KF8 writers count only the primary markup in the PalmDOC header.
            // FDST covers every flow, including the styles and images following it.
            mobiCheck(ends.first() > 0 && (length == ends.first() || length == ends.last()))
            return ends
        }
    }

    /** Ordered FDST endpoints allow decoding the text once, retaining no CSS or SVG payload. */
    private inner class Flows(private val ends: IntArray, private val firstImage: Int) {
        val primary = ByteArray(ends.first())
        val images = mutableMapOf<Int, Int>()
        private val buffer = ByteArray(16 * KIB)
        private var flow = 0
        private var scanned = 0
        var written = 0
            private set

        fun append(data: ByteArray, size: Int) {
            var pos = 0
            while (pos < size) {
                val start = if (flow == 0) 0 else ends[flow - 1]
                val length = ends[flow] - start
                val count = minOf(size - pos, ends[flow] - written)
                if (flow == 0) data.copyInto(primary, written, pos, pos + count)
                else if (firstImage >= 0 && length in 1..buffer.size && images.size < 512 && scanned < 2 * MIB) {
                    data.copyInto(buffer, written - start, pos, pos + count)
                    if (written + count == ends[flow]) {
                        scanned += length
                        image(String(buffer, 0, length, Charsets.UTF_8))?.let { images[flow] = it }
                    }
                }
                written += count
                pos += count
                if (written == ends[flow]) flow++
            }
        }

        // Common Calibre covers are short SVG wrappers around one embedded bitmap.
        // Extract the record reference only. Never hand these bytes to an SVG or XML renderer.
        private fun image(raw: String): Int? {
            val root = raw.indexOf("<svg", ignoreCase = true)
            if (root !in 0..512) return null
            val start = raw.indexOf("<image", root + 4, ignoreCase = true)
            if (start < 0) return null
            val end = raw.indexOf('>', start)
            if (end < 0) return null
            val ref = imageHref.find(raw.substring(start, end)) ?: return null
            val number = ref.groupValues[1].toIntOrNull(32) ?: return null
            return if (number in 1..offsets.lastIndex - firstImage) firstImage + number - 1 else null
        }
    }

    private companion object {
        val imageHref = Regex("""[\s:]href\s*=\s*['"]kindle:embed:([0-9a-v]{1,6})[?'"]""", RegexOption.IGNORE_CASE)
    }

    fun read(valid: () -> Boolean): MobiText {
        if (!valid()) throw Stopped()
        val first = Header(0)
        val next = first.boundary
        val h = if (first.version < 8 && next != -1 && next != 0) {
            mobiCheck(next in first.textCount + 2 until offsets.lastIndex)
            mobiCheck(record(next - 1, 32).mobiMagic(0, "BOUNDARY"))
            Header(next).also { mobiCheck(it.version == 8) }
        } else first
        val ends = h.endpoints()
        val total = ends.last()
        mobiLimit(total in 1..16 * MIB)
        mobiCheck(total.toLong() <= h.textCount * 64L * KIB)
        val huff = when (h.compression) {
            1, 2 -> null
            17480 -> MobiHuff(this, h.index(112), h.field(116), valid)
            else -> throw LocalFailure(msg(R.string.mobi_unsupported))
        }
        val firstImage = first.index(108).takeIf { it >= 0 } ?: h.index(108)
        val flows = Flows(ends, firstImage)
        val block = ByteArray(64 * KIB)
        var budget = 32 * MIB
        for (i in 1..h.textCount) {
            if (!valid()) throw Stopped()
            val data = record(h.base + i, minOf(budget, 128 * KIB))
            budget -= data.size
            // Some writers count a separate zero-filled record that aligns the stored
            // text region to four bytes. It has no overlap marker or compressed payload.
            if (flows.written == total) {
                val stored = offsets[h.base + i + 1] - offsets[h.base + 1]
                mobiCheck(i == h.textCount && data.size in 1..3 && stored % 4L == 0L &&
                    data.all { it == 0.toByte() })
                break
            }
            val end = mobiPayloadEnd(data, h.flags)
            val size = when {
                huff != null -> huff.decode(data, end, block)
                h.compression == 2 -> mobiPalm(data, end, block)
                else -> end
            }
            mobiCheck(size in 1..minOf(block.size, total - flows.written))
            flows.append(if (h.compression == 1) data else block, size)
        }
        mobiCheck(flows.written == total)
        if (!valid()) throw Stopped()
        return MobiText(flows.primary, h.charset, h.version, h.title.ifEmpty { first.title },
            h.author.ifEmpty { first.author }, firstImage,
            if (h.version == 8) h.index(248) else -1, if (h.version == 8) h.index(252) else -1,
            h.index(244), flows.images)
    }
}