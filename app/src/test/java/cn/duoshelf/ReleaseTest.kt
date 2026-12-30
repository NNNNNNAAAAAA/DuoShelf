package cn.duoshelf

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ReleaseTest : LocalizedTest() {
    @get:Rule val folder = TemporaryFolder()

    @Test fun versionCodesAreUnambiguous() {
        assertEquals(10000,Release.code("1.0.0"))
        assertEquals(10012,Release.code("1.0.12"))
        assertEquals(21502,Release.code("2.15.2"))
        listOf("1.0","0.1.100","1.2.3-beta","1.0.99/other","1.02.0","1.0.0.1","v1.0.0")
            .forEach { value -> assertThrows(IllegalArgumentException::class.java) { Release.code(value) } }
    }
    @Test fun rejectUntrustedRedirectTargets() {
        listOf("https://api.github.com/","https://github.com/","https://release-assets.githubusercontent.com/")
            .forEach { assertTrue(ReleaseClient.allowed(it.toHttpUrl())) }
        listOf("http://github.com/","https://example.org/","https://github.com.example.org/",
            "https://github.com:8443/","https://user@github.com/","https://127.0.0.1/")
            .forEach { assertFalse(ReleaseClient.allowed(it.toHttpUrl())) }
    }
    @Test fun receiveVerifiesAllBytesAndRejectsTruncationOrSubstitution() {
        val content = ByteArray(304753) { (it * 127).toByte() }
        val release = Release("1.2.0",content.size.toLong(),sha256().digest(content).hex(),"")
        val tmp = folder.newFile()
        var received = 0L
        ReleaseClient.receive(content.inputStream(),release,tmp) { received = it }
        assertEquals(release.size,received)
        assertTrue(ReleaseClient.matches(tmp,release))
        for (invalid in listOf(content.dropLast(1).toByteArray(),content.plus(0.toByte()),content.copyOf().apply { set(1,33) })) {
            assertThrows(IllegalArgumentException::class.java) {
                ReleaseClient.receive(invalid.inputStream(),release,tmp) {}
            }
        }
        assertFalse(ReleaseClient.matches(tmp,release))
    }
    @Test fun fixedReleasePathAndLimits() {
        val release = Release("1.2.0",1024,"e".repeat(64),"")
        assertEquals(Release.SITE + "/releases/download/v1.2.0/DuoShelf-Android-1.2.0.apk",release.assetUrl)
        assertThrows(IllegalArgumentException::class.java) { release.copy(size = 129L * MIB) }
        assertThrows(IllegalArgumentException::class.java) { release.copy(digest = "00") }
    }
    @Test fun packageChangeSeparatesBothUpdateChannels() {
        assertEquals("cn.duoshelf", Release.PACKAGE)
        assertEquals(Release.SITE + "/releases/latest/download/cn.duoshelf.json", Release.MANIFEST)
        assertEquals(10200, Release.code("1.2.0"))
        assertThrows(IllegalArgumentException::class.java) { Release("1.1.15", 1, "b".repeat(64), "") }
        for (version in listOf("1.2.0", "1.2.10", "10.0.1")) {
            val name = Release(version, 1, "b".repeat(64), "").filename
            assertNotEquals("DuoShelf-$version.apk", name)
            assertTrue(Release.isCachedApk(name))
            assertTrue(Release.isCachedApk("incoming-$name"))
            assertTrue(Release.isCachedApk("$name.part"))
        }
        for (name in listOf("DuoShelf-1.1.15.apk", "DuoShelf-Android-.apk", "DuoShelf-Android-1.2.0.apk.other",
            "../DuoShelf-Android-1.2.0.apk", "DuoShelf-Android-1.2.0.apk.sha256")) {
            assertFalse(Release.isCachedApk(name))
        }
    }
}
