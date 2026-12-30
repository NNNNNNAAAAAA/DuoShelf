package cn.duoshelf

import org.junit.Assert.*
import org.junit.Test

class DirectoryPositionTest : LocalizedTest() {
    private fun row(name: String, id: Long = 0, size: Long = 8, dir: Boolean = false) =
        Entry(Item(name, dir, size, 123, fileId = id))
    private val a = row("A", 43)
    private val b = row("B", 85)
    private val c = row("C", 191)
    private val old = listOf(a, b, c)
    private val at = DirectoryPosition.capture(old, 1, -21)!!

    @Test fun insertBeforeAndKeepClippedOffset() {
        assertEquals(2, at.resolve(listOf(row("00")) + old))
        assertEquals(-21, at.offset)
        assertEquals(0, at.resolve(listOf(b, c)))
        assertNull(DirectoryPosition.capture(emptyList(), 0, 0))
    }

    @Test fun deletedAnchorPrefersFollowingSurvivor() {
        assertEquals(3, at.resolve(listOf(row("1"), row("2"), a, c)))
        assertEquals(0, at.resolve(listOf(a, row("Z"))))
        assertEquals(0, at.resolve(emptyList()))
        assertEquals(1, at.resolve(listOf(row("Y"), row("Z"))))
    }

    @Test fun renameFollowsUniqueFileEvenIfOldNameWasReused() {
        val after = listOf(a, row("B", 77), c, row("renamed", 85))
        assertEquals(3, at.resolve(after))
        assertEquals(0, at.resolve(listOf(row("0", 85), a, c)))
        assertEquals(2, at.resolve(listOf(row("0", 85, 1000), a, c)))
    }

    @Test fun ambiguousIdsFallBackToNameThenNeighbour() {
        assertEquals(2, at.resolve(listOf(row("0", 85), a, c, row("other", 85))))
        val hardLink = DirectoryPosition.capture(listOf(row("link", 85),b,c), 1, 0)!!
        assertEquals(1, hardLink.resolve(listOf(row("link", 85), c)))
        val byName = DirectoryPosition.capture(listOf(row("B"), c), 0, 9)!!
        assertEquals(2, byName.resolve(listOf(a, row("b"), row("B", size = 100))))
    }

    @Test fun followsFileInFilteredListingSortedBySize() {
        val view = listOf(a, b, c).arranged(Order.SIZE, false, "B")
        val item = DirectoryPosition.capture(view, 0, 28)!!
        val next = listOf(a, b, c, row("b.jpg", size = 42)).arranged(Order.SIZE, false, "b")
        assertEquals(1, item.resolve(next))
        assertEquals(0, at.resolve(listOf(row("B", id = 85, size = 563), c)))
    }

    @Test fun multiSelectRefreshesMetadataAndDropsMissingOrReplacedItems() {
        val t = Tab(Place.Share("nas", "home", ""))
        t.rows = old
        t.choosing = true
        t.selected.addAll(old)
        val edited = row("A", 43, 4000)
        t.replaceRows(listOf(edited, row("B", 88), row("new", 191)))
        assertEquals(listOf(edited), t.selected.toList())
        t.replaceRows(listOf(row("A", 43, dir = true)))
        assertTrue(t.selected.isEmpty())
    }

    @Test fun remoteSelectionDoesNotAdoptUnverifiedReplacements() {
        val tab = Tab(Place.Share("nas", "home", ""))
        val plain = row("unknown")
        val versioned = row("versioned")
        tab.selected.addAll(listOf(a, b, plain, versioned))
        tab.replaceRows(listOf(a, b.copy(item = b.item.copy(created = 456L)),
            row("unknown", size = 9), versioned.copy(item = versioned.item.copy(etag = "new"))))
        assertEquals(listOf(a), tab.selected.toList())
    }

    @Test fun historyKeepsPositionSeparateFromTheNewFolder() {
        val t = Tab(Place.Share("nas", "home", ""))
        t.position = at
        t.enter(Place.Share("nas", "home", "sub"))
        assertNull(t.position)
        assertSame(at, t.history.last().position)
    }
}
