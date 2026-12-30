package cn.duoshelf

import org.junit.Assert.*
import org.junit.Test
import java.io.OutputStream

class RemoteDeleteTest : LocalizedTest() {
    private class Tree : DeleteTree {
        override val scope = "host-share"
        override var deleteIdentity = "host-share|one"
        val files = linkedMapOf<String, Item>()
        val calls = mutableListOf<String>()
        val writes = mutableListOf<String>()
        var deny = ""
        fun add(path: String, folder: Boolean = false, size: Long = 1): Item {
            val item = Item(path.leaf(), folder, size, 123, fileId = files.size + 1L)
            files[path] = item
            return item
        }
        override fun children(folder: String) = files.filterKeys { it.parentPath() == folder }.values.toList()
        override fun checkFolder(path: String, expected: Item?) {
            val item = files[path] ?: changedSelection()
            if (!item.folder || item.unsafe || expected != null && item.fileId != expected.fileId) changedSelection()
        }
        override fun deleteOne(pick: Picked, check: () -> Unit) {
            calls.add(pick.path)
            if (pick.path == deny) throw RemoteProblem("拒绝")
            if (pick.item != files[pick.path] || children(pick.path).isNotEmpty()) changedSelection()
            check()
            files.remove(pick.path)
            writes.add(pick.path)
        }
        override fun reader(path: String): Reader = error("no read")
        override fun mkdir(path: String) = error("no create")
        override fun write(path: String, length: Long, created: () -> Unit, content: (OutputStream) -> Unit) = error("no write")
        override fun rename(path: String, to: String, directory: Boolean) = error("no move")
        override fun remove(path: String, directory: Boolean, expected: Proof?, control: Control) = error("no blind removal")
    }

    private val tree = Tree()
    private val folder = tree.add("/目录", true)
    private val inner = tree.add("/目录/子", true)
    private val file = tree.add("/目录/子/视频.mp4", size = 5_000_000_000L)
    private val hidden = tree.add("/目录/.隐藏")
    private val other = tree.add("/其他")
    private fun scan(vararg items: Item) = RemoteDelete.inspect(tree, "", items.toList())

    @Test fun exactSelectionIsReviewedOnceAndRemovedBottomUp() {
        val plan = scan(folder)
        assertTrue(tree.calls.isEmpty())
        assertEquals(4, plan.total)
        assertEquals(1, plan.hidden)
        assertEquals(2, plan.folders)
        assertEquals(5_000_000_001L, plan.bytes)
        val seen = mutableListOf<String>()
        plan.execute(tree, removed = { seen.add(it.path) })
        assertEquals(tree.writes, seen)
        assertTrue(seen.indexOf("/目录/子/视频.mp4") < seen.indexOf("/目录/子"))
        assertEquals("/目录", seen.last())
        assertEquals(mapOf("/其他" to other), tree.files)
        assertThrows(RemoteProblem::class.java) { plan.execute(tree) }
        assertEquals(4, tree.calls.size)
    }

    @Test fun additionsDuringPromptBlockTheEntireBatch() {
        val plan = scan(folder, other)
        tree.add("/目录/子/new")
        assertThrows(RemoteProblem::class.java) { plan.execute(tree) }
        assertTrue(tree.calls.isEmpty())
    }

    @Test fun sameLengthReplacementAndChangedConnectionBlockBeforeWriting() {
        val plan = scan(folder, other)
        for (replacement in listOf(file.copy(fileId = 99L), file.copy(modified = 456),
            file.copy(created = 456), file.copy(writtenTicks = 1), file.copy(changedTicks = 1), file.copy(etag = "\"v2\""))) {
            tree.files["/目录/子/视频.mp4"] = replacement
            assertThrows(RemoteProblem::class.java) { plan.execute(tree) }
        }
        tree.files["/目录/子/视频.mp4"] = file
        tree.deleteIdentity = "different"
        assertThrows(RemoteProblem::class.java) { plan.execute(tree) }
        assertTrue(tree.calls.isEmpty())
    }

    @Test fun staleSelectionLinksAndAmbiguousNamesAreBlocked() {
        assertThrows(RemoteProblem::class.java) { scan(other.copy(size = 9)) }
        assertThrows(IllegalArgumentException::class.java) { scan(other, other) }
        assertThrows(IllegalArgumentException::class.java) { scan() }
        assertThrows(IllegalArgumentException::class.java) { RemoteDelete.inspect(tree, "/../目录", listOf(hidden)) }
        val link = tree.add("/链接", true).copy(unsafe = true)
        tree.files["/链接"] = link
        assertThrows(IllegalArgumentException::class.java) { scan(link) }
        for (name in listOf(".duoshelf-stage-x", LocalFiles.TRASH, "duoshelf-" + "0".repeat(36) + ".part",
            "x:y", "abc\u202Etxt", "foo\\bar", "\r\n", "..")) {
            val item = tree.add("/" + name)
            assertThrows(IllegalArgumentException::class.java) { scan(item) }
        }
        assertTrue(tree.calls.isEmpty())
    }

