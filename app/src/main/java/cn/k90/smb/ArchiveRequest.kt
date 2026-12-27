package cn.k90.smb

import org.apache.commons.compress.MemoryLimitException
import org.apache.commons.compress.PasswordRequiredException
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

internal class ArchiveRequest(
    override val clip: FileClip,
    override val folder: String,
    private val files: LocalFiles,
    private val input: Login?,
    private val cache: File,
    val format: ArchiveFormat,
    val extract: Boolean,
    private val outputName: String,
    private val password: CharArray,
    private val legacyChinese: Boolean = false
) : BatchRequest {
    override val destination = Storage()
    override val operation get() = if (extract) "解压" else "压缩"
    override val name get() = if (extract) clip.name else outputName

    init {
        require(!clip.move && (!extract || clip.items.size == 1 && !clip.items.first().item.folder))
        require(password.isEmpty() || format.password)
        ArchiveNames.part(outputName)
    }

    private fun <T> withTree(control: Control, action: (TransferTree) -> T): T {
        require(clip.items.size <= ArchiveNames.MAX_ENTRIES) { "选择的项目过多" }
        val paths = clip.items.mapTo(HashSet()) { it.path.lowercase() }
        require(paths.size == clip.items.size) { "不能重复选择同一项目" }
        control.check()
        if (clip.source.local) clip.items.forEach {
            val file = files.checked(File(it.path), false)
            if (it.item.fileId != 0L) it.item.checkLocal(file)
        }
        return clip.source.tree(files, input).use { tree ->
            tree.validatePicks(clip.items, paths, control)
            action(tree)
        }
    }

    private fun inspect(tree: TransferTree, control: Control, meter: Meter?, output: File?): ArchiveListing {
        val pick = clip.items.single()
        fun read(file: File) = ArchiveReader(file, format, password, legacyChinese, control, meter).read(output)
        if (clip.source.local) {
            val file = files.checked(File(pick.path), false)
            tree.reader(pick.path).use { reader ->
                val before = reader.stamp()
                val contents = read(file)
                if (before != reader.stamp()) throw LocalFailure("压缩包已变化，请重新选择")
                return contents
            }
        }
        // Random-access archive formats need a seekable input. Never cache in shared storage.
        require(pick.item.size in 0..ArchiveNames.space(cache)) { "本机缓存空间不足，无法读取远程压缩包" }
        val copy = File.createTempFile("archive-", ".tmp", cache)
        try {
            meter?.begin(Progress(Phase.CHECKPOINT, pick.item.size, plan = plan, info = "正在读取远程压缩包到应用缓存"))
            tree.reader(pick.path).use { reader ->
                copy.outputStream().use { out -> reader.digest(pick.item.size, control, out) { meter?.add(it) } }
            }
            return read(copy)
        } finally {
            copy.delete()
        }
    }

    fun list(control: Control): ArchiveListing = protect {
        require(extract)
        withTree(control) { inspect(it, control, null, null) }
    }

    override fun run(control: Control, meter: Meter) = protect {
        meter.begin(Progress(Phase.SCANNING, plan = plan, info = operation + "前检查"))
        val parent = files.checked(File(folder))
        if (clip.source.local && !extract) require(clip.items.none {
            it.item.folder && (parent.portablePath + "/").startsWith(it.path + "/", true)
        }) { "压缩包不能保存在所选文件夹内部" }
        if (!parent.isDirectory && !parent.mkdir()) throw LocalFailure("无法打开目标目录，请检查存储权限")
        val prefix = ".duoshelf-stage-"
        val stage = if (extract) Files.createTempDirectory(parent.toPath(), prefix).toFile()
            else Files.createTempFile(parent.toPath(), prefix, ".part").toFile()
        var published = false
        try {
            val count = withTree(control) { tree ->
                if (extract) inspect(tree, control, meter, stage).count
                else {
                    ArchiveWriter(control, meter).write(tree, clip.items, stage, format, password)
                    clip.items.size
                }
            }
            control.check()
            val copied = meter.view()
            meter.begin(copied.copy(phase = Phase.PUBLISHING, rate = 0.0, info = "正在保存"))
            files.checked(stage, false)
            val target = LocalFiles.unique(parent, outputName)
            Files.move(stage.toPath(), target.toPath())
            published = true
            meter.begin(copied.copy(phase = Phase.COMPLETE, total = copied.done, filename = target.name,
                info = "已" + operation + " " + count + " 个项目\n" + target.name, rate = 0.0))
        } finally {
            if (!published) removeStage(stage)
        }
    }

    private fun <T> protect(action: () -> T): T = try {
        action()
    } catch (e: Exception) {
        when (e) {
            is LocalFailure, is RemoteProblem, is Stopped, is ReadFailure, is IllegalArgumentException -> throw e
            is MemoryLimitException -> throw LocalFailure("7z 所需内存过大，请使用其他应用打开", e)
            is PasswordRequiredException -> throw LocalFailure("请输入压缩包密码", e)
            else -> throw LocalFailure(if (extract) "无法读取压缩包，请检查密码、格式、完整性和本机空间"
                else "压缩失败，请检查可用空间、访问权限和源文件", e)
        }
    }

    private fun removeStage(stage: File) {
        // Default walkFileTree never follows symbolic links, including a replaced root.
        try {
            Files.walkFileTree(stage.toPath(), object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    Files.delete(file)
                    return FileVisitResult.CONTINUE
                }
                override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                    if (exc != null) throw exc
                    Files.delete(dir)
                    return FileVisitResult.CONTINUE
                }
            })
        } catch (e: IOException) {
            throw LocalFailure("未能清理临时项目，请检查目标目录中的 " + stage.name, e)
        }
    }

    override fun close() {
        password.fill('\u0000')
        input?.close()
    }
}
