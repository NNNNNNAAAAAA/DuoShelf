package cn.duoshelf

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class TreeCopyTest : LocalizedTest() {
    @get:Rule val folder = TemporaryFolder()
    private val files by lazy { LocalFiles(listOf(Volume("fixture",folder.root.canonicalFile))) }
    private val disk by lazy { DiskTree(files) }
    private val src by lazy { folder.newFolder("源").canonicalFile }
    private val dst by lazy { folder.newFolder("目标").canonicalFile }
    private val data = ByteArray(700_013) { (it * 7).toByte() }
    private val input by lazy { File(src, "photo.bin").apply { writeBytes(data) } }
    private val target by lazy { File(dst, "photo.bin") }
    private val meter = Meter(Plan(1))
    private val control = Control()

    private fun pick(file: File) = Picked(file.portablePath, file.entry().item)
    private fun transfer(to: TransferTree = disk, move: Boolean = true, items: List<Picked> = listOf(pick(input)),
                         output: File = dst, source: TransferTree = disk): Progress {
        TreeCopy(source, to, control, meter).run(items, output.portablePath, move)
        return meter.view()
    }

    @Test fun oddTailAndZeroLengthTreeMovedIntoRecycleBinAfterVerification() {
        val album = File(src, "相册").apply { mkdir() }
        File(album, "空.txt").createNewFile()
        val p = transfer(items = listOf(pick(input), pick(album)))
        assertEquals(p.info, Phase.COMPLETE, p.phase)
        assertFalse(input.exists())
        assertFalse(album.exists())
        assertArrayEquals(data, target.readBytes())
        assertTrue(File(dst,"相册/空.txt").isFile)
        val bin = files.recycled()
        assertEquals(2, bin.size)
        assertArrayEquals(data, files.restore(bin.single { it.original == input }).readBytes())
    }

    @Test fun sameNameGetsSeparateCopy() {
        target.writeText("已存在")
        val p = transfer(move = false)
        assertEquals(p.info, Phase.COMPLETE, p.phase)
        assertEquals("已存在", target.readText())
        assertArrayEquals(data,File(dst,"photo (1).bin").readBytes())
        assertEquals(sha256().digest(data).hex(),p.hash)
    }

    @Test fun lateCollisionNeverReplacesDestination() {
        val to = object : TransferTree by disk {
            override fun rename(path: String, to: String, directory: Boolean) {
                target.writeText("arrived late")
                disk.rename(path,to,directory)
            }
        }
        assertEquals(Phase.FAILED,transfer(to).phase)
        assertEquals("arrived late",target.readText())
        assertArrayEquals(data,input.readBytes())
        assertEquals(1,dst.listFiles()!!.size)
    }

    @Test fun interruptedWriteCleansOnlyOwnTemp() {
        val untouched = File(dst, ".duoshelf-stage-unrelated").apply { writeText("keep") }
        val to = object : TransferTree by disk {
            override fun write(path: String, length: Long, created: () -> Unit, content: (OutputStream) -> Unit) {
                disk.write(path,length,created) { it.write(12); throw RemoteProblem("断开") }
            }
        }
        val p = transfer(to)
        assertEquals(Phase.FAILED,p.phase)
        assertEquals("keep",untouched.readText())
        assertArrayEquals(data,input.readBytes())
        assertEquals(1,dst.listFiles()!!.size)
    }

    @Test fun badBytesOfSameLengthCannotBePublished() {
        val to = object : TransferTree by disk {
            override fun write(path: String, length: Long, created: () -> Unit, content: (OutputStream) -> Unit) {
                disk.write(path, length, created, content)
                File(path).writeBytes(ByteArray(length.toInt()))
            }
        }
        val p = transfer(to)
        assertEquals(Phase.FAILED, p.phase)
        assertTrue(p.info.contains("校验失败"))
        assertTrue(dst.listFiles()!!.isEmpty())
        assertArrayEquals(data,input.readBytes())
    }

    @Test fun postRenameTamperPreventsSourceRemoval() {
        val to = object : TransferTree by disk {
            override fun rename(path: String, to: String, directory: Boolean) {
                disk.rename(path,to,directory)
                File(to).writeBytes(ByteArray(data.size))
            }
        }
        val p = transfer(to)
        assertEquals(Phase.FAILED,p.phase)
        assertArrayEquals(data,input.readBytes())
        assertTrue(files.recycled().isEmpty())
    }

    @Test fun changedOriginalSurvivesEvenWhenSizeAndTimeAreUnchanged() {
        val to = object : TransferTree by disk {
            override fun rename(path: String, to: String, directory: Boolean) {
                disk.rename(path,to,directory)
                val old = input.lastModified()
                input.writeBytes(ByteArray(data.size))
                input.setLastModified(old)
            }
        }
        val p = transfer(to)
        assertEquals(Phase.RETAINED,p.phase)
        assertArrayEquals(ByteArray(data.size),input.readBytes())
        assertArrayEquals(data,target.readBytes())
    }

    @Test fun neverMovesUnselectedNewEntries() {
        val album = File(src,"album").apply { mkdir() }
        File(album,"a").writeText("one")
        val child = File(album,"late")
        val to = object : TransferTree by disk {
            override fun rename(path: String, to: String, directory: Boolean) {
                disk.rename(path,to,directory)
                child.writeText("two")
            }
        }
        assertEquals(Phase.RETAINED,transfer(to,items=listOf(pick(album))).phase)
        assertEquals("two",child.readText())
        assertEquals("one",File(dst,"album/a").readText())
        assertFalse(File(dst,"album/late").exists())
    }

    @Test fun blocksDescendantsAndSamePlaceMove() {
        val sub = File(src,"sub").apply { mkdir() }
        assertEquals(Phase.FAILED,transfer(items=listOf(pick(src)),output=sub).phase)
        assertEquals(Phase.FAILED,transfer(output=src).phase)
        assertEquals(Phase.FAILED,transfer(items=listOf(pick(src),pick(input))).phase)
        assertArrayEquals(data,input.readBytes())
        assertTrue(dst.listFiles()!!.isEmpty())
    }

    @Test fun newSpecialEntryAbortsWholeTree() {
        val from = object : TransferTree by disk {
            override fun children(folder: String): List<Item> {
                val list = disk.children(folder)
                return if (folder == src.portablePath) list + Item("link",true,0,0,true) else list
            }
        }
        input
        assertEquals(Phase.FAILED,transfer(items=listOf(pick(src)),source=from).phase)
        assertTrue(dst.listFiles()!!.isEmpty())
        assertArrayEquals(data,input.readBytes())
    }

    @Test(timeout = 10000) fun pauseAndResumeDuringStream() {
        val held = CountDownLatch(1)
        val to = object : TransferTree by disk {
            override fun write(path: String, length: Long, created: () -> Unit, content: (OutputStream) -> Unit) {
                disk.write(path,length,created) {
                    control.toggleHold()
                    held.countDown()
                    content(it)
                }
            }
        }
        val t = thread(isDaemon=true) { transfer(to,move=false) }
        assertTrue(held.await(5,TimeUnit.SECONDS))
        assertTrue(t.isAlive && input.exists() && !target.exists())
        control.toggleHold()
        t.join(3000)
        assertEquals(Phase.COMPLETE,meter.view().phase)
        assertArrayEquals(data,target.readBytes())
    }

    @Test fun cancelBatchBeforeCommitLeavesAllOriginals() {
        val second = File(src,"second").apply { writeBytes(data) }
        var count = 0
        val to = object : TransferTree by disk {
            override fun write(path: String, length: Long, created: () -> Unit, content: (OutputStream) -> Unit) {
                if (++count == 2) control.stop(Stop.CANCEL)
                disk.write(path,length,created,content)
            }
        }
        assertEquals(Phase.CANCELLED,transfer(to,items=listOf(pick(input),pick(second))).phase)
        assertTrue(dst.listFiles()!!.isEmpty())
        assertArrayEquals(data,input.readBytes())
        assertArrayEquals(data,second.readBytes())
    }
}
