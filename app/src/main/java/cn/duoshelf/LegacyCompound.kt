package cn.duoshelf

import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayDeque

/** Read-only MS-CFB container for binary Office files. Only requested root streams are read. */
internal class LegacyCompound(file: File, private val valid: () -> Boolean) : Closeable {
    private companion object {
        const val END = -2
        const val MINI = 64
        const val CUTOFF = 4096
        const val MAX_ENTRIES = 8192
        fun checkStructure(ok: Boolean) = require(ok) { msg(R.string.office_structure) }
        fun checkSize(ok: Boolean) = require(ok) { msg(R.string.document_too_large) }
        fun blocks(size: Int, unit: Int) = (size + unit - 1) / unit
        fun buffer(size: Int): ByteBuffer = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
    }

    private class Entry(val first: Int, val size: Int) {
        var sectors: IntArray? = null
    }

    private val source = RandomAccessFile(file, "r")
    private val block: Int
    private val fat: IntArray
    private val miniFat: IntArray
    private val miniStream: IntArray
    private val streams = HashMap<String, Entry>()

    init {
        try {
            if (!valid()) throw Stopped()
            val length = source.length()
            checkSize(length <= 256L * MIB)
            checkStructure(length >= 512)
            val h = buffer(512)
            source.readFully(h.array())
            checkStructure(h.getLong(0) == 0xE11AB1A1E011CFD0UL.toLong())
            val version = h.getShort(26).toInt()
            checkStructure(version == 3 || version == 4)
            val shift = if (version == 3) 9 else 12
            checkStructure(h.getShort(28).toInt() == -2 && h.getShort(30).toInt() == shift &&
                h.getShort(32).toInt() == 6 && h.getInt(56) == CUTOFF)
            block = 1 shl shift
            checkStructure(length % block == 0L && length >= block * 3L)
            fat = IntArray(length.toInt() / block - 1)
            loadFat(h)
            val root = directory(h.getInt(48), version)
            require(!has("EncryptionInfo") && !has("EncryptedPackage")) { msg(R.string.office_encrypted) }

            val count = h.getInt(64)
            checkStructure(count >= 0 && root.size % MINI == 0)
            checkSize(root.size <= 16 * MIB && count <= MIB / block)
            miniStream = chain(fat, root.first, blocks(root.size, block))
            miniFat = IntArray(root.size / MINI)
            checkStructure(miniFat.size <= count * (block / 4))
            val scratch = buffer(block)
            for ((i, id) in chain(fat, h.getInt(60), count).withIndex()) {
                read(id, scratch)
                val first = i * (block / 4)
                for (j in 0 until minOf(block / 4, miniFat.size - first)) {
                    miniFat[first + j] = scratch.getInt(4 * j)
                }
            }
        } catch (e: Throwable) {
            source.close()
            throw e
        }
    }

    private fun read(id: Int, into: ByteBuffer) {
        if (!valid()) throw Stopped()
        checkStructure(id in fat.indices)
        source.seek((id + 1L) * block)
        source.readFully(into.array())
    }

    /** The header lists 109 FAT sectors directly. Larger files use a bounded chain of DIFAT sectors. */
    private fun loadFat(h: ByteBuffer) {
        val count = h.getInt(44)
        val extra = h.getInt(72)
        val capacity = block / 4
        checkStructure(count in blocks(fat.size, capacity)..minOf(fat.size, 8192))
        checkStructure(extra in 0..minOf(fat.size, 128))
        val reserved = BooleanArray(fat.size)
        fun reserve(id: Int) {
            checkStructure(id in fat.indices && !reserved[id])
            reserved[id] = true
        }
        val table = buffer(block)
        val difat = buffer(block)
        var record = 0
        fun loadIndex(index: ByteBuffer, offset: Int, n: Int) {
            for (i in 0 until n) {
                if (record >= count) break
                val id = index.getInt(offset + 4 * i)
                reserve(id)
                read(id, table)
                val start = record++ * capacity
                for (j in 0 until minOf(capacity, fat.size - start)) fat[start + j] = table.getInt(4 * j)
            }
        }
        loadIndex(h, 76, 109)
        var next = h.getInt(68)
        repeat(extra) {
            reserve(next)
            read(next, difat)
            loadIndex(difat, 0, capacity - 1)
            next = difat.getInt(block - 4)
        }
        checkStructure(record == count && (next == END || extra == 0 && next == -1))
        // Some older writers mark the allocation table itself ENDOFCHAIN.
        // Never allow a directory or payload to consume any such sector.
        for (i in fat.indices) if (reserved[i]) {
            checkStructure(fat[i] == -3 || fat[i] == -4 || fat[i] == END)
            fat[i] = -1
        }
    }

