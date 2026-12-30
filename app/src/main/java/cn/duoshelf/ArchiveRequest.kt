package cn.duoshelf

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
    override val operation get() = if (extract) msg(R.string.extract) else msg(R.string.compress)
    override val name get() = if (extract) clip.name else outputName

    init {
        require(!clip.move && (!extract || clip.items.size == 1 && !clip.items.first().item.folder))
        require(password.isEmpty() || format.password)
        ArchiveNames.part(outputName)
    }

    private fun <T> withTree(control: Control, action: (TransferTree) -> T): T {
        require(clip.items.size <= ArchiveNames.MAX_ENTRIES) { msg(R.string.too_many_selected) }
        val paths = clip.items.mapTo(HashSet()) { it.path.lowercase() }
        require(paths.size == clip.items.size) { msg(R.string.duplicate_selection) }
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
                if (before != reader.stamp()) throw LocalFailure(msg(R.string.archive_changed))
                return contents
            }
        }
        // Random-access archive formats need a seekable input. Never cache in shared storage.
        require(pick.item.size in 0..ArchiveNames.space(cache)) { msg(R.string.archive_cache_full) }
        val copy = File.createTempFile("archive-", ".tmp", cache)
        try {
            meter?.begin(Progress(Phase.CHECKPOINT, pick.item.size, plan = plan, info = msg(R.string.archive_caching)))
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
        meter.begin(Progress(Phase.SCANNING, plan = plan, info = if (extract) msg(R.string.check_before_extract) else msg(R.string.check_before_compress)))
        val parent = files.checked(File(folder))
        if (clip.source.local && !extract) require(clip.items.none {
            it.item.folder && (parent.portablePath + "/").startsWith(it.path + "/", true)
        }) { msg(R.string.archive_inside_source) }
        if (!parent.isDirectory && !parent.mkdir()) throw LocalFailure(msg(R.string.destination_denied))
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
            meter.begin(copied.copy(phase = Phase.PUBLISHING, rate = 0.0, info = msg(R.string.saving)))
            files.checked(stage, false)
            val target = LocalFiles.unique(parent, outputName)
            Files.move(stage.toPath(), target.toPath())
            published = true
            meter.begin(copied.copy(phase = Phase.COMPLETE, total = copied.done, filename = target.name, detailCount = count,
                info = (if (extract) msg(R.string.extracted_count, count) else msg(R.string.compressed_count, count)) + "\n" + target.name, rate = 0.0))
        } finally {
            if (!published) removeStage(stage)
        }
    }

    private fun <T> protect(action: () -> T): T = try {
        action()
    } catch (e: Exception) {
        when (e) {
            is LocalFailure, is RemoteProblem, is Stopped, is ReadFailure, is IllegalArgumentException -> throw e
            is MemoryLimitException -> throw LocalFailure(msg(R.string.seven_memory), e)
            is PasswordRequiredException -> throw LocalFailure(msg(R.string.enter_archive_password), e)
            else -> throw LocalFailure(if (extract) msg(R.string.cannot_read_archive)
                else msg(R.string.compress_failed), e)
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
            throw LocalFailure(msg(R.string.cleanup_failed, stage.name), e)
        }
    }

    override fun close() {
        password.fill('\u0000')
        input?.close()
    }
}
