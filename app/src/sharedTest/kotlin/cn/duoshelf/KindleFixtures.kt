package cn.duoshelf

import java.nio.ByteBuffer

/** Synthetic Palm databases shared by the host parser tests and the Android reader checks. */
internal object KindleFixtures {
    fun data(vararg n: Int) = ByteArray(n.size) { n[it].toByte() }
    fun variable(value: Int): ByteArray = when {
        value < 128 -> data(value or 128)
        else -> data(value ushr 7, (value and 127) or 128)
    }

    fun index(tags: ByteArray, vararg entries: Pair<String, ByteArray>, names: Boolean = false): List<ByteArray> {
        val meta = ByteBuffer.allocate(80 + tags.size).apply {
            put("INDX".toByteArray())
            putInt(4, 64)
            putInt(24, 1)
            putInt(52, if (names) 1 else 0)
            position(64)
            put("TAGX".toByteArray())
            putInt(tags.size + 16)
            putInt(1)
            put(tags)
            put(data(0,0,0,1))
        }
        val table = ByteBuffer.allocate(1024)
        table.put("INDX".toByteArray())
        table.putInt(24, entries.size)
        table.position(64)
        val points = entries.map { (key, bytes) ->
            val start = table.position()
            table.put(key.length.toByte()).put(key.toByteArray()).put(bytes)
            start
        }
        table.putInt(20, table.position())
        table.put("IDXT".toByteArray())
        points.forEach { table.putShort(it.toShort()) }
        return listOf(meta.array(), table.array().copyOf(table.position()))
    }

    fun database(records: List<ByteArray>): ByteArray {
        val out = ByteBuffer.allocate(80 + 8 * records.size + records.sumOf { it.size })
        out.position(60)
        out.put("BOOKMOBI".toByteArray())
        out.putShort(76, records.size.toShort())
        out.position(80 + 8 * records.size)
        records.forEachIndexed { index, data ->
            out.putInt(78 + 8 * index, out.position())
            out.put(data)
        }
        return out.array()
    }

    fun huffTable() = ByteBuffer.allocate(1304).apply {
        put("HUFF".toByteArray())
        putInt(24)
        putInt(24)
        putInt(1048)
        position(24)
        repeat(256) { putInt(0xff88) } // Eight-bit code. FF denotes entry 0, FE denotes entry 1, etc.
    }.array()

    /** One broken index at the end of record two and unreadable text on both sides.
     * The original span is supplied by FDST and the fragment table, not by the bad bytes. */
    fun damagedRecords(missing: Int = 143, splitGap: Boolean = false): List<ByteArray> {
        val open = "<html><body><h1>清晨</h1>".toByteArray()
        val skeleton = open + "</body></html>".toByteArray()
        val before = "<p>雾散了。</p>\n".toByteArray()
        val after = "<p>湖面清澈。</p>".toByteArray()
        val last = "<h1>傍晚</h1><p>落日映在水面。</p>".toByteArray()
        val css = "p { margin: 0 }".toByteArray()
        val length = before.size + missing + after.size + last.size
        val primary = skeleton.size + length
        val header = ByteBuffer.allocate(280).apply {
            putShort(0, 17480)
            putInt(4, primary)
            putShort(8, 4)
            putShort(10, 4096)
            position(16)
            put("MOBI".toByteArray())
            putInt(20, 264)
            putInt(28, 65001)
            putInt(36, 8)
            putInt(112, 5)
            putInt(116, 2)
            putInt(192, 7)
            putInt(196, 2)
            putShort(242, 3)
            putInt(248, 8)
            putInt(252, 10)
        }.array()
        val phrases = listOf(skeleton, before + "<p>不应显示".toByteArray() + data(255),
            data(254) + "残片</p>\n".toByteArray() + after, last + css)
        val dictionary = ByteBuffer.allocate(24 + phrases.sumOf { 2 + it.size }).apply {
            put("CDIC".toByteArray())
            putInt(16)
            putInt(4)
            putInt(2)
            position(24)
            phrases.forEachIndexed { index, bytes ->
                putShort(16 + 2 * index, (position() - 16).toShort())
                putShort((0x8000 or bytes.size).toShort())
                put(bytes)
            }
        }.array()
        val flows = ByteBuffer.allocate(28).apply {
            put("FDST".toByteArray())
            putInt(12).putInt(2).putInt(0).putInt(primary).putInt(primary).putInt(primary + css.size)
        }.array()
        fun fragment(at: Int, size: Int) = (open.size + at).toString() to
            (data(3, 128) + variable(at) + variable(size))
        val cut = before.size + missing / 2
        val spans = if (splitGap) arrayOf(fragment(0, cut), fragment(cut, length - cut))
            else arrayOf(fragment(0, length))
        val fragments = index(data(3,1,1,0, 6,2,2,0), *spans)
        val layouts = index(data(1,1,1,0, 6,2,2,0), "SKEL0000000000" to
            (data(3, 128 + spans.size, 128) + variable(skeleton.size)))
        return listOf(header, data(255, 0, 129), data(254), data(253, 0, 129),
            data(252, 0, 129), huffTable(), dictionary, flows) + fragments + layouts
    }
}
