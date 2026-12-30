package cn.duoshelf

import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Optional loopback-only Windows fixture. No access to any OS share or real account. */
class SmbIntegrationTest : LocalizedTest() {
    private fun exercise(dialect: Int) {
        val binary = File("../.local/fixture/Fixture.exe")
        assumeTrue("Build the test fixture first", binary.isFile)
        val port = ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val server = Server("127.0.0.1", port)
        val secret = UUID.randomUUID().toString()
        val process = ProcessBuilder(binary.absolutePath, port.toString(), dialect.toString(), "scratch")
            .redirectError(ProcessBuilder.Redirect.INHERIT).start()
        try {
            val writer = process.outputStream.bufferedWriter()
            writer.write(secret)
            writer.newLine()
            writer.flush()
            assertEquals("READY", process.inputStream.bufferedReader().readLine())
            Login(server, "fixture", "", secret.toCharArray()).use { login ->
                val root = Smb.list(login, "sample", "")
                println("dialect=" + root.protocol)
                assertTrue(root.protocol.startsWith("SMB $dialect"))
                assertEquals(4, root.items.size)
                assertEquals("资料", root.items.first().name)
                val leaf = Smb.list(login, "sample", "资料").items.single()
                assertEquals("DuoShelf-sample.bin", leaf.name)
                assertEquals(24L * MIB + 137, leaf.size)
                val file = Remote(server, "sample", "资料\\" + leaf.name)
                Sources { Smb.open(login, file) }.use { sources ->
                    val readers = sources.obtain(8, Control())
                    val reader = readers.first()
                    val stamp = reader.stamp()
                    assertEquals(leaf.size, stamp.size)
                    println("read limit=" + reader.maxRead)
                    val rec = Record(file, stamp, reader.fingerprint(leaf.size, Control()), "fixture", "work.part", Plan(8), "")
                    val saved = ByteArray(leaf.size.toInt())
                    val destination = object : Destination {
                        override val length = leaf.size
                        override fun write(at: Long, data: ByteArray, size: Int) {
                            data.copyInto(saved, at.toInt(), 0, size)
                        }
                        override fun read(at: Long, data: ByteArray, size: Int): Int {
                            saved.copyInto(data, 0, at.toInt(), at.toInt() + size)
                            return size
                        }
                        override fun sync() {}
                        override fun close() {}
                    }
                    val engine = TransferEngine(rec, destination, Control()) {}
                    engine.transfer(readers)
                    println("sha256=" + engine.verify(true))
                    for (i in saved.indices) if (expected(i.toLong()) != saved[i]) fail("wrong byte at $i")
                }
                Smb.open(login, file.copy(path = "DuoShelf-large.bin")).use { reader ->
                    val bytes = ByteArray(11003)
                    val base = 1L shl 32
                    assertEquals(base + bytes.size, reader.stamp().size)
                    reader.fill(base, bytes, bytes.size, Control())
                    for (i in bytes.indices) assertEquals(expected(base + i), bytes[i])
                }
                val shares = Smb.list(login, "", "").items
                assertTrue(shares.any { it.name == "sample" })
                TransferChecks.exercise(login,File("../.local"),"scratch")
            }
        } finally {
            runCatching { process.outputStream.close() }
            if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly()
        }
    }

    private fun expected(offset: Long): Byte {
        val i = (offset % 1048583).toInt()
        return (i * 37 + (i ushr 7) + (i ushr 14) * 29).toByte()
    }

    @Test(timeout = 90_000) fun realSmb2() = exercise(2)
    @Test(timeout = 90_000) fun realSmb3() = exercise(3)
}
