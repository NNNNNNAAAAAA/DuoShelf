package cn.duoshelf

import android.webkit.MimeTypeMap

private val knownTypes = buildMap {
    fun types(mime: String, extensions: String) {
        extensions.split(' ').forEach { put(it, mime) }
    }
    // Vendor MIME tables on Android TV are often incomplete.
    types("audio/mpeg", "mp3 mp2")
    types("audio/mp4", "m4a m4b alac")
    types("audio/aac", "aac adts")
    types("audio/flac", "flac")
    types("audio/x-wav", "wav")
    types("audio/ogg", "ogg oga opus")
    types("audio/x-ms-wma", "wma")
    types("audio/x-ape", "ape")
    types("audio/x-matroska", "mka")
    types("audio/x-aiff", "aiff aif")
    types("audio/x-dsf", "dsf")
    types("audio/x-dff", "dff")
    types("audio/x-wavpack", "wv")
    types("audio/midi", "midi mid")
    types("audio/x-mpegurl", "m3u")
    types("video/mp4", "mp4 m4v")
    types("video/x-matroska", "mkv")
    types("video/webm", "webm")
    types("video/x-msvideo", "avi")
    types("video/quicktime", "mov")
    types("video/mpeg", "mpeg mpg vob")
    types("video/mp2t", "ts mts m2ts")
    types("video/3gpp", "3gp")
    types("video/x-ms-wmv", "wmv")
    types("video/x-flv", "flv")
    types("video/vnd.rn-realvideo", "rm rmvb")
    types("application/vnd.apple.mpegurl", "m3u8")
    types("application/pdf", "pdf")
    types("text/plain", "txt log srt ass lrc nfo")
    types("text/html", "html htm")
    types("application/xhtml+xml", "xhtml")
    types("text/markdown", "md markdown mdown mkd mkdn")
    types("text/csv", "csv")
    types("application/epub+zip", "epub")
    types("application/x-mobipocket-ebook", "mobi")
    types("application/vnd.amazon.mobi8-ebook", "azw3")
    types("application/msword", "doc")
    types("application/vnd.ms-excel", "xls")
    types("application/vnd.ms-powerpoint", "ppt")
    types("application/vnd.openxmlformats-officedocument.wordprocessingml.document", "docx")
    types("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", "xlsx")
    types("application/vnd.openxmlformats-officedocument.presentationml.presentation", "pptx")
    types("image/jpeg", "jpg jpeg jpe jfif")
    types("image/png", "png")
    types("image/webp", "webp")
    types("image/bmp", "bmp")
    types("image/gif", "gif")
    types("image/heic", "heic")
    types("image/heif", "heif")
    types("image/avif", "avif")
}

internal fun knownExtension(type: String) = knownTypes.entries.firstOrNull { it.value == type }?.key

fun mediaType(name: String): String {
    val extension = name.substringAfterLast('.', "").lowercase()
    return knownTypes[extension] ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
        ?: "application/octet-stream"
}

internal fun isPicture(name: String) = name.substringAfterLast('.', "").lowercase() in Category.PICTURES.extensions

internal fun alternativeType(type: String) = when (type.substringBefore('/')) {
    "audio" -> "audio/*"
    "video" -> "video/*"
    "text" -> "text/*"
    "image" -> "image/*"
    else -> "*/*"
}
