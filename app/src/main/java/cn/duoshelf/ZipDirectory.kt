package cn.duoshelf

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Bound metadata before a ZIP library allocates headers. Works with single-volume ZIP64 as well. */
internal fun checkZipDirectory(file: File, maxEntries: Int = ArchiveNames.MAX_ENTRIES): Int {
    val invalid = msg(R.string.invalid_zip_directory)
    RandomAccessFile(file, "r").use { input ->
        fun read(at: Long, length: Int): ByteBuffer {
            require(at >= 0 && at <= input.length() - length) { invalid }
            input.seek(at)
            return ByteBuffer.wrap(ByteArray(length).also { input.readFully(it) }).order(ByteOrder.LITTLE_ENDIAN)
        }
        fun ByteBuffer.u16(at: Int) = getShort(at).toInt() and 0xffff
        fun ByteBuffer.u32(at: Int) = getInt(at).toLong() and 0xffffffffL
        val length = minOf(input.length(), 22L + 65535).toInt()
        val base = input.length() - length
        val tail = read(base, length)
        val end = (length - 22 downTo 0).firstOrNull {
            tail.getInt(it) == 0x06054b50 && it + 22 + tail.u16(it + 20) == length
        } ?: throw LocalFailure(invalid)
        require(tail.u32(end + 4) == 0L && tail.u16(end + 8) == tail.u16(end + 10)) { invalid }
        var entries = tail.u16(end + 10).toLong()
        var bytes = tail.u32(end + 12)
        var offset = tail.u32(end + 16)
        var boundary = base + end
        val locator = if (boundary >= 20) read(boundary - 20, 20) else null
        if (locator != null && locator.getInt(0) == 0x07064b50) {
            require(locator.u32(4) == 0L && locator.u32(16) == 1L) { invalid }
            boundary = locator.getLong(8)
            val record = read(boundary, 56)
            require(record.getInt(0) == 0x06064b50 && record.getLong(16) == 0L &&
                record.getLong(24) == record.getLong(32)) { invalid }
            entries = record.getLong(32)
            bytes = record.getLong(40)
            offset = record.getLong(48)
        }
        require(entries in 0..maxEntries.toLong() && bytes in (entries * 46)..(8L * MIB) &&
            offset >= 0 && offset == boundary - bytes) { invalid }
        return entries.toInt()
    }
}
