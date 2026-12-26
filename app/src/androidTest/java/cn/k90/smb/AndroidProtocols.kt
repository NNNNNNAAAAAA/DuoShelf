package cn.k90.smb

import android.os.Bundle
import okhttp3.OkHttpClient
import java.io.ByteArrayInputStream
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.util.Base64
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/** The certificate belongs only to the loopback server and lives for one test process. */
internal class AndroidProtocols(private val note: (String) -> Unit) {
    fun test(args: Bundle, root: java.io.File) {
        val ports = args.getString("ports")!!.split(",").map { it.toInt() }
        val token = args.getString("token")!!.toCharArray()
        args.remove("token")
        val expected = args.getString("digest")!!
        val direct = args.getString("emulatorLoopback") == "true"
        if (direct) check(android.os.Build.HARDWARE in setOf("ranchu","goldfish"))
        val cert = CertificateFactory.getInstance("X.509").generateCertificate(
            ByteArrayInputStream(Base64.getDecoder().decode(args.getString("cert"))))
        val trusted = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setCertificateEntry("localhost", cert)
        }
        val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(trusted) }
        val manager = factory.trustManagers.filterIsInstance<X509TrustManager>().single()
        val onlyLocal = SSLContext.getInstance("TLS").apply { init(null,arrayOf(manager),null) }
        val localClient = OkHttpClient.Builder().sslSocketFactory(onlyLocal.socketFactory, manager)
            .proxy(java.net.Proxy.NO_PROXY).followRedirects(false).followSslRedirects(false).build()
        val oldSSL = SSLContext.getDefault()
        val protocols = listOf(Protocol.SFTP,Protocol.FTP,Protocol.FTPS,Protocol.DAV,Protocol.DAVS)
        val failures = mutableListOf<Throwable>()
        try {
            for ((i, kind) in protocols.withIndex()) try {
                val server = Server(if (direct) "10.0.2.2" else "localhost",ports[i],kind)
                val pin = if (kind == Protocol.SFTP) {
                    fun rejected(pin: String) = runCatching {
                        Login(server,"fixture","",token.clone(),pin).use { Network.list(it,kind.name,"") }
                    }.exceptionOrNull() ?: error("SFTP accepted unexpected host key")
                    val identity = rejected("")
                    if (identity !is HostIdentity) throw identity
                    check(!identity.changed && (rejected("changed") as HostIdentity).changed)
                    identity.fingerprint
                } else ""
                Login(server,"fixture","",token.clone(),pin).use { login ->
                    if (kind == Protocol.DAVS || kind == Protocol.FTPS) {
                        val rejection = runCatching { Network.list(login,kind.name,"") }.exceptionOrNull()
                        check(generateSequence(rejection) { it.cause }.any { it is SSLException || it is java.security.cert.CertificateException }) {
                            "Expected untrusted certificate rejection, got " + rejection?.javaClass?.simpleName
                        }
                        note("$kind rejected untrusted certificate")
                    }
                    val dav = if (kind == Protocol.DAVS) Dav(login,localClient) else null
                    if (kind == Protocol.FTPS) SSLContext.setDefault(onlyLocal)
                    fun list(path: String) = dav?.list("/" + path) ?: Network.list(login,kind.name,path).items
                    val dir = list("").single()
                    check(dir.name == "样本" && dir.folder)
                    val item = list(dir.name).single { it.name == "read + 01.bin" }
                    check(item.name == "read + 01.bin" && !item.folder)
                    val remote = Remote(server,kind.name,child(dir.name,item.name))
                    (dav?.reader("/" + dir.name + "/" + item.name) ?: Network.open(login,remote)).use { input ->
                        val stamp = input.stamp()
                        check(item.size == stamp.size)
                        val sample = input.fingerprint(item.size,Control())
                        val bytes = ByteArray(item.size.toInt())
                        input.fill(0,bytes,bytes.size,Control())
                        check(sha256().digest(bytes).hex() == expected)
                        check(stamp == input.stamp())
                        check(input.fingerprint(item.size,Control()) == sample)
                        note("$kind listing, seeks and SHA-256 passed, bytes=" + stamp.size)
                    }
                    TransferChecks.exercise(login,root,kind.name,dav)
                    note("$kind bidirectional file and directory operations passed")
                }
            } catch (e: Throwable) {
                failures.add(e)
                note(kind.name + " failed " + e.stackTraceToString().take(2100))
            } finally { SSLContext.setDefault(oldSSL) }
        } finally {
            token.fill('\u0000')
            localClient.connectionPool.evictAll()
        }
        failures.firstOrNull()?.let { throw it }
    }
}
