package cn.duoshelf

import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import okhttp3.OkHttpClient
import javax.net.ssl.X509TrustManager
import javax.net.ssl.SSLHandshakeException
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory

class ProtocolTest : LocalizedTest() {
    @Test(timeout = 120_000)
    fun loopback() {
        val python = File("../.local/protocol-test/Scripts/python.exe")
        assumeTrue("Set up optional protocol fixtures first", python.exists())
        val fixture = ProcessBuilder(python.absolutePath, "../qa/protocols.py")
            .redirectError(ProcessBuilder.Redirect.INHERIT).start()
        val key = UUID.randomUUID().toString()
        val oldSSL = SSLContext.getDefault()
        var localClient: OkHttpClient? = null
        try {
            fixture.outputStream.write((key + "\n").toByteArray())
            fixture.outputStream.flush()
            val args = fixture.inputStream.bufferedReader().readLine().split(" ")
            val cert = CertificateFactory.getInstance("X.509").generateCertificate(
                ByteArrayInputStream(Base64.getDecoder().decode(args[6])))
            val trusted = KeyStore.getInstance("PKCS12").apply {
                load(null, null)
                setCertificateEntry("localhost", cert)
            }
            // The production HTTP client may have been initialized by another test.
            // Trust this single fixture certificate only in a dedicated HTTPS client.
            val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(trusted) }
            val manager = factory.trustManagers.filterIsInstance<X509TrustManager>().single()
            val onlyLocal = SSLContext.getInstance("TLS").apply { init(null, arrayOf(manager), null) }
            val https = OkHttpClient.Builder().sslSocketFactory(onlyLocal.socketFactory, manager)
                .followRedirects(false).followSslRedirects(false).proxy(java.net.Proxy.NO_PROXY).build()
            localClient = https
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
                    if (kind == Protocol.DAVS) assertThrows(SSLHandshakeException::class.java) {
                        Network.list(login, kind.name, "")
                    }
                    val dav = if (kind == Protocol.DAVS) Dav(login, https) else null
                    // ProtectedFtp takes SSLContext.getDefault() in this isolated test worker.
                    if (kind == Protocol.FTPS) SSLContext.setDefault(onlyLocal)
                    fun list(path: String) = dav?.list("/" + path) ?: Network.list(login, kind.name, path).items
                    val dir = list("").single()
                    assertEquals("样本", dir.name)
                    val item = list(dir.name).single { it.name == "read + 01.bin" }
                    assertEquals("read + 01.bin", item.name)
                    val remote = Remote(server, kind.name, child(dir.name, item.name))
                    (dav?.reader("/" + dir.name + "/" + item.name) ?: Network.open(login, remote)).use { input ->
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
                    TransferChecks.exercise(login,File("../.local"),kind.name,dav)
                    if (kind == Protocol.FTPS) SSLContext.setDefault(oldSSL)
                    println("$kind bidirectional file and directory operations OK")
                }
            }
        } finally {
            SSLContext.setDefault(oldSSL)
            localClient?.connectionPool?.evictAll()
            fixture.outputStream.close()
            if (!fixture.waitFor(5, TimeUnit.SECONDS)) fixture.destroyForcibly()
        }
    }
}
