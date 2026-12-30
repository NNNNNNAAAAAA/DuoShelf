package cn.duoshelf

import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import org.apache.commons.compress.archivers.zip.UnixStat
import org.apache.commons.compress.archivers.zip.Zip64Mode
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.charset.Charset
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ArchiveTest : LocalizedTest() {
    @get:Rule val folder = TemporaryFolder()
    private val root get() = folder.root
    private val files get() = LocalFiles(listOf(Volume("test", root)))
    private fun request(items: List<File>, format: ArchiveFormat, extract: Boolean, out: String,
                        key: CharArray = charArrayOf(), legacy: Boolean = false): ArchiveRequest {
        val clip = FileClip(Storage(), items.map { Picked(it.portablePath, it.entry().item) }, false)
        return ArchiveRequest(clip, root.portablePath, files, null, root, format, extract, out, key, legacy)
    }
    private fun ArchiveRequest.perform(control: Control = Control()): File = use {
        val meter = Meter(plan)
        run(control, meter)
        assertEquals(Phase.COMPLETE, meter.view().phase)
        File(root, meter.view().filename).also { assertTrue(it.exists()) }
    }
    private fun assertClean() = assertFalse(root.list().orEmpty().any { it.startsWith(".duoshelf-stage-") })

    private fun roundTrip(kind: ArchiveFormat, secret: String = "") {
        val tree = folder.newFolder("中文资料")
        assertTrue(File(tree, "空目录").mkdir())
        File(tree, "空文件").createNewFile()
        val path = "测试".repeat(19) + ".txt"
        val bytes = ByteArray(640 * KIB + 13).apply { java.util.Random(71).nextBytes(this) }
        File(tree, path).writeBytes(bytes)
        val file = folder.newFile("第二项.txt").apply { writeText("双栖文件") }
        val name = "原有" + kind.suffix
        folder.newFile(name).writeText("不要覆盖")
        val key = secret.toCharArray()
        val packed = request(listOf(tree, file), kind, false, name, key).perform()
        assertTrue(key.all { it == '\u0000' })
        assertNotEquals(name, packed.name)
        assertEquals(kind, ArchiveFormat.detect(packed.name))
        assertEquals("不要覆盖", File(root, name).readText())
        val list = request(listOf(packed), kind, true, "输出", secret.toCharArray()).use { it.list(Control()) }
        assertEquals(5, list.count)
        assertEquals(bytes.size + file.length(), list.size)
        assertTrue(list.names.contains("中文资料/空目录/"))
        if (secret.isNotEmpty()) {
            assertThrows(Exception::class.java) {
                request(listOf(packed), kind, true, "错误", "wrong".toCharArray()).perform()
            }
            assertFalse(File(root, "错误").exists())
            assertClean()
        }
        val out = request(listOf(packed), kind, true, "中文资料", secret.toCharArray()).perform()
        assertNotEquals(tree, out)
        assertArrayEquals(bytes, File(out, "中文资料/$path").readBytes())
        assertTrue(File(out, "中文资料/空目录").isDirectory)
        assertTrue(File(out, "中文资料/空文件").isFile)
        assertEquals(file.readText(), File(out, file.name).readText())
        assertClean()
    }

    @Test fun zip() = roundTrip(ArchiveFormat.ZIP)
    @Test fun aesZip() = roundTrip(ArchiveFormat.ZIP, "测试中文🔑")
    @Test fun sevenZip() = roundTrip(ArchiveFormat.SEVEN)
    @Test fun encryptedSevenZip() = roundTrip(ArchiveFormat.SEVEN, "临时口令")
    @Test fun tar() = roundTrip(ArchiveFormat.TAR)
    @Test fun tgz() = roundTrip(ArchiveFormat.TAR_GZ)

    @Test fun multiDirectoryMultipleFilesAndMixedPicksKeepRootNamesAndContents() {
        val folders = listOf(folder.newFolder("甲"), folder.newFolder("乙"))
        for (dir in folders) {
            File(dir, "同名.txt").writeText(dir.name)
            check(File(dir, "保留空目录").mkdir())
        }
        val loose = listOf(folder.newFile("零散1.txt"), folder.newFile("零散2.txt"))
        loose.forEach { it.writeText(it.name) }
        for (format in ArchiveFormat.entries.filter { it != ArchiveFormat.RAR }) {
            for ((i, inputs) in listOf(folders, loose, folders + loose).withIndex()) {
                val key = if (format.password) "qa".toCharArray() else charArrayOf()
                val name = format.name + "-" + i
                val pack = request(inputs, format, false, name + format.suffix, key.copyOf()).perform()
                val out = request(listOf(pack), format, true, name, key.copyOf()).perform()
                assertEquals(inputs.map { it.name }.toSet(), out.list()!!.toSet())
                for (file in inputs) {
                    val restored = File(out, file.name)
                    if (file.isDirectory) {
                        assertEquals(file.name, File(restored, "同名.txt").readText())
                        assertTrue(File(restored, "保留空目录").isDirectory)
                    } else assertEquals(file.name, restored.readText())
                }
                assertClean()
            }
        }
    }

    @Test fun encryptedRarHeadersRequirePasswordAndVerifyPayload() {
        for (version in 4..5) {
            val path = "src/androidTest/assets/rar/rar" + version + "-encrypted-headers.rar"
            val sample = File(path).let { if (it.exists()) it else File("app", path) }
            val source = sample.copyTo(File(root, sample.name))
            for (bad in listOf("", "not-the-test-key")) {
                assertThrows(Exception::class.java) {
                    request(listOf(source), ArchiveFormat.RAR, true, "错误", bad.toCharArray()).perform()
                }
                assertFalse(File(root, "错误").exists())
                assertClean()
            }
            // Public synthetic test passphrase from Arcana's test/expected/rar reference files.
            fun task() = request(listOf(source), ArchiveFormat.RAR, true, "第" + version + "组", "secret".toCharArray())
            val listing = task().use { it.list(Control()) }
            assertEquals(12, listing.count)
            assertEquals(35111L, listing.size)
            val out = task().perform()
            assertTrue(File(out, "empty-dir").isDirectory)
            assertEquals("8fe774a9e65a6c63fc7df534a66e2bafb44a73813a37b2abcc178749b237552e",
                sha256().digest(File(out, "bin/random.bin").readBytes()).hex())
            assertClean()
        }
    }

    @Test fun rejectEscapesAndAmbiguity() {
        for (path in listOf("../escape", "/absolute", "//server", "C:/file", "./a", "foo//f",
            "x/./y", "x\\..\\y", "a/f.", "x/\u0000", "b/\u202eexe", LocalFiles.TRASH,
            "a/".repeat(64) + "f", "文".repeat(86))) {
            assertThrows(path, IllegalArgumentException::class.java) { ArchiveNames().add(path, false, 1) }
        }
        val a = ArchiveNames()
        a.add("目录/file", false, 2)
        a.add("目录/", true, 0)
        for (bad in listOf("目录", "目录/file", "目录/File", "目录/file/a")) {
            assertThrows(IllegalArgumentException::class.java) { a.add(bad, false, 3) }
        }
        assertThrows(IllegalArgumentException::class.java) { ArchiveNames(42).add("f", false, 43) }
        assertThrows(IllegalArgumentException::class.java) { ArchiveNames().add("f", false, Long.MAX_VALUE) }
    }

    private fun zipWith(vararg entries: String, charset: Charset = Charsets.UTF_8): File {
        val file = folder.newFile()
        ZipOutputStream(file.outputStream(), charset).use { zip ->
            entries.forEach {
                zip.putNextEntry(ZipEntry(it))
                zip.write("测试内容".toByteArray())
                zip.closeEntry()
            }
        }
        return file
    }

    @Test fun invalidZipNeverPublishesPartialContent() {
        for (bad in listOf("../out", "/out", "a/../../out", "aa", "aA/name")) {
            val archive = zipWith("aA", bad)
            assertThrows(Exception::class.java) { request(listOf(archive), ArchiveFormat.ZIP, true, "结果").perform() }
            assertFalse(File(root, "结果").exists())
            assertFalse(File(root, "out").exists())
            assertClean()
        }
    }

    @Test fun legacyZipFileNames() {
        val zip = zipWith("旧文件.txt", charset = Charset.forName("GBK"))
        val auto = request(listOf(zip), ArchiveFormat.ZIP, true, "自动识别").perform()
        assertEquals("测试内容", File(auto, "旧文件.txt").readText())
        val out = request(listOf(zip), ArchiveFormat.ZIP, true, "成功", legacy = true).perform()
        assertEquals("测试内容", File(out, "旧文件.txt").readText())
    }

    @Test fun damagedZipRejected() {
        val zip = zipWith("ok")
        val data = zip.readBytes()
        data[34] = (data[34].toInt() xor 24).toByte()
        zip.writeBytes(data)
        assertThrows(Exception::class.java) { request(listOf(zip), ArchiveFormat.ZIP, true, "结果").perform() }
        assertClean()
        zip.writeBytes(data.copyOf(data.size - 5))
        assertThrows(Exception::class.java) { checkZipDirectory(zip) }
    }

    @Test fun zip64DirectoryAndUnixFileTypes() {
        // Force ZIP64 headers for a tiny payload. No multi-gigabyte allocation in CI.
        fun make(mode: Int): File = folder.newFile().also { file ->
            ZipArchiveOutputStream(file).use { zip ->
                zip.setUseZip64(Zip64Mode.Always)
                zip.putArchiveEntry(ZipArchiveEntry("目录/清单.txt").apply { unixMode = mode })
                zip.write("另一个文件".toByteArray())
                zip.closeArchiveEntry()
            }
        }
        val normal = make(UnixStat.FILE_FLAG or 420)
        assertEquals(1, checkZipDirectory(normal))
        val out = request(listOf(normal), ArchiveFormat.ZIP, true, "普通").perform()
        assertEquals("另一个文件", File(out, "目录/清单.txt").readText())
        val link = make(UnixStat.LINK_FLAG or 511)
        assertThrows(IllegalArgumentException::class.java) {
            request(listOf(link), ArchiveFormat.ZIP, true, "链接").perform()
        }
        assertFalse(File(root, "链接").exists())
        assertClean()
    }

    @Test fun tarLinksRejected() {
        for (flag in listOf(TarConstants.LF_LINK, TarConstants.LF_SYMLINK)) {
            val tar = folder.newFile()
            TarArchiveOutputStream(tar.outputStream()).use {
                it.putArchiveEntry(TarArchiveEntry("link", flag).apply { linkName = "../escape" })
                it.closeArchiveEntry()
            }
            assertThrows(Exception::class.java) { request(listOf(tar), ArchiveFormat.TAR, true, "结果").perform() }
            assertFalse(File(root, "结果").exists())
            assertClean()
        }
    }

    @Test fun lateDirectoryChangesPreventPublishingButUnrelatedSiblingsAreAllowed() {
        for (inSelection in listOf(true, false)) {
            val src = folder.newFolder("资料-" + inSelection)
            val nested = File(src, "原本为空").apply { check(mkdir()) }
            File(src, "a.txt").writeText("要压缩的内容")
            val path = if (inSelection) nested else root
            val out = "结果-" + inSelection + ".zip"
            var changed = false
            request(listOf(src), ArchiveFormat.ZIP, false, out).use { task ->
                val meter = Meter(task.plan) {
                    if (!changed && root.listFiles().orEmpty().any { it.name.startsWith(".duoshelf-stage-") && it.length() > 0 }) {
                        changed = true
                        File(path, "新增.txt").writeText("其他设备写入")
                    }
                    System.nanoTime()
                }
                if (inSelection) assertThrows(RemoteProblem::class.java) { task.run(Control(), meter) }
                else task.run(Control(), meter)
            }
            assertTrue(changed)
            assertEquals(!inSelection, File(root, out).exists())
            assertEquals("其他设备写入", File(path, "新增.txt").readText())
            assertClean()
        }
    }

    @Test fun cancellationAfterStagingRollsBackCreationAndExtraction() {
        val src = folder.newFile("cancel.bin").apply { writeBytes(ByteArray(256 * 1024) { it.toByte() }) }
        val zip = request(listOf(src), ArchiveFormat.ZIP, false, "used.zip").perform()
        for ((file, out, extract) in listOf(Triple(src, "cancel.zip", false), Triple(zip, "cancelled", true))) {
            val control = Control()
            var staged = false
            request(listOf(file), ArchiveFormat.ZIP, extract, out).use { task ->
                val meter = Meter(task.plan) {
                    if (root.list().orEmpty().any { it.startsWith(".duoshelf-stage-") }) {
                        staged = true
                        control.stop(Stop.CANCEL)
                    }
                    System.nanoTime()
                }
                assertThrows(Stopped::class.java) { task.run(control, meter) }
            }
            assertTrue(staged)
            assertFalse(File(root, out).exists())
            assertTrue(src.isFile && zip.isFile)
            assertClean()
        }
    }

    @Test fun changedAndCancelledSourcesLeaveNothing() {
        val src = folder.newFile("f")
        val task = request(listOf(src), ArchiveFormat.ZIP, false, "f.zip")
        src.writeText("modified")
        assertThrows(RemoteProblem::class.java) { task.perform() }
        val stop = Control().apply { stop(Stop.CANCEL) }
        assertThrows(Stopped::class.java) { request(listOf(src), ArchiveFormat.ZIP, false, "f.zip").perform(stop) }
        assertFalse(File(root, "f.zip").exists())
        assertClean()
    }
}
