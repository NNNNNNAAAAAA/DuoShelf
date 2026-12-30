package cn.duoshelf

import android.app.Activity
import android.app.Instrumentation
import android.content.ContentUris
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Separate .qa application only. Uses a one-run synthetic account via adb reverse. */
class DeviceChecks : Instrumentation() {
    private lateinit var args: Bundle
    private val summary = mutableListOf<String>()
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        args = arguments ?: Bundle()
        start()
    }
    private fun note(line: String) {
        summary.add(line)
        sendStatus(1, Bundle().apply { putString("stream", "\n$line\n") })
    }

    /** Positive upgrade and negative identity/rollback checks, without installing a test build. */
    @android.annotation.TargetApi(28)
    private fun releaseChecks(online: Boolean) {
        val ctx = targetContext
        val cache = ctx.cacheDir
        val manifest = java.io.File(cache,"duoshelf-candidate.json")
        val file = java.io.File(cache,"duoshelf-candidate.apk")
        try {
            val release = if (online) ReleaseClient.latest() else Release.parse(manifest.readText())
            check(Release.parse(release.json()) == release)
            if (online) ReleaseClient.download(release,file) {}
            check(ReleaseClient.matches(file,release))
            fun archive() = ctx.packageManager.getPackageArchiveInfo(
                file.path,android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES)!!
            val info = archive()
            check(info.packageName == Release.PACKAGE && info.buildNumber() == release.code.toLong())
            check(info.packageName == "cn.duoshelf" && ctx.packageName == "cn.duoshelf.qa")
            check(runCatching { Release.parse(release.json().replace("cn.duoshelf", "cn.k90.smb")) }.isFailure)
            check(info.versionName == release.name)
            val source = if (online) "GitHub" else "Local"
            note("$source release " + release.name + " bytes=" + file.length() + " digest=" + release.digest)
            val signer = info.signingInfo!!.apkContentsSigners.single()
            val certificate = sha256().digest(signer.toByteArray()).hex()
            args.getString("expectedSigner")?.let { check(certificate.equals(it,true)) }
            note("Release signer=$certificate")
            val app = object: android.content.ContextWrapper(ctx) {
                override fun getPackageName() = info.packageName
            }
            // Simulate an older installation with the same signing identity.
            val older = archive().apply { longVersionCode = release.code - 1L }
            ApkTrust.verify(app,file,release,older)
            check(runCatching { ApkTrust.verify(app,file,release,info) }.isFailure)
            val future = archive().apply { longVersionCode = release.code + 1L }
            check(runCatching { ApkTrust.verify(app,file,release,future) }.isFailure)
            val different = ApkTrust.installed(ctx).apply {
                packageName = info.packageName
                longVersionCode = release.code - 1L
            }
            check(runCatching { ApkTrust.verify(app,file,release,different) }.isFailure)
            check(runCatching { ApkTrust.verify(ctx,file,release,older) }.isFailure)
            note("Accepted matching upgrade, refused same version, downgrade, mismatched signer and package")
        } finally {
            file.delete()
            manifest.delete()
        }
    }

    override fun onStart() {
        val result = Bundle()
        try {
            check(targetContext.packageName == "cn.duoshelf.qa")
            if (args.getString("mode") in setOf("large","playback","protocols","release","artifact"))
                targetContext.startForegroundService(android.content.Intent(targetContext, VerificationService::class.java))
            val watch = Thread({
                android.os.SystemClock.sleep(12000)
                val threads = Thread.getAllStackTraces().filter { item ->
                    item.value.any { it.className.startsWith("cn.duoshelf.") || it.className.startsWith("com.hierynomus.") }
                }
                java.io.File(targetContext.filesDir,"test-frames.txt").writeText(threads.entries.joinToString("\n") {
                    (thread, trace) -> thread.name + " " + thread.state + "\n" + trace.take(16).joinToString("\n")
                })
            },"qa-watchdog")
            watch.isDaemon = true
            watch.start()
            if (args.getString("mode") in setOf("release","artifact")) {
                releaseChecks(args.getString("mode") == "release")
                result.putString("stream", "\nDUOSHELF_QA_PASS\n")
                targetContext.stopService(android.content.Intent(targetContext, VerificationService::class.java))
                finish(Activity.RESULT_OK, result)
                return
            }
            if (args.getString("mode") == "languages") {
                check(android.os.Build.VERSION.SDK_INT >= 29)
                LanguageChecks(this, ::note).run()
                result.putString("stream", "\nDUOSHELF_QA_PASS\n")
                finish(Activity.RESULT_OK, result)
                return
            }
            if (args.getString("mode") == "recover") {
                recoverFixtures(targetContext)
                result.putString("stream", "\nDUOSHELF_QA_PASS\n")
                targetContext.stopService(android.content.Intent(targetContext, VerificationService::class.java))
                finish(Activity.RESULT_OK, result)
                return
            }
            if (args.getString("mode") == "protocols") {
                AndroidProtocols(::note).test(args,targetContext.cacheDir,targetContext)
                result.putString("stream", "\nDUOSHELF_QA_PASS\n")
                targetContext.stopService(android.content.Intent(targetContext, VerificationService::class.java))
                finish(Activity.RESULT_OK, result)
                return
            }
            val emulator = args.getString("emulatorLoopback") == "true"
            if (emulator) check(android.os.Build.HARDWARE in setOf("ranchu","goldfish"))
            val server = Server(if (emulator) "10.0.2.2" else "127.0.0.1", args.getString("port")!!.toInt())
            val secret = args.getString("token")!!.toCharArray()
            args.remove("token")
            Login(server, "fixture", "", secret).use { login ->
                when (args.getString("mode")) {
                    "window" -> {
                        check(emulator)
                        PlaybackChecks(targetContext, ::note).window(this, login, ::note)
                    }
                    "vlc", "next", "chooser" -> {
                        check(emulator)
                        PlaybackChecks(targetContext, ::note).play(this, login, checkNotNull(args.getString("mode")))
                    }
                    "playback" -> PlaybackChecks(targetContext, ::note).run(login)
                    "paste" -> PasteFlowChecks(this, ::note).run(login)
                    "content" -> PasteFlowChecks(this, ::note).run(login, content = true)
                    "reader" -> PasteFlowChecks(this, ::note).run(login, readers = true)
                    "ui", "tv" -> LayoutChecks(this, ::note).test(login, args.getString("mode") == "tv")
                    "large" -> {
                        recoverFixtures(targetContext)
                        val sample = Smb.list(login,"sample","").items.first { it.name == "DuoShelf-speed.bin" }
                        val remote = Remote(login.server,"sample",sample.name)
                        DestinationChecks(targetContext,::note).test(login,remote,sample.size,
                            "ca065d52f9c15f44a61dc0a2abfa6bc95ca729a46e1c94d673f6b09889000c0f")
                    }
                    "destination" -> {
                        recoverFixtures(targetContext)
                        val sample = Smb.list(login,"sample","资料").items.single()
                        val remote = Remote(login.server,"sample",child("资料",sample.name))
                        DestinationChecks(targetContext,::note).test(login,remote,sample.size,
                            "ba5648f8a9fd25fc6f20d673ff8416fdeecd83cd41d538d3ba2299f4e7aed362")
                    }
                    else -> test(login)
                }
            }
            result.putString("stream", "\nDUOSHELF_QA_PASS\n")
            targetContext.stopService(android.content.Intent(targetContext, VerificationService::class.java))
            finish(Activity.RESULT_OK, result)
        } catch (e: Throwable) {
            val errors = generateSequence(e) { it.cause }.take(8).joinToString("\n") {
                it.javaClass.name + " " + it.message.orEmpty().take(520) + "\n" +
                    it.stackTrace.take(7).joinToString("\n")
            }
            if (args.getString("mode") == "paste") java.io.File(targetContext.filesDir,"paste-report.txt")
                .writeText(summary.joinToString("\n") + "\n" + errors)
            result.putString("stream", "\nDUOSHELF_QA_FAILED\n$errors\n")
            targetContext.stopService(android.content.Intent(targetContext, VerificationService::class.java))
            finish(Activity.RESULT_CANCELED, result)
        }
    }

    private fun checkMount(login: Login) {
        val ctx = targetContext
        val book = Connections(ctx)
        val account = Profile(UUID.randomUUID().toString(), "DuoShelf-fixture", login.server, login.user, saved = true)
        val service = ctx.contentResolver
        val authority = ctx.packageName + ".documents"
        try {
            book.remember(account, login)
            book.releaseSession(account.id)
            val mount = book.mount(account, "sample", "")
            val roots = android.provider.DocumentsContract.buildRootsUri(authority)
            val rootId = service.query(roots, arrayOf("document_id"), null, null, null)!!.use {
                check(it.moveToFirst())
                it.getString(0)
            }
            check(DocumentKey.decode(rootId).mount == mount.id)
            val children = android.provider.DocumentsContract.buildChildDocumentsUri(authority, rootId)
            val fileId = service.query(children, arrayOf("document_id","_display_name"), null, null, null)!!.use {
                var id = ""
                while (it.moveToNext()) { if (it.getString(1) == "DuoShelf-large.bin") id = it.getString(0) }
                id
            }
            check(fileId.isNotBlank())
            val document = android.provider.DocumentsContract.buildDocumentUri(authority, fileId)
            check(runCatching { service.openFileDescriptor(document, "rw")?.use {} }.isFailure)
            service.openFileDescriptor(document, "r")!!.use { pfd ->
                val base = 1L shl 32
                check(pfd.statSize == base + 11003) { "proxy reported " + pfd.statSize }
                val bytes = ByteArray(4096)
                for (offset in listOf(base + 22, 7003L, 10L, base - 123)) {
                    check(android.system.Os.pread(pfd.fileDescriptor, bytes, 0, bytes.size, offset) == bytes.size)
                    for (i in bytes.indices) {
                        val k = ((offset + i) % 1048583).toInt()
                        check(bytes[i] == (k * 37 + (k shr 7) + (k shr 14) * 29).toByte())
                    }
                }
            }
            book.unmount(mount.id)
            check(runCatching { service.openFileDescriptor(document,"r")?.use {} }.isFailure)
            note("Keystore + SAF roots, read-only open, seek across 4GiB, unmount passed")
        } finally {
            book.disconnect(account.id, remove = true)
        }
    }

    private fun test(login: Login) {
        val store = DownloadStore(targetContext)
        val server = login.server
        val resolver = targetContext.contentResolver
        recoverFixtures(targetContext)
        val listing = Smb.list(login, "sample", "")
        check(listing.items.any { it.name == "资料" && it.folder })
        val sample = Smb.list(login, "sample", "资料").items.single()
        check(sample.size == 24L * MIB + 137)
        check(Smb.list(login, "", "").items.any { it.name == "sample" })
        note("Android " + android.os.Build.VERSION.SDK_INT + "  " + listing.protocol + "  登录/共享/中文目录通过")
        val remote = Remote(server, "sample", "资料\\" + sample.name)
        Smb.open(login, remote.copy(path = "DuoShelf-large.bin")).use { reader ->
            val start = 1L shl 32
            val tail = ByteArray(11003)
            check(reader.stamp().size == start + tail.size)
            reader.fill(start, tail, tail.size, Control())
            for (i in tail.indices) {
                val k = ((start + i) % 1048583).toInt()
                check(tail[i] == (k * 37 + (k shr 7) + (k shr 14) * 29).toByte())
            }
            note("SMB offset 4294967296 + 11003 passed, read ceiling=" + reader.maxRead)
        }
        TransferChecks.exercise(login,targetContext.cacheDir,"scratch")
        note("SMB upload, directory, collision, verified move and SHA-256 passed")
        checkMount(login)
        val owned = mutableListOf<Uri>()
        try {
            val control = Control()
            val testName = "DuoShelf-check-" + UUID.randomUUID().toString().take(8) + ".bin"
            val expected = "ba5648f8a9fd25fc6f20d673ff8416fdeecd83cd41d538d3ba2299f4e7aed362"
            val named = remote.copy(path = testName)
            val stamp: Stamp
            val fingerprint: String
            Smb.open(login, remote).use {
                stamp = it.stamp()
                fingerprint = it.fingerprint(stamp.size, control)
            }
            // Publish a distinct sentinel with the same requested name first.
            val sentinel = store.create(named, stamp.copy(size = 4), fingerprint, Plan(), "")
            owned.add(Uri.parse(sentinel.uri))
            store.open(sentinel).use { output ->
                output.write(0L, byteArrayOf(9,8,7,6),4)
                output.sync()
            }
            val first = store.publish(sentinel)
            check(first == testName) { "Unexpected name $first" }
            val rec = store.create(remote, stamp, fingerprint, Plan(1), expected)
            owned.add(Uri.parse(rec.uri))
            Smb.open(login, remote).use { input ->
                store.open(rec).use { output ->
                    val engine = TransferEngine(rec, output, control, store::save)
                    var written = 0
                    try {
                        engine.transfer(listOf(input)) {
                            written += it
                            if (written >= PART + 256 * KIB) control.stop(Stop.PAUSE)
                        }
                        error("should have paused")
                    } catch (_: Stopped) {
                        check(rec.completed() == PART.toLong())
                    }
                }
            }
            val saved = DownloadStore(targetContext).load()!!.copy(plan = Plan(8, MIB))
            check(saved.completed() == PART.toLong())
            note("MediaStore paused at " + saved.completed() + " durable bytes")
            val resume = Control()
            Sources { Smb.open(login, remote) }.use { sources ->
                val readers = sources.obtain(8, resume)
                store.open(saved).use { output ->
                    val engine = TransferEngine(saved, output, resume, store::save)
                    engine.verify(false)
                    val began = System.nanoTime()
                    engine.transfer(readers)
                    val dt = System.nanoTime() - began
                    val hash = engine.verify(true)
                    check(hash == expected)
                    note("resumed with 8 workers SHA-256=" + hash + " elapsed-ms=" + TimeUnit.NANOSECONDS.toMillis(dt))
                }
            }
            val second = store.publish(saved.copy(remote = named))
            check(second != first) { "collision failed" }
            check(resolver.openInputStream(owned[0])!!.use { it.readBytes() }.contentEquals(byteArrayOf(9,8,7,6)))
            val digest = sha256()
            resolver.openInputStream(owned[1])!!.use { input ->
                val data = ByteArray(128 * KIB)
                while (true) {
                    val n = input.read(data)
                    if (n <= 0) break
                    digest.update(data, 0, n)
                }
            }
            check(digest.digest().hex() == expected)
            note("Both names unique, sentinel intact, final published bytes match")
            check(store.load() == null)
            val cancel = store.create(remote, stamp, fingerprint, Plan(), "")
            store.discard(cancel)
            check(store.load() == null)
            check(resolver.query(Uri.parse(cancel.uri), arrayOf(MediaStore.MediaColumns._ID), null, null, null)
                ?.use { !it.moveToFirst() } != false)
            note("Cancel removed only the test pending entry")
        } finally {
            val current = store.load()
            if (current != null) runCatching { store.discard(current) }
            for (uri in owned) {
                val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                check(ContentUris.withAppendedId(collection, ContentUris.parseId(uri)) == uri)
                val mine = resolver.query(uri, arrayOf(MediaStore.MediaColumns.OWNER_PACKAGE_NAME), null, null, null)
                    ?.use { it.moveToFirst() && it.getString(0) == targetContext.packageName } == true
                if (mine) check(resolver.delete(uri, null, null) == 1)
            }
        }
    }
}