    // Consume each allocation once. Reused sectors, cycles, and pointers into the FAT itself fail here.
    private fun take(table: IntArray, id: Int): Int {
        checkStructure(id in table.indices)
        val next = table[id]
        checkStructure(next == END || next in table.indices)
        table[id] = -1
        return next
    }

    private fun chain(table: IntArray, first: Int, count: Int): IntArray {
        checkStructure(count <= table.size)
        if (count == 0) return IntArray(0)
        val ids = IntArray(count)
        var id = first
        var n = 0
        while (id != END) {
            if (n % 1024 == 0 && !valid()) throw Stopped()
            if (n < count) ids[n] = id
            id = take(table, id)
            n++
        }
        checkStructure(n >= count)
        return ids
    }

    private fun directory(first: Int, version: Int): Entry {
        val nodes = ArrayList<ByteBuffer>()
        var id = first
        while (id != END) {
            checkSize(nodes.size < MAX_ENTRIES)
            val data = buffer(block)
            read(id, data)
            for (p in 0 until block step 128) {
                data.position(p)
                nodes.add(data.slice().order(ByteOrder.LITTLE_ENDIAN))
            }
            id = take(fat, id)
        }
        checkStructure(nodes.isNotEmpty() && nodes[0].get(66).toInt() == 5)
        fun entry(d: ByteBuffer): Entry {
            val size = if (version == 3) d.getInt(120).toLong() else d.getLong(120)
            checkStructure(size in 0L..fat.size.toLong() * block)
            return Entry(d.getInt(116), size.toInt())
        }
        // Traverse only siblings of the root's first child. Embedded objects have independent namespaces.
        val seen = BooleanArray(nodes.size)
        val pending = ArrayDeque<Int>()
        pending.add(nodes[0].getInt(76))
        while (pending.isNotEmpty()) {
            val index = pending.removeLast()
            if (index == -1) continue
            checkStructure(index in 1 until nodes.size && !seen[index])
            seen[index] = true
            val d = nodes[index]
            pending.add(d.getInt(68))
            pending.add(d.getInt(72))
            val kind = d.get(66).toInt()
            checkStructure(kind == 1 || kind == 2)
            if (kind == 1) continue
            val n = d.getShort(64).toInt()
            checkStructure(n in 4..64 && n % 2 == 0 && d.getShort(n - 2).toInt() == 0)
            val name = String(d.array(), d.arrayOffset(), n - 2, Charsets.UTF_16LE).lowercase()
            checkStructure('\u0000' !in name && streams.put(name, entry(d)) == null)
        }
        return entry(nodes[0])
    }

    fun has(name: String) = name.lowercase() in streams

    fun stream(name: String, limit: Int): ByteArray? {
        if (!valid()) throw Stopped()
        val entry = streams[name.lowercase()] ?: return null
        checkSize(entry.size <= limit)
        val small = entry.size < CUTOFF
        val unit = if (small) MINI else block
        val ids = entry.sectors ?: chain(if (small) miniFat else fat, entry.first, blocks(entry.size, unit))
            .also { entry.sectors = it }
        val content = ByteArray(entry.size)
        var i = 0
        while (i < ids.size) {
            if (!valid()) throw Stopped()
            val id = ids[i]
            val pos = if (small) {
                val offset = id * MINI
                (miniStream[offset / block] + 1L) * block + offset % block
            } else (id + 1L) * block
            var end = i + 1
            if (!small) while (end < ids.size && ids[end] == ids[end - 1] + 1 && (end - i) * unit < 64 * KIB) end++
            source.seek(pos)
            source.readFully(content, i * unit, minOf(entry.size - i * unit, (end - i) * unit))
            i = end
        }
        return content
    }

    override fun close() = source.close()
}
