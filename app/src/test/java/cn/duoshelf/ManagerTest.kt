package cn.duoshelf

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID

class ManagerTest : LocalizedTest() {
    @Test fun smbServerWithOrWithoutPath() {
        val plain = Address.parse("192.0.2.12",Protocol.SMB,"445")
        assertEquals("",plain.start)
        assertEquals(Server("192.0.2.12"), plain.server)
        assertEquals(plain,Address.parse("smb://192.0.2.12/",Protocol.SMB,""))
        assertEquals(Address(Server("nas",1445),"照片\\夏季"),
            Address.parse("cifs://nas:1445/照片/夏季",Protocol.SMB,"445"))
        assertEquals(Address(Server("nas"),"downloads\\sample"),
            Address.parse("\\\\nas\\downloads\\sample\\",Protocol.SMB,"445"))
        val id = UUID.randomUUID().toString()
        assertEquals("",Profile(id,"test",plain.server,"user").firstShare)
        assertEquals("照片",Profile(id,"test",plain.server,"user",root="照片\\夏季").firstShare)
        assertEquals("夏季",Profile(id,"test",plain.server,"user",root="照片\\夏季").firstFolder)
    }

    @Test fun parseOtherProtocolsAndIpv6() {
        val web = Address.parse("https://nas:8443/dav/a%20b+01/",Protocol.DAVS,"443")
        assertEquals("dav\\a b+01",web.start)
        assertEquals(Server("nas",8443,Protocol.DAVS),web.server)
        assertEquals(Server("::1",2222,Protocol.SFTP),Address.parse("sftp://[::1]:2222",Protocol.SFTP,"").server)
        assertEquals(Server("::1",22,Protocol.SFTP),Address.parse("::1",Protocol.SFTP,"").server)
        assertEquals("父目录\\子目录",Address.parse("host",Protocol.FTP,"21","/父目录/子目录").start)
    }

    @Test fun rejectAmbiguousOrUnsafeAddress() {
        for (input in listOf("https://host","smb://a@b", "smb://a/%2e%2e/test", "host/../test",
            "host:0", "host:", "host:65536","host:abc", "smb://a/%2f", "smb://a/a?key=2",
            "ftp://host", "[invalid]", "server name", "bad\nhost", "host//a//b"))
            assertThrows(input,IllegalArgumentException::class.java) { Address.parse(input,Protocol.SMB,"445") }
        assertThrows(IllegalArgumentException::class.java) { Address.parse("host/x",Protocol.SMB,"445","y") }
    }

    @Test fun ancestorsStopAtStorageVolume() {
        val root = File("phone").absoluteFile
        val volume = Volume("手机", root)
        val dcim = File(root,"DCIM")
        val nested = File(dcim,"Camera")
        assertEquals(listOf(Place.Device(dcim),Place.Device(root)),Place.Device(nested).parents(volume))
        assertTrue(Place.Device(root).parents(volume).isEmpty())
        assertTrue(Place.Device(File("phone-sd/data").absoluteFile).parents(volume).isEmpty())
        assertTrue(Place.Device(File(root,"../private")).parents(volume).isEmpty())
    }

    @Test fun smbAncestorsIncludeShareListWhileWebDavRespectsRoot() {
        val profile = Profile("p","NAS",Server("host"),"user",root="照片")
        val dir = Place.Share(profile.id,"照片","夏季\\海边")
        assertEquals(listOf(dir.copy(path = "夏季"),dir.copy(path = ""),dir.copy(share = "",path = "")),
            dir.parents(profile = profile))
        val web = profile.copy(server = Server("host",443,Protocol.DAVS),root="dav\\files")
        val input = Place.Share("p","DAVS","dav\\files\\照片\\夏季")
        assertEquals(listOf(input.copy(path = "dav\\files\\照片"),input.copy(path = web.root)),
            input.parents(profile = web))
        assertTrue(input.copy(path = "dav\\files2\\其他").parents(profile = web).isEmpty())
        assertTrue(input.copy(path = web.root).parents(profile = web).isEmpty())
        assertTrue(dir.parents(profile = profile.copy(id = "changed")).isEmpty())
    }

    @Test fun dualPanesHaveIndependentState() {
        val workspace = Workspace()
        val local = workspace.current
        local.enter(Place.Device(File("folder")))
        local.index = 9
        local.focusIndex = 12
        local.query = "test"
        local.enter(Place.Device(File("folder/child")))
        val previous = local.history.last()
        assertEquals(9, previous.index)
        assertEquals(12,previous.focus)
        assertEquals("test",previous.query)
        val remote = workspace.newTab(Place.NetworkHome)
        workspace.dual()
        workspace.select(local)
        assertEquals(listOf(remote,local),workspace.visible())
        val third = workspace.newTab(Place.Transfers)
        assertNull(workspace.pair)
        assertEquals(listOf(third),workspace.visible())
        workspace.close(third)
        assertEquals(remote,workspace.current)
        workspace.close(remote)
        workspace.close(local)
        assertEquals(1,workspace.tabs.size)
        assertEquals(Place.Home,workspace.current.at)
    }

