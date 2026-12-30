package cn.duoshelf

import java.io.File
import java.nio.file.Files
import java.util.UUID

/** QA variant only. Refuse to run transfer checks against any real account or host. */
internal object TransferChecks {
    /** Always called inside exercise after validating the fixture host, account and share. */
    private fun checkDeletion(login: Login, share: String, base: String, tree: DeleteTree, dav: Dav?, suffix: String) {
        val web = login.server.protocol in listOf(Protocol.DAV, Protocol.DAVS)
        fun list() = dav?.list(base) ?: Network.list(login, share, base.removePrefix("/")).items
        val before = list().associateBy { it.name }
        val path = base + "/删除 + " + suffix + ".bin"
        val folder = base + "/测试子目录 " + suffix
        val data = byteArrayOf(5, 6, 7)
        tree.write(path, data.size.toLong(), {}) { it.write(data) }
        if (!web) {
            tree.mkdir(folder)
            tree.write(folder + "/内层.txt", 3, {}) { it.write(data) }
        }
        val selected = list().filter { it.name == path.leaf() || it.name == folder.leaf() }
        check(selected.size == if (web) 1 else 2)
        if (web) {
            val current = selected.single()
            for (bad in listOf("", "W/\"weak\"", "\"another-version\"")) {
                val stale = current.copy(etag = bad)
                val failure = runCatching { tree.deleteOne(Picked(path, stale), {}) }.exceptionOrNull()
                check(failure is RemoteProblem)
                check(list().single { it.name == current.name } == current)
            }
            val dir = list().first { it.folder }
            check(runCatching { RemoteDelete.inspect(tree, base, listOf(dir)) }.exceptionOrNull() is RemoteProblem)
        }
        val plan = RemoteDelete.inspect(tree, base, selected)
        check(plan.total == if (web) 1 else 3)
        (if (dav != null) DavTree(login, share, dav) else remoteTree(login, share)).use { next ->
            plan.execute(next)
        }
        check(list().associateBy { it.name } == before)
    }

