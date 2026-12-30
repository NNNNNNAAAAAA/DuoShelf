package cn.duoshelf

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.CRC32
import java.util.zip.CheckedInputStream
import java.util.zip.CheckedOutputStream

/** No credentials, account names, or unbounded deserialization. */
object Checkpoint {
    private const val VERSION = 0x4B390003

    fun encode(record: Record, stream: OutputStream) {
        val crc = CRC32()
        val out = DataOutputStream(CheckedOutputStream(BufferedOutputStream(stream), crc))
        with(out) {
            writeInt(VERSION)
            writeUTF(record.remote.server.host)
            writeInt(record.remote.server.port)
            writeUTF(record.remote.server.protocol.name)
            writeUTF(record.remote.share)
            writeUTF(record.remote.path)
            with(record.stamp) {
                writeLong(size)
                writeLong(modified)
                writeLong(changed)
                writeLong(created)
                writeLong(index)
                writeUTF(serverId)
            }
            writeUTF(record.sample)
            writeUTF(record.uri)
            writeUTF(record.pendingName)
            writeInt(record.plan.workers)
            writeInt(record.plan.request)
            writeUTF(record.expected)
            writeUTF(record.profileId)
            for (hash in record.parts) {
                writeBoolean(hash != null)
                if (hash != null) {
                    require(hash.size == 32)
                    write(hash)
                }
            }
            writeLong(crc.value)
            flush()
        }
    }

    fun decode(stream: InputStream): Record {
        val crc = CRC32()
        val input = DataInputStream(CheckedInputStream(BufferedInputStream(stream), crc))
        return with(input) {
            val v = readInt()
            require(v in 0x4B390001..VERSION) { msg(R.string.checkpoint_version) }
            val server = Server(readUTF(), readInt(), if (v >= 0x4B390002) Protocol.valueOf(readUTF()) else Protocol.SMB)
            val remote = Remote(server, readUTF(), readUTF())
            val stamp = Stamp(readLong(), readLong(), readLong(), readLong(), readLong(), readUTF())
            val record = Record(remote, stamp, readUTF(), readUTF(), readUTF(),
                Plan(readInt(), readInt()), readUTF(), profileId = if (v >= 0x4B390003) readUTF() else "")
            for (i in record.parts.indices) {
                if (readBoolean()) record.parts[i] = ByteArray(32).also { readFully(it) }
            }
            val computed = crc.value
            require(computed == readLong() && read() == -1) { msg(R.string.checkpoint_corrupt) }
            record
        }
    }
}
