package cn.duoshelf

import android.content.Context
import android.net.Uri
import java.io.File
import java.util.UUID

/** Uses only app-internal storage; no change to device permissions is required. */
internal class DestinationChecks(private val context: Context, private val note: (String) -> Unit) {
    private fun digest(input: java.io.InputStream): String {
        val hash = sha256()
        val block = ByteArray(256*KIB)
        while (true) {
            val n = input.read(block)
            if (n <= 0) break
            hash.update(block,0,n)
        }
        return hash.digest().hex()
    }
    fun test(login: Login, remote: Remote, size: Long, expected: String) {
        val app = context.applicationContext as PrivateApp
        val root = File(context.filesDir, "qa-" + UUID.randomUUID()).canonicalFile
        check(root.mkdir())
        val folder = File(root,"资料").apply { check(mkdir()) }
        app.privateVolume = root
        val book = Connections(context)
        val profile = Profile(UUID.randomUUID().toString(),"临时服务器",login.server,login.user)
        val store = DownloadStore(context)
        try {
            book.remember(profile,login)
            val original = File(folder,remote.name).apply { writeText("keep") }
            val request = Request(login.duplicate(),remote,size,Plan(8,512*KIB),expected,false,profile.id,folder.path)
            TransferService.start(context,request)
            val job = checkNotNull(TransferService.current)
            val started = android.os.SystemClock.elapsedRealtime()
            while (job.running) {
                check(android.os.SystemClock.elapsedRealtime() - started < 150_000) { "Timed out: " + job.meter.view().phase }
                android.os.SystemClock.sleep(100)
            }
            TransferService.dismiss()
            val result = job.meter.view()
            check(result.phase == Phase.COMPLETE) { result.info }
            check(result.hash == expected && result.filename != original.name)
            val file = File(folder,result.filename)
            check(original.readText() == "keep")
            check(file.inputStream().use(::digest) == expected)
            check(store.load() == null)
            note("8 workers, bytes=$size SHA-256=$expected, chosen directory, collision and read back passed. Copy MB/s " +
                speed(result.average) + " full duration ms " + (android.os.SystemClock.elapsedRealtime() - started))

            val sentinel = Stamp(2048,0,0,0,0,"fixture")
            val old = store.create(remote,sentinel,"0".repeat(64),Plan(1),"",folder.path,profile.id)
            store.discard(old)
            val other = DownloadStore(context)
            val next = other.create(remote,sentinel,"1".repeat(64),Plan(4),"",folder.path,profile.id)
            check(runCatching { store.discard(old) }.isFailure)
            check(runCatching { store.save(old) }.isFailure)
            val saved = store.load()!!
            check(saved.uri == next.uri && saved.profileId == profile.id && saved.localFolder() == folder.path)
            check(File(requireNotNull(Uri.parse(next.uri).path)).exists())
            other.discard(next)
            check(store.load() == null && folder.listFiles()!!.size == 2)
            note("A stale window cannot delete or replace another window's checkpoint")

            val resolver = context.contentResolver
            val item = Item(file.name,false,file.length(),file.lastModified())
            val intent = OpenFiles.intent(context,item,file=file)
            val localUri = requireNotNull(intent.data)
            check(runCatching { resolver.openFileDescriptor(localUri,"rw")?.use {} }.isFailure)
            check(resolver.openInputStream(localUri)!!.use(::digest) == expected)
            val remoteUri = requireNotNull(OpenFiles.intent(context,item.copy(name=remote.name),
                remote=remote,profile=profile.id).data)
            resolver.openFileDescriptor(remoteUri,"r")!!.use { fd ->
                check(fd.statSize == size)
                val tail = ByteArray(517)
                val offset = size - tail.size
                check(android.system.Os.pread(fd.fileDescriptor,tail,0,tail.size,offset) == tail.size)
                file.inputStream().use { input ->
                    input.channel.position(offset)
                    val content = ByteArray(tail.size)
                    check(input.read(content) == tail.size && content.contentEquals(tail))
                }
            }
            note("Temporary viewer grants for local and remote files, read-only and seek verified")
        } finally {
            store.load()?.takeIf { it.profileId == profile.id }?.let { store.discard(it) }
            book.disconnect(profile.id,true)
            context.getSharedPreferences("connections",Context.MODE_PRIVATE).edit().commit()
            app.privateVolume = null
            check(root.parentFile == context.filesDir.canonicalFile && root.name.startsWith("qa-"))
            root.deleteRecursively()
        }
    }
}
