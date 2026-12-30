package cn.duoshelf

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File

class SortPersistenceTest : LocalizedTest() {
    private val values = mutableMapOf<String, String>()
    private fun fresh() = Workspace(SortPreferences(values))
    private val local = Place.Device(File("/Download"))
    private val recent = Place.Kind(Category.RECENT)
    private val remote = Place.Share("server", "movies", "private")

    @Test fun directoriesRememberFieldAndDirectionAcrossNavigationAndColdStart() {
        val tab = fresh().current
        val child = Place.Device(File("/Download/trips"))
        val other = Place.Device(File("/Pictures/trips"))
        tab.enter(local)
        tab.chooseSort(Order.SIZE)
        tab.chooseSort(Order.SIZE)
        tab.enter(child)
        assertEquals(SortChoice(Order.NAME), tab.sorting)
        tab.chooseSort(Order.EXT)
        tab.enter(other)
        assertEquals(SortChoice(Order.NAME), tab.sorting)
        tab.chooseSort(Order.MODIFIED)
        tab.enter(tab.history.removeLast().at, false)
        assertEquals(SortChoice(Order.EXT), tab.sorting)
        tab.enter(tab.history.removeLast().at, false)
        assertEquals(SortChoice(Order.SIZE, true), tab.sorting)
        val restored = fresh().current
        restored.enter(child)
        assertEquals(SortChoice(Order.EXT), restored.sorting)
        restored.enter(other)
        assertEquals(SortChoice(Order.MODIFIED), restored.sorting)
        restored.enter(Place.Device(File("/Download/trips/..")))
        assertEquals(SortChoice(Order.SIZE, true), restored.sorting)
        restored.enter(Place.Device(File("/USB/Download")))
        assertEquals(SortChoice(Order.NAME), restored.sorting)
        assertEquals(3, values.size)
    }

    @Test fun differentProfilesSharesAndPathsDoNotCollideOrStorePlainPaths() {
        val opts = SortPreferences(values)
        val places = listOf(remote, remote.copy(id = "different"), remote.copy(share = "other"),
            remote.copy(path = "Private"), remote.copy(path = "private\\child"), remote.copy(path = ""),
            remote.copy(share = "", path = ""), remote.copy(share = "SFTP"), local)
        for ((i, place) in places.withIndex()) {
            assertEquals(SortChoice(Order.NAME), opts.read(place))
            opts.write(place, SortChoice(Order.entries[i % 4], true))
        }
        assertEquals(places.size, values.size)
        assertFalse(values.toString().contains(Regex("private|server|movies|different|child|SFTP|Download", RegexOption.IGNORE_CASE)))
        val restored = SortPreferences(values)
        for ((i, place) in places.withIndex()) assertEquals(SortChoice(Order.entries[i % 4], true), restored.read(place))
        restored.forgetProfile(remote.id)
        assertEquals(2, values.size)
        assertEquals(SortChoice(Order.NAME), restored.read(remote))
        assertTrue(restored.read(remote.copy(id = "different")).reverse)
        assertTrue(restored.read(local).reverse)
    }

    @Test fun virtualListsAndOldRecentKeyStayIndependent() {
        values["sortOrder"] = "-SIZE"
        values["recentSortOrder"] = "-EXT"
        val tab = fresh().current
        tab.enter(recent)
        assertEquals(SortChoice(Order.EXT, true), tab.sorting)
        tab.chooseSort(Order.MODIFIED)
        assertFalse(values.containsKey("recentSortOrder"))
        tab.chooseSort(Order.MODIFIED)
        for (at in listOf(Place.Favorites, Place.Bin, Place.Kind(Category.PICTURES),
                          Place.Kind(Category.VIDEO), remote, local)) {
            tab.enter(at)
            assertEquals(SortChoice(Order.NAME), tab.sorting)
            tab.chooseSort(Order.SIZE)
        }
        assertEquals(SortChoice(Order.MODIFIED, true), fresh().newTab(recent).sorting)
        assertEquals("-SIZE", values["sortOrder"])
    }

    @Test fun splitPanesKeepCurrentChoicesAndReopeningUsesTheLastExplicitChoice() {
        val ws = fresh()
        val left = ws.current
        left.enter(local)
        left.chooseSort(Order.NAME)
        ws.dual()
        val right = ws.visible().last()
        right.enter(local)
        assertTrue(right.reverse)
        right.chooseSort(Order.SIZE)
        assertEquals(SortChoice(Order.NAME, true), left.sorting)
        val copy = WorkspaceState.restore(WorkspaceState.save(ws), SortPreferences(values))!!
        val (a, b) = copy.visible()
        assertEquals(SortChoice(Order.NAME, true), a.sorting)
        assertEquals(SortChoice(Order.SIZE), b.sorting)
        a.enter(remote)
        assertEquals(SortChoice(Order.NAME), a.sorting)
        a.chooseSort(Order.EXT)
        a.enter(local)
        assertEquals(SortChoice(Order.SIZE), a.sorting)
        assertEquals(SortChoice(Order.EXT), copy.newTab(remote).sorting)
        assertEquals(SortChoice(Order.SIZE), fresh().newTab(local).sorting)
        assertEquals(SortChoice(Order.MODIFIED), fresh().newTab(recent).sorting)
    }

    @Test fun acceptsBothOldWorkspaceVersionsWithoutChangingFolderPreferences() {
        val tab = fresh().current
        tab.enter(local)
        tab.chooseSort(Order.SIZE)
        val saved = values.toMap()
        fun restore(version: Int, category: Category): Tab {
            val bytes = ByteArrayOutputStream()
            DataOutputStream(bytes).use {
                it.writeInt(version)
                it.writeInt(1)
                it.writeInt(0)
                it.writeInt(-1)
                it.writeInt(-1)
                it.writeByte(6)
                it.writeUTF(category.name)
                it.writeInt(0)
                it.writeInt(0)
                it.writeBoolean(false)
                it.writeUTF("EXT")
                it.writeBoolean(true)
                if (version == 2) {
                    it.writeUTF("SIZE")
                    it.writeBoolean(false)
                }
                it.writeUTF("search")
                it.writeBoolean(true)
                it.writeInt(0)
            }
            return WorkspaceState.restore(bytes.toByteArray(), SortPreferences(values))!!.current
        }
        for (version in 1..2) {
            val old = restore(version, Category.RECENT)
            assertEquals(if (version == 2) SortChoice(Order.SIZE) else SortChoice(Order.EXT, true), old.sorting)
            assertEquals("search", old.query)
            old.enter(local)
            assertEquals(SortChoice(Order.SIZE), old.sorting)
            assertEquals(SortChoice(Order.EXT, true), restore(version, Category.PICTURES).sorting)
        }
        assertEquals(saved, values)
    }

    @Test fun unusedAndDefaultFoldersDoNotGrowThePreferences() {
        val tab = fresh().current
        for (i in 0..100) tab.enter(Place.Device(File("/example/$i")))
        assertTrue(values.isEmpty())
        tab.chooseSort(Order.NAME)
        assertEquals(1, values.size)
        tab.chooseSort(Order.NAME)
        assertTrue(values.isEmpty())
    }

    @Test fun invalidSettingsUseEachListsOriginalDefault() {
        val prefs = SortPreferences(values)
        prefs.write(local, SortChoice(Order.EXT))
        values[values.keys.single()] = "-missing"
        values["recentSortOrder"] = "--SIZE"
        assertEquals(SortChoice(Order.NAME), prefs.read(local))
        assertEquals(SortChoice(Order.MODIFIED), prefs.read(recent))
    }
}
