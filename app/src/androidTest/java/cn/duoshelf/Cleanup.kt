package cn.duoshelf

import android.content.ContentUris
import android.content.Context
import android.content.Context.MODE_PRIVATE
import android.net.Uri
import android.provider.MediaStore
import java.io.File

private fun Server.fixtureHost() = host == "127.0.0.1" ||
    host == "10.0.2.2" && android.os.Build.HARDWARE in setOf("ranchu", "goldfish")

internal fun Connections.clearTestProfiles(context: Context) {
    check(context.packageName == "cn.duoshelf.qa")
    profiles().filter { it.user == "fixture" && it.server.fixtureHost() }.forEach { disconnect(it.id, true) }
    // A previous instrumentation process can be killed before an asynchronous write reaches disk.
    check(context.getSharedPreferences("connections", MODE_PRIVATE).edit().commit())
}

/** Recover only our signed QA package's own synthetic entries after an interrupted run. */
internal fun recoverFixtures(context: Context) {
    check(context.packageName == "cn.duoshelf.qa")
    val app = context.applicationContext as PrivateApp
    val store = DownloadStore(context)
    val record = store.load()
    if (record != null) {
        check(record.remote.server.fixtureHost() && record.remote.share == "sample")
        if (Uri.parse(record.uri).scheme == "file") {
            val root = File(record.localFolder()).canonicalFile.parentFile!!
            check(root.parentFile == app.filesDir.canonicalFile && root.name.matches(Regex("qa-[a-f0-9-]{36}")))
            app.privateVolume = root
            try { store.discard(record) } finally { app.privateVolume = null }
        } else store.discard(record)
    }
    for (root in app.filesDir.listFiles().orEmpty()) {
        if (root.name.matches(Regex("qa-[a-f0-9-]{36}")) && root.isDirectory &&
            root.parentFile.canonicalFile == app.filesDir.canonicalFile && !java.nio.file.Files.isSymbolicLink(root.toPath()))
            root.deleteRecursively()
    }
    Connections(context).clearTestProfiles(context)
    val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    val resolver = context.contentResolver
    val ids = mutableListOf<Long>()
    resolver.query(collection, arrayOf("_id","_display_name","owner_package_name"),
        "owner_package_name = ? AND _display_name LIKE ?",arrayOf(context.packageName,"DuoShelf-check-%"), null)?.use {
        while (it.moveToNext()) {
            if (it.getString(2) == context.packageName &&
                it.getString(1).matches(Regex("DuoShelf-check-[a-f0-9]{8}( \\([0-9]+\\))?\\.bin"))) ids.add(it.getLong(0))
        }
    }
    for (id in ids) {
        val uri = ContentUris.withAppendedId(collection,id)
        val digest = sha256()
        resolver.openInputStream(uri)!!.use { input ->
            val buffer = ByteArray(64*KIB)
            while (true) {
                val n = input.read(buffer)
                if (n <= 0) break
                digest.update(buffer,0,n)
            }
        }
        check(digest.digest().hex() in listOf(sha256().digest(byteArrayOf(9,8,7,6)).hex(),
            "ba5648f8a9fd25fc6f20d673ff8416fdeecd83cd41d538d3ba2299f4e7aed362"))
        check(resolver.delete(uri,null,null) == 1)
    }
}
