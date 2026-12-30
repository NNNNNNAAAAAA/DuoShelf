package cn.duoshelf

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Shared, synthetic v3 compound file for Word, PowerPoint and Excel tests. No third-party documents. */
internal fun legacyContainer(vararg streams: Pair<String, ByteArray>): ByteArray {
    require(streams.size in 1..3)
    val blocks = streams.map { maxOf(8, (it.second.size + 511) / 512) }
    require(blocks.sum() <= 126)
    val d = ByteBuffer.allocate((3 + blocks.sum()) * 512).order(ByteOrder.LITTLE_ENDIAN)
    d.putLong(0, 0xE11AB1A1E011CFD0UL.toLong())
    d.putShort(24, 0x003e).putShort(26, 3).putShort(28, -2).putShort(30, 9).putShort(32, 6)
    d.putInt(44, 1).putInt(48, 1).putInt(56, 4096).putInt(60, -2).putInt(68, -2)
    for (p in 76 until 1024 step 4) d.putInt(p, -1)
    d.putInt(76, 0).putInt(512, -3).putInt(516, -2)
    fun entry(index: Int, name: String, start: Int, length: Int) {
        val p = 1024 + index * 128
        val title = (name + "\u0000").toByteArray(Charsets.UTF_16LE)
        d.position(p)
        d.put(title).putShort(p + 64, title.size.toShort())
        d.put(p + 66, if (index == 0) 5 else 2).put(p + 67, 1)
        d.putInt(p + 68, -1).putInt(p + 72, if (index in 1 until streams.size) index + 1 else -1)
        d.putInt(p + 76, if (index == 0) 1 else -1).putInt(p + 116, start).putLong(p + 120, length.toLong())
    }
    entry(0, "Root Entry", -2, 0)
    var first = 2
    for ((i, stream) in streams.withIndex()) {
        val end = first + blocks[i]
        entry(i + 1, stream.first, first, maxOf(4096, stream.second.size))
        for (id in first until end) d.putInt(512 + id * 4, if (id + 1 < end) id + 1 else -2)
        d.position((first + 1) * 512)
        d.put(stream.second)
        first = end
    }
    return d.array()
}

internal class Biff : ByteArrayOutputStream() {
    fun short(n: Int) { write(n); write(n ushr 8) }
    fun int(n: Int) { short(n); short(n ushr 16) }
    fun double(n: Double) { int(n.toBits().toInt()); int((n.toBits() ushr 32).toInt()) }
    fun unicode(text: String) { short(text.length); write(1); write(text.toByteArray(Charsets.UTF_16LE)) }
    fun record(id: Int, add: Biff.() -> Unit = {}) {
        val value = Biff().apply(add)
        short(id); short(value.size()); value.writeTo(this)
    }
    fun begin(type: Int) = record(0x0809) { short(0x0600); short(type); write(ByteArray(12)) }
    fun cell(row: Int, col: Int, style: Int = 0) { short(row); short(col); short(style) }
    fun formula(row: Int, col: Int, type: Int, result: Int = 0) = record(6) {
        cell(row, col)
        short(type); short(result); short(0); short(0xffff); write(ByteArray(8))
    }
}

internal fun legacySheet(add: Biff.() -> Unit) = Biff().apply {
    begin(16); add(); record(10)
}.toByteArray()

internal fun legacyWorkbook(vararg sheets: Pair<String, ByteArray>, globals: Biff.() -> Unit = {}): ByteArray {
    val b = Biff().apply { begin(5); globals() }
    val offsets = sheets.map { (name, _) ->
        val start = b.size() + 4
        b.record(0x85) {
            int(0); short(if (name == "hidden") 1 else 0)
            write(name.length); write(1); write(name.toByteArray(Charsets.UTF_16LE))
        }
        start
    }
    b.record(10)
    val header = ByteBuffer.wrap(b.toByteArray()).order(ByteOrder.LITTLE_ENDIAN)
    val body = Biff()
    for ((i, pair) in sheets.withIndex()) {
        header.putInt(offsets[i], b.size() + body.size())
        body.write(pair.second)
    }
    return header.array() + body.toByteArray()
}

