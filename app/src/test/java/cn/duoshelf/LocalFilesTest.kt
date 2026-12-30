package cn.duoshelf

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.UUID

class LocalFilesTest : LocalizedTest() {
    @get:Rule val folder = TemporaryFolder()

    @Test fun copyRenameMoveTrashAndRestoreWithoutOverwrite() {
        val root = folder.root
        val fs = LocalFiles(listOf(Volume("one", root)))
        val dir = fs.mkdir(root, "音乐")
        val file = File(dir, "test.flac").apply { writeText("original") }
        val copy = fs.paste(listOf(file), dir, false).single()
        assertEquals("test (1).flac", copy.name)
        assertThrows(LocalFailure::class.java) { fs.rename(copy, file.name) }
        assertEquals("original", file.readText())
        val other = fs.rename(copy, "文件.flac")
        val dest = fs.paste(listOf(other), root, true).single()
        assertTrue(dest.isFile)
        assertFalse(other.exists())
        val removed = fs.trash(dir)
        assertFalse(file.exists())
        assertEquals(1, fs.recycled().size)
        fs.mkdir(root, "音乐")
        val restored = fs.restore(removed)
        assertEquals("音乐 (1)", restored.name)
        assertEquals("original", File(restored, file.name).readText())
        assertTrue(fs.recycled().isEmpty())
        val bin = fs.trash(restored)
        fs.erase(bin)
        assertFalse(bin.entry.exists())
        assertTrue(dest.isFile)
    }

    @Test fun rejectEscapesAndRecursiveCopy() {
        val root = folder.root
        val fs = LocalFiles(listOf(Volume("one", root)))
        val src = fs.mkdir(root, "source")
        val dest = fs.mkdir(src, "nested")
        assertThrows(LocalFailure::class.java) { fs.paste(listOf(src), dest, false) }
        assertThrows(LocalFailure::class.java) { fs.trash(root) }
        assertThrows(LocalFailure::class.java) { fs.checked(File(root, "../escape")) }
        assertThrows(LocalFailure::class.java) { fs.checked(File(root, "Android/data/private")) }
        assertThrows(IllegalArgumentException::class.java) { fs.mkdir(root, "a/b") }
        assertThrows(IllegalArgumentException::class.java) { fs.mkdir(root, "..") }
        assertThrows(IllegalArgumentException::class.java) { fs.mkdir(root, LocalFiles.TRASH) }
    }

    @Test fun cancelledCopyLeavesSourceAndNoPartialFile() {
        val root = folder.root
        val fs = LocalFiles(listOf(Volume("one", root)))
        val target = fs.mkdir(root, "dest")
        val file = File(root, "input.bin").apply { writeBytes(ByteArray(MIB)) }
        assertThrows(Stopped::class.java) {
            fs.paste(listOf(file), target, false) { _, _ -> throw Stopped() }
        }
        assertEquals(MIB.toLong(), file.length())
        assertEquals(0, target.listFiles()!!.size)
    }

    @Test fun documentIdsRespectPathBoundariesAndMounts() {
        val id = UUID.randomUUID().toString()
        val parent = DocumentKey(id, "影视")
        val encoded = DocumentKey(id,"影视\\电影.bin").encode()
        assertTrue(parent.contains(DocumentKey.decode(encoded)))
        assertFalse(parent.contains(parent.copy(path = "影视2\\电影.bin")))
        assertFalse(parent.contains(parent.copy(mount = UUID.randomUUID().toString(), path = "影视\\电影.bin")))
        assertThrows(IllegalArgumentException::class.java) { DocumentKey(id, "..\\escape") }
        assertThrows(IllegalArgumentException::class.java) { DocumentKey.decode("abc:def") }
    }
}