    @Test fun rejectsLinkedAncestorBothBeforeAndDuringExecution() {
        val plan = RemoteDelete.inspect(tree, "/目录/子", listOf(file))
        tree.files["/目录"] = folder.copy(unsafe = true)
        assertThrows(RemoteProblem::class.java) { RemoteDelete.inspect(tree, "/目录/子", listOf(file)) }
        tree.files["/目录"] = folder
        assertThrows(RemoteProblem::class.java) {
            plan.execute(tree, deleting = { tree.files["/目录/子"] = inner.copy(unsafe = true) })
        }
        assertTrue(tree.calls.isEmpty())
    }

    @Test fun replacedDirectoryDuringRemovalBlocksChildOperations() {
        val plan = scan(folder)
        assertThrows(RemoteProblem::class.java) {
            plan.execute(tree, deleting = { tree.files["/目录"] = folder.copy(fileId = 99L) })
        }
        assertTrue(tree.calls.isEmpty())
    }

    @Test fun laterArrivalRemainsAndParentIsNeverDeletedRecursively() {
        val plan = scan(folder)
        assertThrows(RemoteProblem::class.java) {
            plan.execute(tree, removed = { if (it.item == file) tree.add("/目录/子/late") })
        }
        assertTrue(tree.files.containsKey("/目录/子/late"))
        assertTrue(tree.files.containsKey("/目录/子"))
        assertTrue(tree.files.containsKey("/目录"))
        assertTrue(tree.calls.none { it.endsWith("/late") })
    }

    @Test fun deniedOperationIsNotRetriedAndDoesNotDeleteRemainingItems() {
        val plan = scan(folder, other)
        tree.deny = "/目录/.隐藏"
        val confirmed = mutableListOf<String>()
        assertThrows(RemoteProblem::class.java) {
            plan.execute(tree, removed = { confirmed.add(it.path) })
        }
        assertEquals(listOf("/其他"), confirmed)
        assertEquals(listOf("/其他", tree.deny), tree.calls)
        assertTrue(tree.files.containsKey("/目录/子/视频.mp4"))
    }

    @Test fun cancellationBeforeAndDuringDeletion() {
        assertThrows(Stopped::class.java) { RemoteDelete.inspect(tree, "", listOf(folder)) { throw Stopped() } }
        val plan = scan(folder, other)
        assertThrows(Stopped::class.java) { plan.execute(tree, check = { throw Stopped() }) }
        assertTrue(tree.calls.isEmpty())
        var stopped = false
        assertThrows(Stopped::class.java) {
            plan.execute(tree, { if (stopped) throw Stopped() }, removed = { stopped = true })
        }
        assertEquals(listOf("/其他"), tree.writes)
    }

    @Test fun protectActiveSourcesAndDestinationsWithoutBlockingUnrelatedFiles() {
        val server = Server("localhost")
        val profile = Profile("test", "Test", server, "test")
        val targets = DeleteTargets(Storage(profile, "data"), "/work", listOf(folder, other))
        assertTrue(targets.contains(Remote(server, "data", "work\\目录\\子\\视频.mp4")))
        assertTrue(targets.contains(Remote(server, "Data", "WORK\\其他")))
        assertTrue(targets.overlaps("/Work"))
        assertFalse(targets.contains(Remote(server, "public", "work\\其他")))
        assertFalse(targets.overlaps("/work/目录2"))
        assertFalse(targets.overlaps("/workbench/目录"))
        assertFalse(targets.overlaps("/elsewhere/其他"))
    }

    @Test fun depthLimitFailsWithoutWrites() {
        var path = "/目录"
        repeat(64) { path += "/more"; tree.add(path, true) }
        assertEquals(68, scan(folder).total)
        tree.add("$path/too-deep")
        assertThrows(IllegalArgumentException::class.java) { scan(folder) }
        assertTrue(tree.calls.isEmpty())
    }

    @Test fun serverHiddenAttributeAndOverflowAreHandled() {
        val item = tree.add("/目录/invisible").copy(hidden = true)
        tree.files["/目录/invisible"] = item
        assertEquals(2, scan(folder).hidden)
        tree.add("/目录/too-big", size = Long.MAX_VALUE)
        assertThrows(IllegalArgumentException::class.java) { scan(folder) }
        assertTrue(tree.calls.isEmpty())
    }

    @Test fun webDavDoesNotRepeatDeleteEvenWhenServerInvitesRetry() {
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        val requests = java.util.concurrent.CopyOnWriteArrayList<Pair<String, String?>>()
        server.createContext("/one") { exchange ->
            requests.add(exchange.requestMethod to exchange.requestHeaders.getFirst("If-Match"))
            exchange.responseHeaders.add("Retry-After", "0")
            exchange.sendResponseHeaders(503, -1)
            exchange.close()
        }
        try {
            server.start()
            val host = Server("127.0.0.1", server.address.port, Protocol.DAV)
            Login(host, "fixture", "", java.util.UUID.randomUUID().toString().toCharArray()).use { login ->
                val client = Dav(login)
                assertThrows(RemoteProblem::class.java) { client.remove("/one", "\"test\"") }
            }
            assertEquals(listOf("DELETE" to "\"test\""), requests.toList())
        } finally { server.stop(0) }
    }
}
