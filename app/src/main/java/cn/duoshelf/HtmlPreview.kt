package cn.duoshelf

/** A single offline document. Never include a path, server URL or third-party grant in the page. */
internal object HtmlPreview {
    const val BYTES = 2 * MIB
    const val BASE = "https://preview.invalid/"
    private val extensions = setOf("htm", "html", "xhtml")
    fun supports(name: String) = name.substringAfterLast('.', "").lowercase() in extensions

    // Keep the policy ahead of any untrusted markup. In particular a <base> cannot redirect
    // relative references to a server, and an inline style cannot import external files.
    private const val HEAD = """<!doctype html><meta charset="utf-8">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'none'; style-src 'unsafe-inline'; img-src data:; font-src data:; base-uri 'none'; form-action 'none'; frame-src 'none'; object-src 'none'">
<meta name="referrer" content="no-referrer">
<meta http-equiv="x-dns-prefetch-control" content="off">
<meta name="viewport" content="width=device-width, initial-scale=1">
<style>:root iframe,:root frame,:root embed{display:none!important}</style>
"""

    // Chromium can otherwise paint its own error page in a blocked subframe. The policy
    // and the WebView settings enforce the restriction independently of this cosmetic rule.
    fun page(source: String): String = HEAD + source

    private val declaration = Regex("""<meta\b[^>]*?\bcharset\s*=\s*['"]?\s*([a-z0-9._-]+)""", RegexOption.IGNORE_CASE)

    /** Only consider common HTML declarations near the beginning. An explicit choice and BOM win. */
    fun charset(bytes: ByteArray): String? {
        val head = String(bytes, 0, minOf(1024, bytes.size), Charsets.ISO_8859_1)
        return when (declaration.find(head)?.groupValues?.get(1)?.lowercase()) {
            "gbk", "gb2312", "gb18030" -> "GB18030"
            "big5", "big5-hkscs" -> "Big5"
            "windows-1252", "iso-8859-1" -> "windows-1252"
            "windows-1251" -> "windows-1251"
            "shift_jis", "shift-jis", "sjis" -> "Shift_JIS"
            else -> null
        }
    }
}
