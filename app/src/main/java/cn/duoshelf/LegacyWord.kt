package cn.duoshelf

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.BitSet

/** Word 97–2003. Follow the active piece table; never search the file for printable text. */
internal object LegacyWord {
    private const val LIMIT = 128 * KIB
    private val ansi = String(ByteArray(256) { it.toByte() }, charset("windows-1252"))
    private fun structure(ok: Boolean) = require(ok) { msg(R.string.office_structure) }
    private fun ByteArray.le() = ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN)
    private fun ByteBuffer.u8(pos: Int) = get(pos).toInt() and 255
    private fun ByteBuffer.u16(pos: Int) = getShort(pos).toInt() and 65535

    fun read(file: File, valid: () -> Boolean): PreviewDocument = LegacyCompound(file, valid).use { ole ->
        val word = ole.stream("WordDocument", 16 * MIB)?.le() ?: throw LocalFailure(msg(R.string.office_structure))
        structure(word.limit() >= 32)
        require(word.u16(0) != 0xA5DC) { msg(R.string.office_other_app) } // Word 6/95 uses a different FIB.
        structure(word.u16(0) == 0xA5EC)
        val flags = word.u16(10)
        require(flags and 0x8100 == 0) { msg(R.string.office_encrypted) }
        require(word.u16(2) >= 0xC1) { msg(R.string.office_other_app) }
        val table = ole.stream(if (flags and 0x200 == 0) "0Table" else "1Table", 8 * MIB)
            ?: throw LocalFailure(msg(R.string.office_structure))
        body(word, table.le(), valid)
    }

    private fun body(word: ByteBuffer, table: ByteBuffer, valid: () -> Boolean): PreviewDocument {
        // MS-DOC §2.4.1. Only the main story (ccpText), excluding headers, notes, comments and textboxes.
        structure(word.limit() >= 898 && word.u16(32) == 14 && word.u16(62) == 22 && word.u16(152) >= 93)
        val chars = word.getInt(76)
        val first = word.getInt(24)
        structure(chars > 0 && first in 898 until word.limit())
        val hidden = hiddenRuns(word, table, valid)
        val plc = word.getInt(250)
        val firstRun = table.getInt(plc)
        val lastRun = table.getInt(plc + (word.getInt(254) - 4) / 2)
        var p = word.getInt(418) // FibRgFcLcb97.fcClx
        val size = word.getInt(422)
        structure(size >= 21 && p in 0..table.limit() - size)
        val end = p + size
        val modifiers = ArrayList<Boolean>()
        while (p < end && table.u8(p) == 1) {
            structure(p <= end - 3 && modifiers.size < 32768)
            val length = table.u16(p + 1)
            p += 3
            structure(length <= end - p)
            modifiers.add(invisible(table, p, length))
            p += length
        }
        // Pcdt is a sequence of n+1 CPs followed by n descriptors. FCs need not be in file order.
        structure(p <= end - 21 && table.u8(p) == 2 && table.getInt(p + 1) == end - p - 5)
        p += 5
        val count = (end - p - 4) / 12
        structure(count in 1..65536 && p + 4 + 12 * count == end && table.getInt(p) == 0 &&
            table.getInt(p + count * 4) >= chars)
        val output = StringBuilder()
        val fieldCodes = BooleanArray(64)
        var depth = 0
        var suppressed = 0
        for (i in 0 until count) {
            if (!valid()) throw Stopped()
            val cp = table.getInt(p + 4 * i)
            val next = table.getInt(p + 4 * i + 4)
            structure(cp >= 0 && next > cp)
            if (cp >= minOf(chars, LIMIT)) break
            val descriptor = p + 4 * (count + 1) + 8 * i
            val encoded = table.getInt(descriptor + 2)
            val compressed = encoded and 0x40000000 != 0
            val start = if (compressed) (encoded and 0x3fffffff) / 2 else encoded
            val width = if (compressed) 1 else 2
            structure(encoded >= 0 && (!compressed || encoded and 1 == 0) && start >= maxOf(first, firstRun) &&
                next - cp <= (lastRun - start) / width)
            val prm = table.u16(descriptor + 6)
            val omit = if (prm and 1 != 0) {
                modifiers.getOrNull(prm ushr 1) ?: throw LocalFailure(msg(R.string.office_structure))
            } else when (prm ushr 1 and 127) {
                0x41, 0x43, 0x5C -> prm ushr 8 != 0
                else -> false
            }
            for (j in 0 until minOf(chars, LIMIT, next) - cp) {
                if (j % 4096 == 0 && !valid()) throw Stopped()
                val fc = start + j * width
                val ch = if (compressed) ansi[word.u8(fc)] else word.getChar(fc)
                // Never expose field instructions such as link targets. Only display cached results.
                when (ch) {
                    '\u0013' -> {
                        structure(depth < fieldCodes.size)
                        fieldCodes[depth++] = true
                        suppressed++
                    }
                    '\u0014' -> if (depth > 0 && fieldCodes[depth - 1]) {
                        fieldCodes[depth - 1] = false
                        suppressed--
                    }
                    '\u0015' -> if (depth > 0 && fieldCodes[--depth]) suppressed--
                    else -> if (!omit && !hidden[fc] && suppressed == 0) when (ch) {
                        '\r', '\u000b', '\u000c', '\u000e' -> output.append('\n')
                        '\u0007', '\t' -> output.append('\t')
                        '\u001e' -> output.append('\u2011')
                        in ' '..'\uFFFF' -> output.append(ch)
                    }
                }
            }
        }
        if (output.lastOrNull()?.isHighSurrogate() == true) output.deleteCharAt(output.lastIndex)
        val note = msg(R.string.word_text) + " · " + msg(R.string.limited_formatting) +
            if (chars > LIMIT) " · " + msg(R.string.truncated) else ""
        return PreviewDocument(note, TextPreview.pages(output.toString().trimEnd()))
    }

    /** Mark hidden and tracked-deletion byte ranges in the current CHPX pages. */
    private fun hiddenRuns(word: ByteBuffer, table: ByteBuffer, valid: () -> Boolean): BitSet {
        val offset = word.getInt(250) // FibRgFcLcb97.fcPlcfBteChpx
        val size = word.getInt(254)
        structure(size in 12..32772 && size % 8 == 4 && offset in 0..table.limit() - size)
        val n = (size - 4) / 8
        val hidden = BitSet(word.limit())
        for (i in 0 until n) {
            if (!valid()) throw Stopped()
            val page = table.getInt(offset + 4 * (n + 1 + i))
            structure(page in 0 until word.limit() / 512)
            val base = page * 512
            val runs = word.u8(base + 511)
            structure(runs in 1..101 && word.getInt(base) == table.getInt(offset + i * 4) &&
                word.getInt(base + runs * 4) == table.getInt(offset + i * 4 + 4))
            for (run in 0 until runs) {
                val start = word.getInt(base + run * 4)
                val end = word.getInt(base + run * 4 + 4)
                structure(start >= 0 && end > start && end <= word.limit())
                val pos = 2 * word.u8(base + 4 * (runs + 1) + run)
                if (pos == 0) continue
                val len = word.u8(base + pos)
                structure(pos >= 5 * runs + 4 && pos + len < 511)
                if (invisible(word, base + pos + 1, len)) hidden.set(start, end)
            }
        }
        return hidden
    }

    // Only read the property opcodes, never search arbitrary data for visibility flags.
    private fun invisible(buf: ByteBuffer, start: Int, length: Int): Boolean {
        var p = start
        val end = start + length
        while (p < end) {
            structure(end - p >= 3)
            val op = buf.u16(p)
            p += 2
            if ((op == 0x0800 || op == 0x0802 || op == 0x083C) && buf.u8(p) != 0) return true
            val size = when (op ushr 13) {
                0, 1 -> 1
                2, 4, 5 -> 2
                3 -> 4
                6 -> 1 + buf.u8(p)
                else -> 3
            }
            structure(size <= end - p)
            p += size
        }
        return false
    }
}
