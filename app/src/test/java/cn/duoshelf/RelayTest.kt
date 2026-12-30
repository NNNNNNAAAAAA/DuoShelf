package cn.duoshelf

import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Two independent servers. A multi-protocol relay may never rely on a shared filesystem. */
class RelayTest : LocalizedTest() {
    @Test(timeout = 90_000) fun smbToDavToSmb() {
        val python = File("../.local/protocol-test/Scripts/python.exe")
        val binary = File("../.local/fixture/Fixture.exe")
        assumeTrue(python.isFile && binary.isFile)
        val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val servers = arrayListOf<Process>()
        try {
            fun spawn(vararg command: String) = ProcessBuilder(*command)
                .redirectError(ProcessBuilder.Redirect.INHERIT).start().also { servers += it }
            val smb = spawn(binary.absolutePath, port.toString(), "3", "scratch")
            val dav = spawn(python.absolutePath,"../qa/protocols.py")
            val key = UUID.randomUUID().toString()
            for (p in servers) {
                p.outputStream.write((key + "\n").toByteArray())
                p.outputStream.flush()
            }
            assertEquals("READY",smb.inputStream.bufferedReader().readLine())
            val davPort = dav.inputStream.bufferedReader().readLine().split(" ")[3].toInt()
            Login(Server("127.0.0.1",port), "fixture","",key.toCharArray()).use { first ->
                Login(Server("127.0.0.1",davPort,Protocol.DAV),"fixture","",key.toCharArray()).use { second ->
                    remoteTree(second, "DAV").use { bridge ->
                        val file = "/DuoShelf-sample.bin"
                        val meter = Meter(Plan(1))
                        fun relay(from: TransferTree, to: TransferTree, src: Picked, move: Boolean) {
                            val engine = TreeCopy(from, to, Control(), meter)
                            engine.run(listOf(src), "", move)
                            engine.failure?.let { throw AssertionError(meter.view().info, it) }
                            assertEquals(meter.view().info, Phase.COMPLETE, meter.view().phase)
                            assertEquals("ba5648f8a9fd25fc6f20d673ff8416fdeecd83cd41d538d3ba2299f4e7aed362", meter.view().hash)
                        }
                        remoteTree(first, "sample").use { source ->
                            val src = Picked("/资料" + file, source.children("/资料").single())
                            relay(source, bridge, src, false)
                        }
                        remoteTree(first, "scratch").use { target ->
                            val src = Picked(file,bridge.children("").single { it.name == file.leaf() })
                            relay(bridge, target, src, true)
                            assertEquals(file.leaf(),target.children("").single().name)
                            assertTrue(bridge.children("").none { it.name == file.leaf() })
                        }
                    }
                }
            }
        } finally {
            servers.forEach { p ->
                runCatching { p.outputStream.close() }
                if (!p.waitFor(5, TimeUnit.SECONDS)) p.destroyForcibly()
            }
        }
    }
}
