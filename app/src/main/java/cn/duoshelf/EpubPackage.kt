package cn.duoshelf

import org.xml.sax.Attributes
import java.net.URLDecoder

/** Allow the common HTML5/XHTML doctype but never hand it, a DTD or entity declarations to SAX. */
internal fun normalizeEpubXml(raw: String): String {
    require("<!ENTITY" !in raw) { msg(R.string.ebook_entity) }
    val start = raw.indexOf("<!DOCTYPE")
    val text = if (start < 0) raw else {
        val end = raw.indexOf('>', start)
        require(end in start + 10..start + 1024 && raw.substring(start + 9, end).none { it in "[]<" }) {
            msg(R.string.ebook_declaration)
        }
        raw.removeRange(start, end + 1)
    }
    if ('&' !in text) return text
    return namedEntity.replace(text) { match ->
        when (val entity = match.groupValues[1]) {
            "amp", "quot", "apos", "lt", "gt" -> match.value
            else -> htmlEntity(entity) ?: "&amp;$entity;"
        }
    }
}

internal fun htmlEntity(name: String): String? = when (name) {
    "amp" -> "&"
    "apos" -> "'"
    "quot" -> "\""
    "lt" -> "<"
    "gt" -> ">"
    "nbsp", "ensp", "emsp", "thinsp" -> " "
    "mdash" -> "—"
    "ndash" -> "–"
    "lsquo" -> "‘"
    "rsquo" -> "’"
    "ldquo" -> "“"
    "rdquo" -> "”"
    "hellip" -> "…"
    "copy" -> "©"
    "middot" -> "·"
    "bull" -> "•"
    "shy" -> ""
    else -> null
}

private val namedEntity = Regex("&([a-zA-Z][a-zA-Z0-9]{1,14});")
private val spaces = Regex("\\s+")
private fun String.clean() = trim().replace(spaces, " ").take(120)
internal fun Attributes.local(key: String) =
    (0 until length).firstOrNull { getLocalName(it) == key }?.let { getValue(it) }.orEmpty()

/** Resolve one publication resource. Never open an absolute URL or decode a path twice. */
internal fun epubPath(from: String, href: String): String? {
    if (href.length !in 1..2048 || from.length > 2048) return null
    val link = href.trim().substringBefore('#').substringBefore('?')
    if (link.isEmpty() || link.startsWith('/') || '\\' in link || ':' in link) return null
    val parts = if ('/' in from) from.substringBeforeLast('/').split('/').toMutableList() else mutableListOf()
    for (segment in link.split('/')) {
        val value = try { URLDecoder.decode(segment.replace("+", "%2B"), "UTF-8") }
            catch (_: IllegalArgumentException) { return null }
        if (value.any { it < ' ' || it in "/\\:\uFFFD" }) return null
        when (value) {
            ".", "" -> continue
            ".." -> if (parts.isEmpty()) return null else parts.removeAt(parts.lastIndex)
            else -> parts.add(value)
        }
        if (parts.size > 64) return null
    }
    return parts.joinToString("/").takeIf { it.length in 1..2048 }
}

