package cn.duoshelf

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Palm INDX and TAGX tables. Every offset below addresses bytes, including in UTF-8 books. */
internal class MobiIndex(private val records: MobiRecords, private val valid: () -> Boolean) {
    private data class Tag(val id: Int, val arity: Int, val mask: Int, val control: Int)
    private data class Fragment(val insert: Int, val file: Int, val offset: Int, val length: Int)
    private var budget = 8 * MIB
    private fun read(id: Int): ByteBuffer {
        if (!valid()) throw Stopped()
        val data = records.record(id, minOf(budget, 256 * KIB))
        budget -= data.size
        return ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN)
    }

    private fun ByteBuffer.byte() = get().toInt() and 255
    private fun ByteBuffer.uint(): Int {
        var number = 0L
        repeat(5) {
            val b = byte()
            number = (number shl 7) or (b and 127).toLong()
            if (b >= 128) {
                require(number <= Int.MAX_VALUE)
                return number.toInt()
            }
        }
        throw LocalFailure(msg(R.string.mobi_invalid))
    }

    private fun ByteBuffer.magic(at: Int, expected: String) {
        require(at in 0..limit() - 4 && expected.indices.all { get(at + it).toInt() == expected[it].code })
    }

    private fun ByteBuffer.tags(): Pair<Int, List<Tag>> {
        val offset = getInt(4)
        magic(offset, "TAGX")
        val length = getInt(offset + 4)
        val count = getInt(offset + 8)
        require(length in 16..524 && length % 4 == 0 && count in 1..16)
        position(offset + 12)
        val tags = mutableListOf<Tag>()
        var control = 0
        while (position() < offset + length) {
            val id = byte()
            val n = byte()
            val mask = byte()
            val shift = byte()
            if (shift == 1) control++ else {
                require(control < count && n in 1..8 && mask != 0)
                tags.add(Tag(id, n, mask, control))
            }
        }
        return count to tags
    }

    // Some masks encode a byte length before the value area. SKEL may repeat a pair.
    private fun ByteBuffer.fields(controls: Int, tags: List<Tag>): Map<Int, List<Int>> {
        val bits = position()
        position(bits + controls)
        val counts = IntArray(tags.size)
        tags.forEachIndexed { index, tag ->
            val mask = tag.mask
            val v = get(bits + tag.control).toInt() and mask
            counts[index] = if (v == mask && mask.countOneBits() > 1) -uint()
                else (v ushr mask.countTrailingZeroBits()) * tag.arity
        }
        val fields = mutableMapOf<Int, List<Int>>()
        tags.forEachIndexed { index, tag ->
            val n = counts[index]
            if (n == 0) return@forEachIndexed
            require(n in -4096..256)
            val values = ArrayList<Int>(2)
            if (n < 0) {
                val end = position() - n
                while (position() < end) {
                    val value = uint()
                    if (values.size < 2) values.add(value)
                }
                require(position() == end)
            } else repeat(n) {
                val value = uint()
                if (values.size < 2) values.add(value)
            }
            fields.putIfAbsent(tag.id, values)
        }
        return fields
    }

    private fun rows(index: Int, maximum: Int, withNames: Boolean = false,
                     take: (String, Map<Int, List<Int>>) -> Unit): List<ByteBuffer> {
        val meta = read(index)
        meta.magic(0, "INDX")
        val pages = meta.getInt(24)
        val strings = meta.getInt(52)
        require(pages in 1..256 && strings in 0..64)
        val (controls, tags) = meta.tags()
        var total = 0
        for (page in 1..pages) {
            val data = read(index + page)
            data.magic(0, "INDX")
            val table = data.getInt(20)
            data.magic(table, "IDXT")
            val count = data.getInt(24)
            require(count in 0..maximum - total && table + 4 + count * 2 <= data.limit())
            total += count
            fun start(i: Int) = if (i == count) table else data.getShort(table + 4 + i * 2).toInt() and 65535
            for (i in 0 until count) {
                if (i % 128 == 0 && !valid()) throw Stopped()
                val a = start(i)
                val b = start(i + 1)
                require(a >= 28 && a < b && b <= table)
                val row = data.duplicate()
                row.position(a)
                row.limit(b)
                val length = row.byte()
                require(length <= row.remaining())
                val key = String(data.array(), a + 1, length, Charsets.US_ASCII)
                row.position(a + 1 + length)
                take(key, row.fields(controls, tags))
            }
        }
        return if (withNames) List(strings) { read(index + 1 + pages + it) } else emptyList()
    }

    // On recovery the suffix is positioned from FDST, independently of SKEL/FRAG.
    // Only trust layouts whose downstream spans still land on complete markup.
    private fun checkMarkup(data: ByteArray, start: Int, end: Int) {
        fun space(i: Int) = when (data[i].toInt()) {
            9, 10, 13, 32 -> true
            else -> false
        }
        var a = start
        var b = end
        while (a < b && space(a)) a++
        while (b > a && space(b - 1)) b--
        mobiCheck(b - a >= 3 && data[a].toInt() == '<'.code && data[b - 1].toInt() == '>'.code)
    }

    /** Rebuild each KF8 file in one forward pass. Overlapping ranges cannot multiply output. */
    fun assemble(book: MobiText): Map<Int, String> {
        val fragments = ArrayList<Fragment>()
        val bytes = book.bytes
        val missing = book.missing
        var moved: IntRange? = null
        if (book.version >= 8 && book.fragmentIndex >= 0) {
            require(book.skeletonIndex >= 0)
            rows(book.fragmentIndex, 32_768) { key, tags ->
                val span = tags.getValue(6)
                fragments.add(Fragment(key.toInt(), tags.getValue(3).first(), span[0], span[1]))
            }
            var part = 0
            var previousEnd = 0
            var file = 0
            rows(book.skeletonIndex, 4096) { _, tags ->
                val count = tags.getValue(1).first()
                val (first, length) = tags.getValue(6)
                require(first >= previousEnd && length in 1..bytes.size - first && count <= fragments.size - part)
                if (missing != null) mobiCheck(first == previousEnd)
                val after = first + length
                if (missing != null && after > missing.last) checkMarkup(bytes, first, after)
                var used = 0
                for (n in part until part + count) {
                    val frag = fragments[n]
                    require(frag.file == file && frag.offset == used && frag.length <= bytes.size - after - used)
                    used += frag.length
                }
                val rebuilt = ByteArray(length + used)
                var cursor = first
                var out = 0
                repeat(count) {
                    if (!valid()) throw Stopped()
                    val frag = fragments[part++]
                    require(frag.insert in first + out..first + out + (after - cursor))
                    val gap = frag.insert - first - out
                    bytes.copyInto(rebuilt, out, cursor, cursor + gap)
                    cursor += gap
                    out += gap
                    val start = after + frag.offset
                    if (missing != null && start + frag.length > missing.last) {
                        checkMarkup(bytes, start, start + frag.length)
                    }
                    bytes.copyInto(rebuilt, out, start, start + frag.length)
                    // A hole must be wholly inside one fragment. Never guess across a
                    // skeleton, a second insertion point or a document boundary.
                    if (missing != null && missing.first >= start && missing.last < start + frag.length) {
                        val shift = first + out - start
                        moved = missing.first + shift..missing.last + shift
                    }
                    out += frag.length
                }
                bytes.copyInto(rebuilt, out, cursor, after)
                rebuilt.copyInto(bytes, first)
                previousEnd = first + rebuilt.size
                file++
            }
            require(part == fragments.size)
            if (missing != null) mobiCheck(previousEnd == bytes.size)
        }
        if (missing != null) {
            mobiCheck(moved != null)
            book.missing = moved
        }

        // A missing or unreadable optional NCX must not prevent reading intact HTML.
        if (book.tocIndex < 0) return emptyMap()
        return try {
            val labels = mutableListOf<Pair<Int, Int>>()
            val names = rows(book.tocIndex, 4096, withNames = true) { _, tags ->
                val fid = tags[6]
                val frag = fid?.firstOrNull()?.let { fragments.getOrNull(it) }
                val delta = fid?.getOrNull(1)
                val pos = if (frag != null && delta != null && delta in 0..frag.length) frag.insert + delta
                    else tags[1]?.firstOrNull()
                val label = tags[3]?.firstOrNull()
                if (pos != null && pos in bytes.indices && label != null) labels.add(pos to label)
            }
            val toc = sortedMapOf<Int, String>()
            for ((pos, id) in labels) {
                val pool = names.getOrNull(id ushr 16) ?: continue
                pool.position(id and 0xffff)
                val size = pool.uint()
                if (size !in 1..minOf(4096, pool.remaining())) continue
                val label = String(pool.array(), pool.position(), size, book.charset).trim().take(120)
                if (label.isNotBlank()) toc.putIfAbsent(pos, label)
            }
            toc
        } catch (e: Stopped) { throw e }
        catch (_: Exception) { emptyMap() }
    }
}
