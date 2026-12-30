package cn.duoshelf

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class IncomingPreviewTest : LocalizedTest() {
    @get:Rule val folder = TemporaryFolder()

    @Test fun smallStreamsCanBeSavedWithoutOpeningTheProviderAgain() {
        for (limit in listOf(0, MIB)) {
            val bytes = "只读附件".toByteArray()
            val preview = IncomingPreview(-1, limit)
            preview.use {
                assertNull(it.open())
                it.remember(bytes, 4096, folder.root)
                assertEquals(bytes.size.toLong(), it.size())
                assertEquals(limit == 0, it.file() != null)
                assertTrue(it.complete)
                repeat(2) { assertArrayEquals(bytes, preview.open()!!.use { stream -> stream.readBytes() }) }
            }
            assertTrue(folder.root.listFiles()!!.isEmpty())
        }
    }

    @Test fun randomAccessDocumentIsReusedAndReleasedWithTheSession() {
        val file = folder.newFile("proof")
        file.writeText("cache")
        val keeper = IncomingPreview(file.length(), 0)
        keeper.use {
            it.keep(file)
            PreparedDocument(file, null, temporary = false).use { copy -> copy.check() }
            assertTrue(file.exists())
            assertEquals("cache", it.open()!!.bufferedReader().use { reader -> reader.readText() })
        }
        assertFalse(file.exists())
        assertThrows(IllegalStateException::class.java) { keeper.open() }
    }

    @Test fun partialPreviewChecksVisibleBytesAndReplaysExactlyOnce() {
        val original = ByteArray(300 * KIB) { (it % 253).toByte() }
        val cap = TextPreview.BYTES + 1
        IncomingPreview(original.size.toLong(), MIB).use { keeper ->
            keeper.remember(original.copyOf(cap), cap, folder.root)
            assertFalse(keeper.complete)
            assertNull(keeper.open())
            assertArrayEquals(original, keeper.checked(original.inputStream()) { true }.use { it.readBytes() })
            val changed = original.copyOf().apply { set(0, 7) }
            assertThrows(LocalFailure::class.java) { keeper.checked(changed.inputStream()) { true } }
            assertThrows(LocalFailure::class.java) { keeper.checked(original.copyOf(2000).inputStream()) { true } }
            assertThrows(Stopped::class.java) { keeper.checked(original.inputStream()) { false } }
        }
    }

    @Test fun lengthAndOwnershipErrorsNeverAcceptASnapshot() {
        IncomingPreview(5, MIB).use { keeper ->
            for (size in listOf(4, 6)) {
                assertThrows(LocalFailure::class.java) { keeper.remember(ByteArray(size), 4096, folder.root) }
                assertFalse(keeper.complete)
            }
            val file = folder.newFile()
            assertThrows(LocalFailure::class.java) { keeper.keep(file) }
            assertTrue(file.exists())
        }
    }

    @Test fun stopClosesAnActiveReadOnlyOnce() {
        var count = 0
        val control = Control { count++ }
        control.stop(Stop.CANCEL)
        control.stop(Stop.CANCEL)
        assertEquals(1, count)
        assertThrows(Stopped::class.java) { control.check() }
    }
}