internal data class EpubChapter(val path: String, override val label: String) : BookChapter
internal data class EpubPackage(val title: String, val author: String, val chapters: List<EpubChapter>,
                                val pictures: Set<String>) {
    private data class Resource(val path: String, val type: String)
    companion object {
        private val html = setOf("application/xhtml+xml", "text/html", "application/xml")
        private val images = setOf("image/jpeg", "image/png", "image/gif", "image/webp", "image/avif")

        fun read(parts: DocumentParts): EpubPackage {
            var root: String? = null
            parts.parse("META-INF/container.xml", begin = { tag, a ->
                if (tag == "rootfile" && root == null) {
                    root = epubPath("", a.local("full-path"))?.takeIf(parts::has)
                }
            })
            val opf = root ?: throw LocalFailure(msg(R.string.epub_metadata))
            val encrypted = HashSet<String>()
            if (parts.has("META-INF/encryption.xml")) {
                parts.parse("META-INF/encryption.xml", begin = { tag, a ->
                    if (tag == "CipherReference") epubPath("", a.local("URI"))?.let(encrypted::add)
                })
            }
            require(opf !in encrypted) { msg(R.string.ebook_encrypted) }
            val items = LinkedHashMap<String, Resource>()
            val order = ArrayList<Pair<String, Boolean>>()
            val title = StringBuilder()
            val author = StringBuilder()
            var capture: StringBuilder? = null
            var nav: String? = null
            var ncx = ""
            var section = ""
            parts.parse(opf, begin = { tag, a ->
                when {
                    tag in setOf("metadata", "manifest", "spine") -> {
                        section = tag
                        if (tag == "spine") ncx = a.local("toc")
                    }
                    section == "metadata" && tag == "title" && title.isEmpty() -> capture = title
                    section == "metadata" && tag == "creator" && author.isEmpty() -> capture = author
                    section == "manifest" && tag == "item" -> {
                        val id = a.local("id")
                        val path = epubPath(opf, a.local("href"))
                        if (path != null && id.length in 1..512) {
                            require(items.size < 20_000 && id !in items) { msg(R.string.ebook_resources) }
                            items[id] = Resource(path, a.local("media-type").substringBefore(';').trim().lowercase())
                            if ("nav" in a.local("properties").split(spaces)) nav = path
                        }
                    }
                    section == "spine" && tag == "itemref" -> {
                        require(order.size < 4096) { msg(R.string.ebook_chapter_limit) }
                        order.add(a.local("idref") to !a.local("linear").equals("no", true))
                    }
                }
            }, text = { text ->
                capture?.let { if (it.length < 512) it.append(text.take(512 - it.length)) }
            }, end = { tag ->
                if (tag == "title" || tag == "creator") capture = null
                if (tag == section) section = ""
            })
            val toc = nav ?: items[ncx]?.path ?: items.values.firstOrNull {
                it.type == "application/x-dtbncx+xml"
            }?.path
            val titles = if (toc != null && toc !in encrypted && parts.has(toc)) {
                try { chapterNames(parts, toc, nav == null) }
                catch (stop: Stopped) { throw stop }
                catch (_: Exception) { emptyMap() } // The spine, not the optional navigation file, defines order.
            } else emptyMap()
            val readable = order.mapNotNull { (id, linear) ->
                val item = items[id] ?: return@mapNotNull null
                if (item.type !in html || !parts.has(item.path)) return@mapNotNull null
                require(item.path !in encrypted) { msg(R.string.ebook_body_encrypted) }
                item.path to linear
            }
            val primary = readable.filter { it.second }.ifEmpty { readable }
            require(primary.isNotEmpty()) { msg(R.string.epub_no_text) }
            val chapters = primary.mapIndexed { i, (path, _) ->
                EpubChapter(path, titles[path] ?: msg(R.string.chapter_number, i + 1))
            }
            return EpubPackage(title.toString().clean(), author.toString().clean(), chapters, items.values
                .filter { it.type in images && it.path !in encrypted }.map { it.path }.toSet())
        }

        private fun chapterNames(parts: DocumentParts, path: String, ncx: Boolean): Map<String, String> {
            val result = LinkedHashMap<String, String>()
            val label = StringBuilder()
            var toc = false
            var href: String? = null
            var reading = false
            fun save() {
                val key = href
                val value = label.toString().clean()
                if (key != null && value.isNotEmpty() && result.size < 4096) result.putIfAbsent(key, value)
                label.setLength(0)
                href = null
                reading = false
            }
            parts.parse(path, begin = { tag, a ->
                when {
                    ncx && tag == "navLabel" -> { reading = true; label.setLength(0) }
                    ncx && tag == "content" -> { href = epubPath(path, a.local("src")); save() }
                    !ncx && tag == "nav" -> toc = "toc" in a.local("type").split(spaces) || a.local("role") == "doc-toc"
                    !ncx && toc && tag == "a" -> {
                        reading = true
                        href = epubPath(path, a.local("href"))
                    }
                }
            }, text = { s -> if (reading && label.length < 512) label.append(s.take(512 - label.length)) },
                end = { tag ->
                    if (ncx && tag == "navLabel") reading = false
                    if (!ncx && toc && tag == "a") save()
                    if (tag == "nav") toc = false
                })
            return result
        }
    }
}
