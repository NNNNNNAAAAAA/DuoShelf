package cn.duoshelf

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ReadingHistoryTest : LocalizedTest() {
    @get:Rule val folder = TemporaryFolder()

    @Test fun sameNameAcrossDevicesSharesServersAndAccountsNeverCollides() {
        val file = folder.newFile("example.txt").apply { writeText("different places") }
        val copy = PreparedDocument(file, null, false)
        val item = Item(file.name, false, file.length(), 42)
        val profile = "synthetic-account"
        val remote = Remote(Server("a.example"), "examples", "books\\example.txt")
        val sources = listOf(
            ViewerFile(item, file),
            ViewerFile(item, File(folder.newFolder("books"), file.name)),
            ViewerFile(item, remote = remote, profile = profile),
            ViewerFile(item, remote = remote.copy(server = Server("b.example")), profile = profile),
            ViewerFile(item, remote = remote.copy(share = "other"), profile = profile),
            ViewerFile(item, remote = remote.copy(path = "example.txt"), profile = profile),
            ViewerFile(item, remote = remote, profile = "someone-else")
        )
        val storage = mutableMapOf<String, String>()
        val history = ReadingHistory(storage)
        val keys = sources.map { requireNotNull(ReadingKey.of(it, copy)) }
        assertEquals(keys.size, keys.toSet().size)
        for ((i, key) in keys.withIndex()) history.save(key, ReadingMark(i, i + 1, i + 2, "Big5"))
        for ((i, key) in keys.withIndex()) assertEquals(ReadingMark(i, i + 1, i + 2, "Big5"), history.read(key))
        for (secret in listOf("example", "books", profile, "different places", "Big5"))
            assertFalse(storage.toString().contains(secret))
        history.forgetProfile(profile)
        assertEquals(3, storage.size)
        assertNotNull(history.read(keys[0]))
        assertNull(history.read(keys[2]))
        assertNotNull(history.read(keys.last()))
    }

    @Test fun replacementWithSameNameAndLengthInvalidatesMark() {
        val file = folder.newFile().apply { writeText("a".repeat(24000)) }
        val copy = PreparedDocument(file, null, false)
        val item = Item(file.name, false, file.length(), 1234)
        fun key(metadata: Item = item) = requireNotNull(ReadingKey.of(ViewerFile(metadata, file), copy))
        val history = ReadingHistory(mutableMapOf())
        val original = key()
        history.save(original, ReadingMark(2, 1, 200))
        assertEquals(200, history.read(key())?.offset)
        assertNull(history.read(key(item.copy(modified = 1235))))
        assertNull(history.read(key(item.copy(etag = "replaced"))))
        file.writeText("a".repeat(12000) + "b" + "a".repeat(11999))
        assertEquals(original.key, key().key)
        assertNull(history.read(key()))
        assertNull(history.read(null))
        history.save(null, ReadingMark())
        assertEquals(200, history.read(original)?.offset)
    }

    @Test fun remoteFavoriteAndListingUseTheSameDownloadedBytes() {
        val file = folder.newFile()
        val remote = Remote(Server("books.example"), "docs", "walk.txt")
        val item = Item(remote.name, false, 3, 12, writtenTicks = 345, etag = "v1")
        val listed = ViewerFile(item, remote = remote, profile = "qa")
        val favorite = listed.copy(item = Item(remote.name, false, 3, 0))
        fun snapshot(text: String) = PreparedDocument(file, null, false, sha256().digest(text.toByteArray()).hex())
        val key = ReadingKey.of(listed, snapshot("abc"))
        assertEquals(key, ReadingKey.of(favorite, snapshot("abc")))
        assertNotEquals(key, ReadingKey.of(favorite, snapshot("xyz")))
    }

    @Test fun historyLimitPreservesStyleAndMostRecentMarks() {
        val storage = mutableMapOf<String, String>()
        val prefs = ReadingHistory(storage)
        val style = ReaderStyle(25, 2, Paper.SEPIA, true, true)
        prefs.style = style
        for (i in 0..ReadingHistory.LIMIT + 10) prefs.save(ReadingKey("l.$i", "v"), ReadingMark(i))
        assertEquals(ReadingHistory.LIMIT + 1, storage.size)
        assertEquals(style, ReadingHistory(storage).style)
        val key = ReadingKey("l." + (ReadingHistory.LIMIT + 10), "v")
        assertNotNull(prefs.read(key))
        storage[key.key] = "bad"
        assertNull(prefs.read(key))
        storage["style"] = "18|2|unexpected|false|x"
        assertEquals(ReaderStyle(), prefs.style)
        assertEquals(32, ReaderStyle.decode("90|2|DAY|true|false").font)
        for (record in listOf("bogus", "-1|0|0|1", "2|0|0|8", "0|0|2147483647|0", "0|0|0|0|1"))
            assertNull(ReadingMark.decode(record))
    }

    @Test fun measuredPagesNeverSplitLinesEvenWithInterleavedBlankOrOversizedLines() {
        val text = "one\ntwo\n\n🙂\nimg\nlast"
        val starts = listOf(0,4,8,9,12,16)
        val tops = listOf(0, 10, 20, 30, 40, 100, 110)
        fun breaks(height: Int) = pageStarts(text, starts.size, height, starts::get, tops::get) { tops[it + 1] }
        assertArrayEquals(intArrayOf(0, 9, 12, 16), breaks(20))
        assertArrayEquals(intArrayOf(0, 12, 16), breaks(40))
        assertArrayEquals(intArrayOf(0), breaks(110))
        for (i in 1..110) {
            val positions = breaks(i)
            assertTrue(positions.all { it in starts && !text[it].isLowSurrogate() })
            assertTrue((1 until positions.size).all { positions[it] > positions[it - 1] })
        }
    }
}
