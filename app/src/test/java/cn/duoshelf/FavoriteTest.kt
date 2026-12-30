package cn.duoshelf

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class FavoriteTest : LocalizedTest() {
    private val host = Place.Share("home", "", "")
    private val share = host.copy(share = "影视")
    private val dir = share.copy(path = "电影\\合集")
    private val movie = Entry(Item("纪录片 + 01 #}.mkv", false, 5L shl 30, 0))

    @Test fun listRefreshKeepsTheLastFavoriteOpenButNavigationCancelsIt() {
        val w = Workspace()
        val tab = w.current
        tab.enter(Place.Favorites)
        val first = tab.beginShortcut()
        val last = tab.beginShortcut()
        tab.generation++
        assertFalse(tab.finishShortcut(first))
        assertTrue(tab.finishShortcut(last))
        assertFalse(tab.finishShortcut(last))
        val away = tab.beginShortcut()
        tab.enter(share)
        tab.enter(Place.Favorites)
        assertFalse(tab.finishShortcut(away))
        val switched = tab.beginShortcut()
        w.newTab()
        w.select(tab)
        assertFalse(tab.finishShortcut(switched))
        val choosing = tab.beginShortcut()
        tab.choosing = true
        assertFalse(tab.finishShortcut(choosing))
    }

    @Test fun shareIsTheSameTargetFromBothScreens() {
        assertNull(host.favorite())
        val row = Entry(Item("影视", true, 0, 0))
        assertEquals(share.favorite(), host.favorite(row))
        val root = share.favorite() as Favorite.Network
        assertEquals(root, Favorite.Network.parse(root.encode()))
        assertEquals("", root.target.path)
        assertTrue(root.folder)
        assertNull(host.favorite(movie))
    }

    @Test fun folderAndFileUseFullLocationWithoutCredentials() {
        val folder = share.copy(path = "电影").favorite(Entry(Item("合集", true, 0, 0)))
        assertEquals(dir.favorite(), folder)
        val file = dir.favorite(movie) as Favorite.Network
        assertEquals("电影\\合集\\" + movie.item.name, file.target.path)
        assertFalse(file.folder)
        assertEquals(file, Favorite.Network.parse(file.encode()))
        assertEquals(file, Place.Favorites.favorite(movie.copy(shortcut = file)))
        assertNotEquals(file, dir.copy(id = "office").favorite(movie))
        assertNotEquals(file, dir.copy(share = "同步").favorite(movie))
        assertNotEquals(file, share.favorite(movie))
        val p = Profile("home", "我的 NAS", Server("example.test"), "user42", root = "照片")
        assertTrue(file.belongsTo(p))
        assertFalse(file.belongsTo(p.copy(id = "other")))
        assertFalse(file.encode().contains(p.server.host))
        assertFalse(file.encode().contains(p.user))
    }

    @Test fun nonSmbBaseIsEnforcedWithPathBoundaries() {
        for (protocol in Protocol.entries.filterNot { it == Protocol.SMB }) {
            val p = Profile("home", "示例", Server("example.test", protocol.port, protocol), "test", root = "媒体")
            val root = Place.Share(p.id, p.firstShare, p.firstFolder)
            val sub = root.copy(path = "媒体\\电影")
            for (ref in listOf(root.favorite(), sub.favorite(), sub.favorite(movie))) {
                val remote = ref as Favorite.Network
                assertTrue(remote.belongsTo(p))
                assertEquals(remote, Favorite.Network.parse(remote.encode()))
                assertFalse(remote.belongsTo(p.copy(root = "媒")))
                assertFalse(remote.belongsTo(p.copy(root = "媒体\\其他")))
                assertFalse(remote.copy(target = remote.target.copy(share = "other")).belongsTo(p))
            }
        }
    }

    @Test fun renameOnlyFollowsTheChosenFolderAndItsChildren() {
        val root = Favorite.Local(File("/Music/AB"))
        val track = Favorite.Local(File("/Music/AB/歌曲.flac"))
        val sibling = Favorite.Local(File("/Music/ABC/歌曲.flac"))
        assertEquals(Favorite.Local(File("/Music/合集")), root.renamed(root, "合集"))
        assertEquals(Favorite.Local(File("/Music/合集/歌曲.flac")), track.renamed(root, "合集"))
        assertEquals(sibling, sibling.renamed(root, "合集"))
        val before = dir.favorite()!!
        val file = dir.favorite(movie)!!
        val after = dir.copy(path = "电影\\新名字")
        assertEquals(after.favorite(movie), file.renamed(before,"新名字"))
        assertEquals(after.favorite(), before.renamed(before,"新名字"))
        for (other in listOf(dir.copy(path = "电影\\合集2"),dir.copy(id = "other"),dir.copy(share = "别处"))) {
            val item = other.favorite(movie)!!
            assertEquals(item, item.renamed(before,"新名字"))
        }
        assertEquals(file, file.renamed(root, "合集"))
    }

    @Test fun rejectsMalformedOrEscapingShortcuts() {
        for (raw in listOf("", "F\nhome\nshare\n", "D\nhome\n\n", "D\n\nshare\n", "F\nhome\n..\ntest",
            "X\nhome\nshare\npath", "F\nhome\nshare\n..\\other", "F\nhome\nshare\nfolder/name",
            "F\nhome\nshare\nfolder\nname", "F\nhome\nshare\n\\root")) {
            assertNull(raw, Favorite.Network.parse(raw))
        }
    }

    @Test fun localItemsUseActualPathsFromAnyPageExceptTrash() {
        val dir = File("/storage/emulated/0/Documents")
        val item = File(dir, "记录.txt")
        val link = Favorite.Local(item)
        assertEquals(link, Place.Kind(Category.DOCS).favorite(movie.copy(file = item)))
        assertEquals(link, Place.Device(dir).favorite(movie.copy(file = item)))
        assertEquals(Favorite.Local(dir), Place.Device(dir).favorite())
        assertNull(Place.Kind(Category.DOCS).favorite())
        assertNull(Place.Bin.favorite(movie.copy(file = item, trash = Trashed(item, item, 0))))
        assertNull(Place.Home.favorite())
    }
}