internal fun legacyWordFile(flags: Int = 0x200, edit: (ByteBuffer, ByteBuffer) -> Unit = { _, _ -> }): ByteArray {
    val word = ByteBuffer.allocate(4096).order(ByteOrder.LITTLE_ENDIAN)
    val table = ByteBuffer.allocate(4096).order(ByteOrder.LITTLE_ENDIAN)
    // The latest pieces are deliberately out of physical order. The gap holds a superseded save.
    val first = "Intro \u0013HYPERLINK target\u0014link\u0015\r"
    val second = "中文删除隐藏正文📚\r"
    val tail = "note"
    word.putShort(0, 0xA5EC.toShort()).putShort(2, 0xC1).putShort(10, flags.toShort())
        .putInt(24, 1024).putShort(32, 14).putShort(62, 22).putInt(76, first.length + second.length)
        .putShort(152, 93).putInt(250, 0).putInt(254, 12).putInt(418, 32).putInt(422, 33)
    word.position(1408)
    word.put(first.toByteArray(Charsets.ISO_8859_1))
    word.position(1024)
    word.put((second + tail).toByteArray(Charsets.UTF_16LE))
    word.put("obsolete".toByteArray())
    // One CHPX FKP with tracked deletion and hidden formatting in consecutive runs.
    val end = 1408 + first.length
    table.putInt(1024).putInt(end).putInt(4)
    word.position(2048)
    word.putInt(1024).putInt(1028).putInt(1032).putInt(1036).putInt(end)
        .put(0).put(100).put(102).put(0)
    word.position(2048 + 200)
    word.put(3).putShort(0x0800).put(1).put(3).putShort(0x083C).put(1)
    word.put(2048 + 511, 4)
    table.position(32)
    table.put(2).putInt(28).putInt(0).putInt(first.length).putInt(first.length + second.length + tail.length)
    table.putShort(0).putInt(0x40000000 or (1408 * 2)).putShort(0)
    table.putShort(0).putInt(1024).putShort(0)
    edit(word, table)
    return legacyContainer("WordDocument" to word.array(), "1Table" to table.array())
}

private fun words(vararg values: Int): ByteArray = ByteBuffer.allocate(4 * values.size)
    .order(ByteOrder.LITTLE_ENDIAN).apply { for (value in values) putInt(value) }.array()

private fun record(type: Int, body: ByteArray, instance: Int = 0): ByteArray {
    val ver = if (type in setOf(1000, 1006, 1036, 4080, 0xF002, 0xF003, 0xF004, 0xF00D)) 15 else 0
    return words((type shl 16) or (instance shl 4) or ver, body.size) + body
}

internal fun legacySlidesFile(encrypted: Boolean = false, cycle: Boolean = false, wrongRef: Boolean = false): ByteArray {
    val data = ByteArrayOutputStream()
    fun add(bytes: ByteArray) = data.size().also { data.write(bytes) }
    fun slide(id: Int) = record(1011, words(id, 4, 0, id + 256, 0))
    fun text(value: String, index: Int = 0) = record(3999, words(0), index) +
        record(4000, value.toByteArray(Charsets.UTF_16LE))
    fun shape(content: ByteArray, deleted: Boolean = false) =
        record(0xF004, record(0xF00A, words(1, if (deleted) 8 else 0)) + record(0xF00D, content))
    fun drawing(shapes: ByteArray, hidden: Boolean = false) = record(1006,
        record(1036, record(0xF002, record(0xF003, shapes))) +
            record(1017, words(0, 0, if (hidden) 4 shl 16 else 0, 0)))
    val document = add(record(1000, record(4080, slide(4) + text("第一页") + text("orphaned", 1) +
        slide(3) + slide(5)) + record(4080, slide(8) + text("speaker notes"), 2)))
    val old = add(drawing(shape(text("previous save"))))
    val first = add(drawing(shape(record(3998, words(if (wrongRef) 9 else 0))) + shape(text("deleted"), true)))
    val hidden = add(drawing(shape(text("hidden")), true))
    val firstDir = add(record(6002, words(0x100001, document, 0x300003, old, first, hidden)))
    val oldEdit = add(record(4085, words(0, 0, 0, firstDir, 1, 6, 0)))
    val latest = add(drawing(shape(record(3999, words(0)) + record(4008,
        "Slide 2\rCafé".toByteArray(Charsets.ISO_8859_1)))))
    val dir = add(record(6002, words(0x100003, latest)))
    val current = add(record(4085, words(0, 0, if (cycle) data.size() else oldEdit, dir, 1, 6, 0)))
    val marker = if (encrypted) 0xF3D1C4DF.toInt() else 0xE391C05F.toInt()
    return legacyContainer("Current User" to record(4086, words(20, marker, current, 0, 0)),
        "PowerPoint Document" to data.toByteArray())
}
