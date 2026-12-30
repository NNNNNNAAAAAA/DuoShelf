package cn.duoshelf

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** PowerPoint 97–2003. A saved presentation may contain multiple, obsolete versions of each slide. */
internal object LegacySlides {
    private const val MAX_SLIDES = 80
    private const val MAX_TEXT = 128 * KIB
    private fun structure(ok: Boolean) = require(ok) { msg(R.string.office_structure) }
    private fun budget(ok: Boolean) = require(ok) { msg(R.string.document_too_large) }
    private fun ByteArray.le() = ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN)
    private fun ByteBuffer.u16(pos: Int) = getShort(pos).toInt() and 65535

    fun read(file: File, valid: () -> Boolean): PreviewDocument = LegacyCompound(file, valid).use { ole ->
        val user = ole.stream("Current User", 64 * KIB)?.le() ?: throw LocalFailure(msg(R.string.office_structure))
        structure(user.limit() >= 28 && user.u16(2) == 4086 && user.getInt(4) in 20..user.limit() - 8)
        val token = user.getInt(12)
        require(token != 0xF3D1C4DF.toInt() && !ole.has("EncryptedSummary")) { msg(R.string.office_encrypted) }
        structure(token == 0xE391C05F.toInt())
        val content = ole.stream("PowerPoint Document", 24 * MIB) ?: throw LocalFailure(msg(R.string.office_structure))
        Reader(content.le(), valid).read(user.getInt(16))
    }

    private class Record(val type: Int, val instance: Int, val start: Int, val end: Int) {
        val size get() = end - start
    }

    private class Reader(val data: ByteBuffer, val valid: () -> Boolean) {
        private var records = 0
        private val persist = HashMap<Int, Int>()
        private val pages = ArrayList<PreviewPage>()
        private var remaining = MAX_TEXT
        private var truncated = false

        private fun record(p: Int, limit: Int = data.limit()): Record {
            if (++records % 256 == 0 && !valid()) throw Stopped()
            budget(records <= 160_000)
            structure(p in 0..limit - 8)
            val size = data.getInt(p + 4)
            structure(size in 0..limit - p - 8)
            return Record(data.u16(p + 2), data.u16(p) ushr 4, p + 8, p + 8 + size)
        }

        private inline fun Record.children(visit: (Record) -> Unit) {
            var p = start
            while (p < end) {
                val child = record(p, end)
                visit(child)
                p = child.end
            }
        }

        private fun resolve(id: Int, type: Int): Record {
            val p = persist[id] ?: throw LocalFailure(msg(R.string.office_structure))
            return record(p).also { structure(it.type == type) }
        }

        /** MS-PPT §2.1.2. Walk newest to oldest, retaining the first binding of each persist ID. */
        private fun document(latest: Int): Record {
            var p = latest
            var edits = 0
            var entries = 0
            var document = 0
            do {
                if (!valid()) throw Stopped()
                budget(++edits <= 256)
                val edit = record(p)
                structure(edit.type == 4085 && (edit.size == 28 || edit.size == 32))
                require(edit.size == 28) { msg(R.string.office_encrypted) }
                if (edits == 1) document = data.getInt(edit.start + 16)
                val directory = record(data.getInt(edit.start + 12), p)
                structure(directory.type == 6002 || directory.type == 6001)
                var q = directory.start
                while (q < directory.end) {
                    structure(q <= directory.end - 4)
                    val header = data.getInt(q)
                    q += 4
                    val count = header ushr 20
                    val first = header and 0xFFFFF
                    structure(first > 0 && count > 0 && count * 4 <= directory.end - q)
                    entries += count
                    budget(entries <= 32768)
                    repeat(count) { i ->
                        persist.putIfAbsent(first + i, data.getInt(q))
                        q += 4
                    }
                }
                val prev = data.getInt(edit.start + 8)
                structure(prev in 0 until p)
                p = prev
            } while (p != 0)
            return resolve(document, 1000)
        }

        fun read(latest: Int): PreviewDocument {
            var list: Record? = null
            document(latest).children {
                // Other instances contain masters and presenter notes.
                if (it.type == 4080 && it.instance == 0) { structure(list == null); list = it }
            }
            list?.let { slides(it) }
            require(pages.isNotEmpty()) { msg(R.string.no_slides) }
            val note = msg(R.string.ppt_text) + " · " + msg(R.string.limited_formatting) +
                if (truncated) " · " + msg(R.string.truncated) else ""
            return PreviewDocument(note, pages)
        }

        private fun slides(list: Record) {
            var slide: Record? = null
            var number = 0
            val outline = ArrayList<Record?>()
            list.children { part ->
                when (part.type) {
                    1011 -> { // SlidePersistAtom starts a new slide and its associated outline text.
                        slide?.let { render(it, number, outline) }
                        if (++number > MAX_SLIDES || remaining <= 0) { truncated = true; return }
                        structure(part.size == 20)
                        slide = resolve(data.getInt(part.start), 1006)
                        outline.clear()
                    }
                    3999 -> { budget(outline.size < 4096); outline.add(null) }
                    4000, 4008 -> {
                        structure(outline.isNotEmpty() && outline.last() == null)
                        outline[outline.lastIndex] = part
                    }
                }
            }
            slide?.let { render(it, number, outline) }
        }

        private fun render(slide: Record, number: Int, outline: List<Record?>) {
            if (!valid()) throw Stopped()
            var drawing: Record? = null
            slide.children {
                when (it.type) {
                    1017 -> { // SlideShowSlideInfoAtom.fHidden
                        structure(it.size == 16)
                        if (data.u16(it.start + 10) and 4 != 0) return
                    }
                    1036 -> { structure(drawing == null); drawing = it }
                }
            }
            val out = StringBuilder()
            drawing?.let { shapes(it, 0, outline, out) }
            pages.addAll(TextPreview.pages(out.toString().trimEnd(), msg(R.string.slide_number, number)))
        }

        // Restrict traversal to the current drawing's shape tree. Text can either be inline in the
        // textbox or referenced by an OutlineTextRefAtom. Unreferenced text must stay unshown.
        private fun shapes(parent: Record, depth: Int, outline: List<Record?>, out: StringBuilder) {
            budget(depth <= 24)
            var box: Record? = null
            parent.children { shape ->
                when (shape.type) {
                    0xF002, 0xF003, 0xF004 -> shapes(shape, depth + 1, outline, out)
                    0xF00A -> {
                        structure(shape.size == 8)
                        if (data.getInt(shape.start + 4) and 8 != 0) return // OfficeArtFSP.fDeleted
                    }
                    0xF00D -> if (parent.type == 0xF004) box = shape
                }
            }
            box?.children {
                when (it.type) {
                    3998 -> {
                        structure(it.size == 4)
                        val ref = data.getInt(it.start)
                        structure(ref in outline.indices)
                        outline[ref]?.let { text -> append(text, out) }
                    }
                    4000, 4008 -> append(it, out)
                }
            }
        }

        private fun append(text: Record, out: StringBuilder) {
            val width = if (text.type == 4000) 2 else 1
            structure(text.size % width == 0)
            if (text.size == 0) return
            if (remaining <= 0) { truncated = true; return }
            if (out.isNotEmpty()) { out.append('\n'); remaining-- }
            val count = minOf(text.size / width, remaining)
            if (count < text.size / width) truncated = true
            for (i in 0 until count) {
                if (i % 4096 == 0 && !valid()) throw Stopped()
                val c = if (width == 2) data.getChar(text.start + 2 * i)
                    else (data.get(text.start + i).toInt() and 255).toChar()
                when (c) {
                    '\r', '\n', '\u000b' -> out.append('\n')
                    '\t', in ' '..'\uFFFF' -> out.append(c)
                }
            }
            remaining -= count
            if (out.lastOrNull()?.isHighSurrogate() == true) out.deleteCharAt(out.lastIndex)
        }
    }
}
