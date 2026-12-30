package cn.duoshelf

import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request.Builder
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.RequestBody
import okio.BufferedSink
import java.io.OutputStream
import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.StringReader
import java.net.Proxy
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import javax.xml.parsers.DocumentBuilderFactory

internal class Dav(private val login: Login, private val client: OkHttpClient = http) {
    companion object {
        private val http = OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS)
            .followRedirects(false).followSslRedirects(false)
            .proxy(Proxy.NO_PROXY).build()
        private val properties = """<?xml version="1.0" encoding="utf-8"?>
            <D:propfind xmlns:D="DAV:"><D:prop><D:resourcetype/><D:getcontentlength/>
            <D:getlastmodified/><D:getetag/></D:prop></D:propfind>"""
            .toRequestBody("application/xml; charset=utf-8".toMediaType())
    }
    // A lost response must never replay a destructive operation, even after Retry-After: 0.
    private val once by lazy { client.newBuilder().retryOnConnectionFailure(false).build() }
    private val noReplay = object : RequestBody() {
        override fun contentType() = null
        override fun contentLength() = 0L
        override fun isOneShot() = true
        override fun writeTo(sink: BufferedSink) = Unit
    }
    private data class Meta(val item: Item, val etag: String)
    private fun url(path: String, folder: Boolean): HttpUrl {
        val url = HttpUrl.Builder().scheme(if (login.server.protocol == Protocol.DAVS) "https" else "http")
            .host(login.server.host).port(login.server.port)
        path.trim('/').split('/').filter { it.isNotEmpty() }.forEach { url.addPathSegment(it) }
        if (folder) url.addPathSegment("")
        return url.build()
    }

    private fun send(request: Builder): Response {
        val secret = login.secret()
        val credentials = try { Credentials.basic(login.user, String(secret), Charsets.UTF_8) }
            finally { secret.fill('\u0000') }
        val call = request.header("Authorization", credentials).header("Accept-Encoding", "identity").build()
        val transport = if (call.method == "DELETE") once else client
        val response = transport.newCall(call).execute()
        if (!response.isSuccessful) {
            val status = response.code
            response.close()
            throw RemoteProblem(when (status) {
                401, 403 -> msg(R.string.dav_denied)
                301, 302, 307, 308 -> msg(R.string.dav_redirect)
                404 -> msg(R.string.dav_missing)
                412 -> msg(R.string.remote_changed)
                else -> msg(R.string.dav_request_failed, status)
            })
        }
        return response
    }

    private fun properties(path: String, folder: Boolean): List<Meta> {
        val root = url(path, folder)
        val base = root.pathSegments.filter(String::isNotEmpty)
        val request = Builder().url(root).header("Depth", if (folder) "1" else "0").method("PROPFIND", properties)
        val xml = send(request).use { response ->
            if (response.code != 207) throw RemoteProblem(msg(R.string.dav_multistatus))
            val input = response.body!!.byteStream()
            val out = ByteArrayOutputStream()
            val chunk = ByteArray(16 * KIB)
            while (true) {
                val n = input.read(chunk)
                if (n <= 0) break
                if (out.size() + n > 12 * MIB) throw RemoteProblem(msg(R.string.dav_folder_large))
                out.write(chunk, 0, n)
            }
            out.toString("UTF-8").removePrefix("\uFEFF")
        }
        // Decode as UTF-8 before parsing so encoding declarations can't hide a DTD.
        if (xml.contains("<!DOCTYPE", true) || xml.contains("<!ENTITY", true))
            throw RemoteProblem(msg(R.string.dav_xml))
        val parser = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            isExpandEntityReferences = false
        }.newDocumentBuilder()
        parser.setEntityResolver { _, _ -> throw RemoteProblem(msg(R.string.xml_external)) }
        val doc = parser.parse(InputSource(StringReader(xml)))
        val nodes = doc.getElementsByTagNameNS("DAV:", "response")
        fun Element.prop(tag: String) = getElementsByTagNameNS("DAV:", tag).item(0)?.textContent?.trim().orEmpty()
        val output = mutableListOf<Meta>()
        for (i in 0 until nodes.length) {
            val entry = nodes.item(i) as Element
            val href = root.resolve(entry.prop("href")) ?: continue
            if (href.host != root.host || href.scheme != root.scheme || href.port != root.port) continue
            val parts = href.pathSegments.filter(String::isNotEmpty)
            if (folder && parts.dropLast(1) != base || !folder && parts != base) continue
            val name = parts.lastOrNull() ?: continue
            if (!validName(name)) continue
            val directory = entry.getElementsByTagNameNS("DAV:", "collection").length > 0
            val size = entry.prop("getcontentlength").toLongOrNull() ?: if (directory) 0 else -1
            val modified = runCatching { ZonedDateTime.parse(entry.prop("getlastmodified"),
                DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() }.getOrDefault(0L)
            val tag = entry.prop("getetag").takeIf { it.length <= 512 }.orEmpty()
            output += Meta(Item(name, directory, size, modified, etag = tag), tag)
        }
        return output
    }
    private fun update(request: Builder, vararg codes: Int) {
        send(request).use {
            if (it.code !in codes) throw RemoteProblem(msg(R.string.dav_unconfirmed, it.code))
        }
    }

    fun mkdir(path: String) = update(Builder().url(url(path, true)).header("If-None-Match", "*")
        .method("MKCOL", null), 201)

    fun put(path: String, length: Long, content: (OutputStream) -> Unit) {
        val data = object : RequestBody() {
            override fun contentType() = "application/octet-stream".toMediaType()
            override fun contentLength() = length
            override fun isOneShot() = true
            override fun writeTo(sink: BufferedSink) = content(sink.outputStream())
        }
        update(Builder().url(url(path, false)).header("If-None-Match", "*").put(data), 201, 204, 200)
    }

    fun move(path: String, to: String, directory: Boolean) = update(Builder().url(url(path, directory))
        .header("Destination", url(to, directory).toString()).header("Overwrite", "F")
        .method("MOVE", null), 201, 204)

    fun requireStrongTag(tag: String) {
        if (tag.length < 2 || !tag.startsWith('"') || !tag.endsWith('"') ||
            tag.drop(1).dropLast(1).any { it == '"' || it <= ' ' || it.code == 127 })
            throw RemoteProblem(msg(R.string.dav_etag))
    }

    fun remove(path: String, tag: String) {
        requireStrongTag(tag)
        update(Builder().url(url(path, false)).header("If-Match", tag).delete(noReplay), 200, 204)
    }

    fun list(path: String) = properties(path, true).map { it.item }
    fun reader(path: String): Reader = object : StreamReader() {
        private var tag = ""
        private var size = -1L
        override fun stamp(): Stamp {
            resetStream()
            val meta = properties(path, false).singleOrNull() ?: throw RemoteProblem(msg(R.string.dav_incomplete))
            if (meta.item.folder || meta.item.size < 0) throw RemoteProblem(msg(R.string.dav_no_length))
            tag = meta.etag
            size = meta.item.size
            return Stamp(size, meta.item.modified, 0, 0, 0, tag)
        }
        override fun streamAt(position: Long): InputStream {
            val request = Builder().url(url(path, false)).get()
            if (position > 0) request.header("Range", "bytes=$position-")
            if (tag.startsWith('"') && tag.endsWith('"')) request.header("If-Match", tag)
            val response = send(request)
            val range = response.header("Content-Range").orEmpty()
            val valid = when (response.code) {
                200 -> position == 0L
                206 -> range == "bytes " + position + "-" + (size - 1) + "/" + size
                else -> false
            }
            if (!valid) {
                response.close()
                throw RemoteProblem(msg(R.string.dav_range))
            }
            return response.body!!.byteStream()
        }
    }
}
