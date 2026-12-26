package cn.k90.smb

import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory

class ProtocolTest {
    @Test(timeout = 120_000)
    fun loopback() {
        val python = File("../.local/protocol-test/Scripts/python.exe")
        assumeTrue("Set up optional protocol fixtures first", python.exists())
        val fixture = ProcessBuilder(python.absolutePath, "../qa/protocols.py")
            .redirectError(ProcessBuilder.Redirect.INHERIT).start()
        val key = UUID.randomUUID().toString()
        val ca = Files.createTempFile("duoshelf-test-only-", ".p12")
        val trustStore = System.getProperty("javax.net.ssl.trustStore")
        val trustPassword = System.getProperty("javax.net.ssl.trustStorePassword")
        val oldSSL = SSLContext.getDefault()
        try {
            fixture.outputStream.write((key + "\n").toByteArray())
            fixture.outputStream.flush()
            val args = fixture.inputStream.bufferedReader().readLine().split(" ")
            val cert = CertificateFactory.getInstance("X.509").generateCertificate(
                ByteArrayInputStream(Base64.getDecoder().decode(args[6])))
            val trusted = KeyStore.getInstance("PKCS12").apply {
                load(null, null)
                setCertificateEntry("localhost", cert)
                Files.newOutputStream(ca).use { store(it, key.toCharArray()) }
            }
            // Only the isolated JVM test worker trusts this one-hour localhost certificate.
            val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(trusted) }
            SSLContext.setDefault(SSLContext.getInstance("TLS").apply { init(null, factory.trustManagers, null) })
            System.setProperty("javax.net.ssl.trustStore", ca.toString())
            System.setProperty("javax.net.ssl.trustStorePassword", key)
            val protocols = listOf(Protocol.SFTP, Protocol.FTP, Protocol.FTPS, Protocol.DAV, Protocol.DAVS)
            for ((i, kind) in protocols.withIndex()) {
                println("start $kind")
                val server = Server("localhost", args[i].toInt(), kind)
                val pin = if (kind == Protocol.SFTP) {
                    val identity = assertThrows(HostIdentity::class.java) {
                        Login(server, "fixture", "", key.toCharArray()).use { Network.list(it, kind.name, "") }
                    }
                    assertFalse(identity.changed)
                    val changed = assertThrows(HostIdentity::class.java) {
                        Login(server, "fixture", "", key.toCharArray(), "changed").use { Network.list(it, kind.name, "") }
                    }
                    assertTrue(changed.changed)
                    identity.fingerprint
                } else ""
                Login(server, "fixture", "", key.toCharArray(), pin).use { login ->
                    val dir = Network.list(login, kind.name, "").items.single()
                    assertEquals("样本", dir.name)
                    val item = Network.list(login, kind.name, dir.name).items.single { it.name == "read + 01.bin" }
                    assertEquals("read + 01.bin", item.name)
                    val remote = Remote(server, kind.name, child(dir.name, item.name))
                    Network.open(login, remote).use { input ->
                        val stamp = input.stamp()
                        assertEquals(item.size, stamp.size)
                        val sample = input.fingerprint(item.size, Control())
                        val bytes = ByteArray(item.size.toInt())
                        input.fill(0, bytes, bytes.size, Control())
                        assertEquals(args[5], sha256().digest(bytes).hex())
                        assertEquals(stamp, input.stamp())
                        assertEquals(sample, input.fingerprint(stamp.size, Control()))
                        println("$kind $sample bytes=" + stamp.size)
                    }
                    TransferChecks.exercise(login,File("../.local"),kind.name)
                    println("$kind bidirectional file and directory operations OK")
                }
            }
        } finally {
            SSLContext.setDefault(oldSSL)
            if (trustStore == null) System.clearProperty("javax.net.ssl.trustStore")
            else System.setProperty("javax.net.ssl.trustStore", trustStore)
            if (trustPassword == null) System.clearProperty("javax.net.ssl.trustStorePassword")
            else System.setProperty("javax.net.ssl.trustStorePassword", trustPassword)
            Files.deleteIfExists(ca)
            fixture.outputStream.close()
            if (!fixture.waitFor(5, TimeUnit.SECONDS)) fixture.destroyForcibly()
        }
    }
}
