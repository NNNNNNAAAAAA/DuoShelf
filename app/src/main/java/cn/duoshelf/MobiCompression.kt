package cn.duoshelf

/** Trailing indexes are stored backwards. The final overlap bytes reappear in the next record. */
internal fun mobiPayloadEnd(data: ByteArray, flags: Int): Int {
    var end = data.size
    repeat(Integer.bitCount(flags ushr 1)) {
        var count = 0
        var n = 0
        do {
            mobiCheck(n < end && n < 4)
            val byte = data[end - 1 - n].toInt()
            count = count or ((byte and 127) shl (n * 7))
            n++
        } while (byte >= 0)
        mobiCheck(count in n..end)
        end -= count
    }
    if (flags and 1 != 0) {
        mobiCheck(end > 0)
        end -= (data[end - 1].toInt() and 3) + 1
    }
    mobiCheck(end >= 0)
    return end
}

/** PalmDOC back references may overlap, but must never refer to a preceding record. */
internal fun mobiPalm(data: ByteArray, end: Int, out: ByteArray): Int {
    var pos = 0
    var used = 0
    while (pos < end) {
        val token = data[pos++].toInt() and 255
        mobiCheck(used < out.size)
        when {
            token in 1..8 -> {
                mobiCheck(pos + token <= end && used + token <= out.size)
                data.copyInto(out, used, pos, pos + token)
                used += token
                pos += token
            }
            token < 128 -> out[used++] = token.toByte()
            token < 192 -> {
                mobiCheck(pos < end)
                val code = ((token and 63) shl 8) or (data[pos++].toInt() and 255)
                val distance = code ushr 3
                val count = (code and 7) + 3
                mobiCheck(distance in 1..used && used + count <= out.size)
                repeat(count) {
                    out[used] = out[used - distance]
                    used++
                }
            }
            else -> {
                mobiCheck(used + 2 <= out.size)
                out[used++] = 32
                out[used++] = (token xor 128).toByte()
            }
        }
    }
    return used
}

/** A HUFF code points to a literal or to another compressed CDIC phrase. Resolve each phrase once. */
internal class MobiHuff(records: MobiRecords, offset: Int, count: Int, private val valid: () -> Boolean) {
    private val fast = IntArray(256)
    private val low = LongArray(33)
    private val high = LongArray(33)
    private val phrases = ArrayList<ByteArray>()
    private val state: ByteArray
    private val scratch = arrayOfNulls<ByteArray>(16)
    private var budget = 4 * MIB
    private var steps = 0

    init {
        mobiCheck(offset >= 0 && count >= 2)
        mobiLimit(count <= 257)
        val table = records.record(offset, 64 * KIB)
        mobiCheck(table.mobiMagic(0, "HUFF") && table.mobiInt(4) == 24)
        val lookup = table.mobiInt(8)
        val ranges = table.mobiInt(12)
        mobiCheck(lookup in 24..table.size - 1024 && ranges in 24..table.size - 256)
        for (i in fast.indices) fast[i] = table.mobiInt(lookup + i * 4)
        for (n in 1..32) {
            val at = ranges + 8 * (n - 1)
            low[n] = table.mobiInt(at).toLong() and 0xffffffffL
            high[n] = table.mobiInt(at + 4).toLong() and 0xffffffffL
        }
        var total = 0
        var inputBudget = 4 * MIB
        val coded = ByteArray(65536)
        for (i in 1 until count) {
            if (!valid()) throw Stopped()
            val block = records.record(offset + i, minOf(128 * KIB, inputBudget))
            inputBudget -= block.size
            mobiCheck(block.mobiMagic(0, "CDIC") && block.mobiInt(4) == 16)
            if (i == 1) total = block.mobiInt(8)
            mobiLimit(total in 1..coded.size)
            val bits = block.mobiInt(12)
            mobiCheck(bits in 0..16 && block.mobiInt(8) == total && phrases.size < total)
            val entries = minOf(1 shl bits, total - phrases.size)
            mobiCheck(entries <= (block.size - 16) / 2)
            for (j in 0 until entries) {
                val start = 16 + block.mobiShort(16 + j * 2)
                mobiCheck(start >= 16 + entries * 2)
                val flags = block.mobiShort(start)
                val size = flags and 0x7fff
                mobiCheck(size in 1..block.size - start - 2)
                budget -= size
                mobiLimit(budget >= 0)
                if (flags and 0x8000 == 0) coded[phrases.size] = 1
                phrases.add(block.copyOfRange(start + 2, start + 2 + size))
            }
        }
        mobiCheck(phrases.size == total)
        state = coded
    }