    @Test fun clipboardSharedWithoutSharingNavigation() {
        val left = Workspace()
        val right = Workspace()
        val source = FileClip(Storage(), listOf(Picked("/one", Item("one",false,4,0))),false)
        left.clip = source
        try {
            assertSame(source,right.clip)
            right.newTab(Place.Favorites)
            assertEquals(1,left.tabs.size)
            val pick = FileClip(Storage(Profile("id","test",Server("nas"),"user"), "share"),
                listOf(Picked("/data.bin",Item("data.bin",false,512,0))),true)
            right.clip = pick
            assertTrue(left.clip!!.move)
            assertSame(pick,left.clip)
        } finally { left.clip = null }
    }

    @Test fun pasteGoesToReceivingPaneAndNeverDuplicatesActionOnSource() {
        val ws = Workspace()
        val remote = ws.current
        remote.enter(Place.Share("nas","shared","photos"))
        val local = ws.newTab(Place.Device(File("target")))
        ws.dual()
        val item = Item("img",false,123,0)
        val profile = Profile("nas","home",Server("nas"),"test")
        try {
            ws.clip = FileClip(Storage(profile,"shared"),listOf(Picked("/photos/img",item)),false)
            assertNull(ws.pasteBar(remote))
            assertSame(ws.clip,ws.pasteBar(local))
            ws.clip = FileClip(Storage(),listOf(Picked(joinPath((local.at as Place.Device).folder.portablePath,"img"),item)),true)
            assertNull(ws.pasteBar(local))
            assertSame(ws.clip,ws.pasteBar(remote))
            remote.enter(Place.Share("nas","",""))
            assertNull(ws.pasteBar(remote))
            assertSame(ws.clip,ws.pasteBar(local))
        } finally { ws.clip = null }
    }

    @Test fun keepsWindowsAcrossRecreationButNotSelectionOrDirectoryData() {
        val ws = Workspace()
        val tab = ws.current
        tab.enter(Place.Share("profile","share","folder"))
        tab.query = "filter"
        tab.focusIndex = 42
        tab.enter(Place.Device(File("/Download")))
        tab.chooseSort(Order.EXT)
        tab.grid = true
        tab.rows = listOf(Entry(Item("not retained",false,0,0)))
        tab.selected.add(Entry(Item("private", false, 1, 0), File("/private")))
        ws.newTab(Place.Kind(Category.AUDIO))
        ws.dual()
        val bytes = WorkspaceState.save(ws)!!
        val copy = WorkspaceState.restore(bytes)!!
        assertEquals(2,copy.tabs.size)
        assertEquals(Place.Kind(Category.AUDIO),copy.current.at)
        assertEquals(2,copy.visible().size)
        val restored = copy.tabs.first()
        assertTrue(restored.grid && restored.rows.isEmpty() && restored.selected.isEmpty())
        assertEquals(tab.history.last(),restored.history.last())
        assertEquals(Order.EXT,restored.order)
        assertNull(WorkspaceState.restore(bytes.copyOf(bytes.size-1)))
        assertNull(WorkspaceState.restore(ByteArray(200 * KIB)))
    }

    @Test fun sortingAndSearchKeepDirectoriesFirst() {
        val files = listOf(Entry(Item("FileA",false,30,4)), Entry(Item("FileB",true,1,1)),
            Entry(Item("FileC",false,20,7)))
        assertEquals(listOf("FileB","FileC","FileA"),files.arranged(Order.NAME,true,"FiLe").map { it.item.name })
        assertEquals(listOf("FileB","FileA","FileC"),files.arranged(Order.SIZE,false,"").map { it.item.name })
        assertEquals("FileA",files.arranged(Order.MODIFIED,false,"lea").single().item.name)
        assertEquals(0,files.arranged(Order.EXT,false,"missing").size)
    }

    @Test fun retryExcludesPermanentRemoteErrors() {
        for (error in listOf(RemoteProblem("denied"),HostIdentity("test",true),SourceChanged(),
            javax.net.ssl.SSLHandshakeException("untrusted"), LocalFailure("full")))
            assertFalse(ReadFailure(error).retryable())
        assertTrue(ReadFailure(java.net.SocketTimeoutException()).retryable())
        assertEquals("denied",ReadFailure(RemoteProblem("denied")).explain())
    }

    @Test fun checkpointRetainsOriginalProfileAndProtocol() {
        val id = UUID.randomUUID().toString()
        val record = Record(Remote(Server("nas",443,Protocol.DAVS),"DAVS","音乐\\演奏会.flac"),
            Stamp(1024,0,0,0,0,"version"),"a".repeat(64),"content://test","pending",
            Plan(1),"b".repeat(64),profileId=id)
        val encoded = ByteArrayOutputStream().apply { Checkpoint.encode(record,this) }.toByteArray()
        val saved = Checkpoint.decode(ByteArrayInputStream(encoded))
        assertEquals(record.remote,saved.remote)
        assertEquals(id,saved.profileId)
        assertEquals(record.expected,saved.expected)
    }
}
