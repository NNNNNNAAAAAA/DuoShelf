package cn.duoshelf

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
    fun test(args: Bundle, root: java.io.File, context: android.content.Context) {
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
                    if (kind == Protocol.FTP || kind == Protocol.FTPS) {
                        val interrupted = Remote(server,kind.name,child(dir.name,"short-once.bin"))
                        val output = java.io.ByteArrayOutputStream()
                        var total = 0
                        val proof = Network.open(login,interrupted).use {
                            it.digest(64123L,Control(),output) { n -> total += n }
                        }
                        check(total == 64123 && list(dir.name).any { it.name == "reopened.txt" })
                        val original = ByteArray(64123) { (it % 251).toByte() }
                        check(output.toByteArray().contentEquals(original))
                        check(proof.sha == sha256().digest(original).hex())
                        note("$kind early EOF: new connection, prefix comparison, unique output and digest passed")
                    }
                    if (kind != Protocol.DAVS) {
                        // This watcher uses the production trust store. The DAVS fixture uses its
                        // own per-test CA and is exercised separately through its injected client.
                        val book = Connections(context)
                        val profile = Profile(java.util.UUID.randomUUID().toString(), "临时目录", server, login.user, pin = pin)
                        book.remember(profile, login)
                        try {
                            val calls = java.util.concurrent.atomic.AtomicInteger()
                            val view = ViewerFile(item, remote = remote, profile = profile.id)
                            view.open(context, valid = { calls.incrementAndGet(); true }).use { fd ->
                                check(fd.statSize == item.size && calls.get() == 1)
                                val data = ByteArray(512)
                                check(android.system.Os.pread(fd.fileDescriptor, data, 0, data.size, 0) == data.size)
                                check(calls.get() > 1)
                            }
                            view.copy(item = item.copy(size = item.size + 1)).open(context).use { fd ->
                                check(fd.statSize == item.size + 1)
                                val error = runCatching {
                                    android.system.Os.pread(fd.fileDescriptor, ByteArray(64), 0, 64, 0)
                                }.exceptionOrNull()
                                check(error is android.system.ErrnoException && error.errno == android.system.OsConstants.EIO)
                            }
                            note("$kind proxy stat stayed local, first read checked the remote length")
                            val name = "arrival-" + java.util.UUID.randomUUID().toString().take(6)
                            val place = Place.Share(profile.id, kind.name, dir.name)
                            RemoteChanges(place,book).use { watch ->
                                check(watch.read().none { it.name == name })
                                remoteTree(login,kind.name).use { writer ->
                                    val path = dir.name + "/" + name
                                    val folder = kind != Protocol.DAV
                                    if (folder) writer.mkdir(path) else writer.write(path,4,{}) { it.write(byteArrayOf(1,2,3,4)) }
                                    check(watch.read().any { it.name == name && it.folder == folder })
                                    writer.remove(path,folder,null,Control())
                                    check(watch.read().none { it.name == name })
                                }
                            }
                            note("$kind reusable directory reader saw create and removal from second session")
                        } finally {
                            book.disconnect(profile.id,true)
                        }
                    }
                    TransferChecks.exercise(login,root,kind.name,dav)
                    note("$kind mixed remote file + folder AES ZIP, round trip and source listing passed")
                    note("$kind bidirectional file and directory operations passed")
                    note("$kind reviewed remote delete, metadata and untouched sibling passed")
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