    private fun phrase(index: Int, depth: Int): ByteArray {
        val data = phrases[index]
        if (state[index].toInt() == 0) return data
        mobiCheck(state[index].toInt() == 1)
        mobiLimit(depth < scratch.size)
        state[index] = 2 // A repeated visit before completion is a cyclic dictionary.
        val out = scratch[depth] ?: ByteArray(64 * KIB).also { scratch[depth] = it }
        val count = decode(data, data.size, out, depth + 1)
        mobiCheck(count > 0)
        budget -= count
        mobiLimit(budget >= 0)
        state[index] = 0
        return out.copyOf(count).also { phrases[index] = it }
    }

    fun decode(data: ByteArray, end: Int, out: ByteArray, depth: Int = 0): Int {
        var pos = 0
        var bits = 0
        var window = 0L
        var used = 0
        while (pos < end || bits > 0) {
            if (steps++ and 4095 == 0 && !valid()) throw Stopped()
            while (bits < 32 && pos < end) {
                window = (window shl 8) or (data[pos++].toLong() and 255)
                bits += 8
            }
            val code = (if (bits < 32) window shl (32 - bits) else window ushr (bits - 32)) and 0xffffffffL
            val prefix = fast[(code ushr 24).toInt()]
            var width = prefix and 31
            mobiCheck(width > 0)
            val max = if (prefix and 128 != 0) (prefix ushr 8).toLong() else {
                while (width < 32 && code ushr (32 - width) < low[width]) width++
                high[width]
            }
            if (width > bits) break // Last byte may have fewer bits than a complete code.
            val index = max - (code ushr (32 - width))
            mobiCheck(index >= 0 && index < phrases.size)
            bits -= width
            val value = phrase(index.toInt(), depth)
            mobiCheck(value.size <= out.size - used)
            value.copyInto(out, used)
            used += value.size
        }
        return used
    }
}

/** Keep only complete paragraphs on the clean sides of a single damaged boundary.
 * The first record has no trustworthy end marker. Never publish its speculative tail.
 * The second record has a valid trailer, so its retained bytes are anchored at the end. */
internal fun MobiHuff.recoverParagraphs(left: ByteArray, right: ByteArray, flags: Int,
                                       block: ByteArray, size: Int, recordSize: Int): IntRange {
    val boundary = Regex("""</p>\s*(?=<p[\s>])""", RegexOption.IGNORE_CASE)
    val leftSize = decode(left, left.size, block)
    mobiCheck(leftSize in 1..2 * recordSize)
    val start = String(block, 0, leftSize, Charsets.UTF_8)
    val bad = start.indexOf('\uFFFD')
    mobiCheck(bad > 0)
    val before = boundary.findAll(start.substring(0, bad)).lastOrNull()?.range?.last ?: -1
    mobiCheck(before >= 0)
    val head = start.substring(0, before + 1).toByteArray()

    val rightSize = decode(right, mobiPayloadEnd(right, flags), block)
    mobiCheck(rightSize in 1..2 * recordSize)
    val end = String(block, 0, rightSize, Charsets.UTF_8)
    val after = boundary.find(end, end.lastIndexOf('\uFFFD') + 1)?.range?.last ?: -1
    mobiCheck(after >= 0)
    val tail = end.substring(after + 1).toByteArray()
    mobiCheck(head.size <= recordSize && tail.size <= recordSize && head.size + tail.size < size)
    head.copyInto(block)
    block.fill(32, head.size, size - tail.size)
    tail.copyInto(block, size - tail.size)
    return head.size until size - tail.size
}