    fun exercise(login: Login, privateRoot: File, share: String, dav: Dav? = null) {
        val emulator = login.server.host == "10.0.2.2" && android.os.Build.HARDWARE in setOf("ranchu","goldfish")
        require((emulator || login.server.host in listOf("localhost", "127.0.0.1")) && login.user == "fixture")
        require(if (login.server.protocol == Protocol.SMB) share == "scratch" else share == login.server.protocol.name)
        val home = Files.createTempDirectory(privateRoot.toPath(), "duoshelf-io-").toFile().canonicalFile
        try {
            val src = File(home,"源").also { check(it.mkdir()) }
            val dst = File(home,"收件箱").also { check(it.mkdir()) }
            val unique = UUID.randomUUID().toString().take(8)
            val name = "照片 + " + unique + ".bin"
            val directory = "相册 " + unique
            val sub = File(src, directory).also { check(it.mkdir()) }
            val bytes = ByteArray(640 * KIB + 37) { (it * 199 + 17).toByte() }
            val one = File(src,name).apply { writeBytes(bytes) }
            File(sub, "空白.txt").writeBytes(byteArrayOf())
            File(sub, "notes.txt").writeText("跨设备复制和剪切")
            val local = DiskTree(LocalFiles(listOf(Volume("test",home))))
            fun run(from: TransferTree, to: TransferTree, folder: String, names: List<String>, out: String,
                    move: Boolean, retained: Boolean = false) {
                val list = from.children(folder)
                val items = names.map { name ->
                    Picked(joinPath(folder, name),list.single { it.name == name })
                }
                val meter = Meter(Plan(1))
                val engine = TreeCopy(from, to, Control(), meter)
                engine.run(items, out, move)
                val result = meter.view()
                check(result.phase == if (retained) Phase.RETAINED else Phase.COMPLETE) {
                    login.server.protocol.toString() + " " + names + " → " + out + " " + result.info +
                        " " + (engine.failure?.stackTraceToString()?.take(3600) ?: "")
                }
            }

            (if (dav != null) DavTree(login, share, dav) else remoteTree(login, share)).use { remote ->
                val base = if (login.server.protocol == Protocol.SMB) "" else "/样本"
                run(local, remote, src.portablePath, listOf(name,directory), base, false)
                check(one.readBytes().contentEquals(bytes))
                val uploaded = joinPath(base, name)
                check(remote.reader(uploaded).use { it.digest(bytes.size.toLong(), Control()).sha } == sha256().digest(bytes).hex())
                // Use the same mixed selection on every protocol, including the isolated TLS client.
                val original = remote.children(base).associateBy { it.name }
                val mixed = listOf(name, directory).map { Picked(joinPath(base, it), original.getValue(it)) }
                val zip = File(home, "混选.zip")
                val restored = File(home, "还原").also { check(it.mkdir()) }
                val control = Control()
                val key = UUID.randomUUID().toString().toCharArray()
                try {
                    ArchiveWriter(control, Meter(Plan(1))).write(remote, mixed, zip, ArchiveFormat.ZIP, key)
                    val archive = ArchiveReader(zip, ArchiveFormat.ZIP, key, false, control).read(restored)
                    check(archive.locked && archive.count == 4)
                    check(File(restored, name).readBytes().contentEquals(bytes))
                    check(File(restored, "$directory/空白.txt").readBytes().isEmpty())
                    check(File(restored, "$directory/notes.txt").readText() == "跨设备复制和剪切")
                    check(remote.children(base).associateBy { it.name } == original)
                } finally { key.fill('\u0000') }
                checkDeletion(login, share, base, remote, dav, unique)
                if (login.server.protocol == Protocol.SMB) {
                    remote.mkdir("/中转")
                    run(remote,remote,base,listOf(name),"/中转",true)
                    check(remote.children(base).none { it.name == name })
                    run(remote,remote,"/中转",listOf(name),base,true)
                    remote.remove("/中转",true,null,Control())
                }
                // A fresh copy cannot replace the first one.
                one.writeBytes(bytes.copyOf(17))
                run(local, remote, src.portablePath, listOf(name), base, true)
                check(!one.exists())
                val renamed = name.removeSuffix(".bin") + " (1).bin"
                check(remote.children(base).single { it.name == renamed }.size == 17L)
                check(remote.children(base).single { it.name == name }.size == bytes.size.toLong())
                run(remote, local, base, listOf(name,renamed,directory), dst.portablePath, true,
                    login.server.protocol == Protocol.DAV || login.server.protocol == Protocol.DAVS)
                check(File(dst,name).readBytes().contentEquals(bytes))
                check(File(dst,renamed).readBytes().contentEquals(bytes.copyOf(17)))
                check(File(File(dst,directory),"空白.txt").isFile)
                check(File(File(dst,directory),"notes.txt").readText() == "跨设备复制和剪切")
                if (login.server.protocol in setOf(Protocol.FTP, Protocol.FTPS)) {
                    // Simulate cancellation after STOR. Cleanup must not interpret a late
                    // transfer reply as the response to the delete command.
                    val temp = joinPath(base, ".duoshelf-stage-" + UUID.randomUUID())
                    val failure = java.io.IOException("QA stopped")
                    var created = false
                    val error = runCatching {
                        remote.write(temp, bytes.size.toLong(), { created = true }) { out ->
                            out.write(bytes, 0, 1024)
                            throw failure
                        }
                    }.exceptionOrNull()
                    check(error === failure && created)
                    remote.remove(temp, false, null, Control())
                }
                val remaining = remote.children(base)
                check(remaining.none { it.name == name || it.name == renamed || it.name.startsWith(".duoshelf-stage-") })
                if (login.server.protocol in setOf(Protocol.DAV,Protocol.DAVS)) {
                    check(remote.children(joinPath(base,directory)).isEmpty())
                } else check(remaining.none { it.name == directory })
            }
        } finally {
            check(home.parentFile == privateRoot.canonicalFile && home.name.startsWith("duoshelf-io-"))
            check(home.deleteRecursively())
        }
    }
}
