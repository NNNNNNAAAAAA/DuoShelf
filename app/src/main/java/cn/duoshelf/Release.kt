package cn.duoshelf

import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit

/** Only stable, strictly increasing versions from this repository are offered. */
internal data class Release(val name: String, val size: Long, val digest: String, val notes: String) {
    val code = code(name)
    val filename get() = apkName(name)
    val assetUrl get() = "$SITE/releases/download/v$name/$filename"
    init {
        require(code >= FIRST_VERSION)
        require(size in 1..128L * MIB && digest.matches(Regex("[a-f0-9]{64}")))
    }

    fun json(): String = JSONObject().put("packageName", PACKAGE).put("version", name).put("versionCode", code)
        .put("size",size).put("sha256",digest).put("notes",notes).toString()

    companion object {
        const val REPO = "NNNNNNAAAAAA/DuoShelf"
        const val SITE = "https://github.com/$REPO"
        const val API = "https://api.github.com/repos/$REPO/releases/latest"
        // Versions through 1.1.15 only accept the old asset name and duoshelf.json.
        // Keep both channels disjoint so they never prefetch an incompatible APK.
        const val PACKAGE = "cn.duoshelf"
        private const val FIRST_VERSION = 10200
        const val MANIFEST = "$SITE/releases/latest/download/$PACKAGE.json"
        private fun apkName(name: String) = "DuoShelf-Android-$name.apk"
        private val cachedName = Regex("""(?:incoming-)?DuoShelf-Android-[0-9]+[.][0-9]+[.][0-9]+[.]apk(?:[.]part)?""")
        fun isCachedApk(name: String) = cachedName.matches(name)
        fun code(name: String): Int {
            require(Regex("(0|[1-9][0-9]{0,3})\\.(0|[1-9][0-9]?)\\.(0|[1-9][0-9]?)").matches(name))
            val (major,minor,patch) = name.split('.').map { it.toInt() }
            return major * 10_000 + minor * 100 + patch
        }
        fun parse(json: String): Release {
            val obj = JSONObject(json)
            require(obj.getString("packageName") == PACKAGE)
            val release = Release(obj.getString("version"),obj.getLong("size"),
                obj.getString("sha256"), obj.optString("notes").take(1500))
            require(obj.getInt("versionCode") == release.code)
            return release
        }
        fun fromApi(json: String): Release {
            val obj = JSONObject(json)
            require(!obj.getBoolean("draft") && !obj.getBoolean("prerelease"))
            val tag = obj.getString("tag_name")
            require(tag.startsWith('v'))
            val name = tag.drop(1)
            require(code(name) >= FIRST_VERSION)
            val assets = obj.getJSONArray("assets")
            val asset = (0 until assets.length()).map { assets.getJSONObject(it) }
                .single { it.getString("name") == apkName(name) }
            require(asset.getString("state") == "uploaded")
            val digest = asset.getString("digest")
            require(digest.startsWith("sha256:"))
            val release = Release(name,asset.getLong("size"),digest.drop(7),obj.optString("body").take(1500))
            require(asset.getString("browser_download_url") == release.assetUrl)
            return release
        }
    }
}

internal object ReleaseClient {
    private val hosts = setOf("api.github.com","github.com","release-assets.githubusercontent.com",
        "objects.githubusercontent.com","github-releases.githubusercontent.com")
    private val client by lazy {
        OkHttpClient.Builder().connectTimeout(10,TimeUnit.SECONDS).readTimeout(25,TimeUnit.SECONDS)
            .callTimeout(4,TimeUnit.MINUTES).followRedirects(false).followSslRedirects(false).build()
    }
    fun allowed(url: HttpUrl) = url.isHttps && url.host in hosts && url.port == 443 &&
        url.username.isEmpty() && url.password.isEmpty()

    private fun <T> read(link: String, consume: (InputStream) -> T): T {
        var url = Request.Builder().url(link).build().url
        repeat(5) {
            require(allowed(url))
            val request = Request.Builder().url(url).header("User-Agent","DuoShelf-Android")
                .header("Accept-Encoding","identity").build()
            client.newCall(request).execute().use { response ->
                if (response.isRedirect) {
                    url = url.resolve(response.header("Location") ?: "") ?: throw IOException(msg(R.string.update_url_invalid))
                } else {
                    if (response.code != 200) throw IOException("HTTP " + response.code)
                    return consume(response.body!!.byteStream())
                }
            }
        }
        throw IOException(msg(R.string.update_redirects))
    }

    private fun metadata(link: String) = read(link) { input ->
        val output = ByteArrayOutputStream()
        val block = ByteArray(8192)
        while (true) {
            val n = input.read(block)
            if (n <= 0) break
            if (output.size() + n > 256 * KIB) throw IOException(msg(R.string.update_data_limit))
            output.write(block,0,n)
        }
        output.toString("UTF-8")
    }
    fun latest(): Release = try { Release.fromApi(metadata(Release.API)) }
        catch (_: Exception) { Release.parse(metadata(Release.MANIFEST)) }

    fun download(release: Release, destination: File, progress: (Long) -> Unit) =
        read(release.assetUrl) { input -> receive(input,release,destination,progress) }

    fun receive(input: InputStream, release: Release, file: File, progress: (Long) -> Unit) {
        val hash = sha256()
        val block = ByteArray(128 * KIB)
        var received = 0L
        file.outputStream().use { output ->
            while (true) {
                val n = input.read(block)
                if (n < 0) break
                received += n
                require(received <= release.size)
                output.write(block,0,n)
                hash.update(block,0,n)
                progress(received)
            }
            output.fd.sync()
        }
        require(received == release.size && hash.digest().hex() == release.digest) { msg(R.string.update_invalid) }
    }
    fun matches(file: File, release: Release): Boolean {
        if (!file.isFile || file.length() != release.size) return false
        val digest = sha256()
        file.inputStream().buffered().use { input ->
            val bytes = ByteArray(128 * KIB)
            while (true) {
                val n = input.read(bytes)
                if (n < 0) break
                digest.update(bytes,0,n)
            }
        }
        return digest.digest().hex() == release.digest
    }
}
