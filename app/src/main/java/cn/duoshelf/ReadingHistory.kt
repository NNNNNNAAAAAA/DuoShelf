package cn.duoshelf

import android.content.Context
import java.io.RandomAccessFile
import java.util.Base64

internal enum class Paper { SYSTEM, DAY, SEPIA, NIGHT }

internal data class ReaderStyle(val font: Int = 18, val spacing: Int = 1, val paper: Paper = Paper.SYSTEM,
                                val serif: Boolean = false, val scroll: Boolean = false) {
    fun encode() = listOf(font, spacing, paper.name, serif, scroll).joinToString("|")

    companion object {
        fun decode(raw: String?): ReaderStyle = runCatching {
            val p = requireNotNull(raw).split('|')
            require(p.size == 5)
            ReaderStyle(p[0].toInt().coerceIn(12, 32), p[1].toInt().coerceIn(0, 2),
                Paper.valueOf(p[2]), p[3].toBooleanStrict(), p[4].toBooleanStrict())
        }.getOrDefault(ReaderStyle())
    }
}

/** A position in the document, independent of screen dimensions and font metrics.
 * For a fixed-layout PDF only part (the zero-based sheet number) is used. */
internal data class ReadingMark(val chapter: Int = 0, val part: Int = 0, val offset: Int = 0,
                                val encoding: String = "") {
    fun encode() = listOf(chapter, part, offset, TextPreview.encodings.indexOf(encoding)).joinToString("|")

    companion object {
        fun decode(raw: String): ReadingMark? = runCatching {
            val n = raw.split('|').map(String::toInt)
            require(n.size == 4 && n.all { it in 0..10_000_000 })
            ReadingMark(n[0], n[1], n[2], TextPreview.encodings[n[3]])
        }.getOrNull()
    }
}

/** Neither names, account details, document text nor external content URIs enter preferences. */
internal data class ReadingKey(val key: String, val stamp: String) {
    companion object {
        private fun id(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        private fun hash(value: String) = id(sha256().digest(value.toByteArray()))
        fun profilePrefix(profile: String) = "r." + hash(profile) + "."

        // A directory listing and a favorite can give different timestamps for the same book.
        // For remote books reuse the verified digest already computed while making the snapshot.
        fun of(file: ViewerFile, copy: PreparedDocument): ReadingKey? {
            val key = when {
                file.incoming != null -> return null
                file.local != null -> "l." + hash(file.local.toPath().toAbsolutePath().normalize().toString())
                file.remote != null && file.profile != null -> with(file.remote) {
                    profilePrefix(file.profile) + hash(listOf(server.protocol.name, server.host,
                        server.port.toString(), share, path).joinToString("\u0000"))
                }
                else -> return null
            }
            copy.remoteDigest?.let { return ReadingKey(key, hash(key + ":" + it)) }
            val digest = sha256()
            with(file.item) {
                digest.update(listOf(size, modified, writtenTicks, etag).joinToString("\u0000").toByteArray())
            }
            RandomAccessFile(copy.path, "r").use { input ->
                val length = input.length()
                val buffer = ByteArray(4096)
                val tail = (length - buffer.size).coerceAtLeast(0)
                for (start in setOf(0L, tail / 2, tail)) {
                    val count = minOf(length - start, buffer.size.toLong()).toInt()
                    input.seek(start)
                    input.readFully(buffer, 0, count)
                    digest.update(buffer, 0, count)
                }
            }
            copy.check()
            return ReadingKey(key, id(digest.digest()))
        }
    }
}

internal class ReadingHistory private constructor(
    private val load: (String) -> String?,
    private val all: () -> Map<String, *>,
    private val write: (String?, String?, List<String>) -> Unit
) {
    constructor(values: MutableMap<String, String>) : this(values::get, { values }, { key, value, remove ->
        remove.forEach(values::remove)
        if (key != null && value != null) values[key] = value
    })

    private constructor(prefs: android.content.SharedPreferences) : this(
        { key -> try { prefs.getString(key, null) } catch (_: ClassCastException) { null } },
        { prefs.all },
        { key, value, remove ->
            val editor = prefs.edit()
            remove.forEach { editor.remove(it) }
            if (key != null) editor.putString(key, value)
            editor.apply()
        }
    )

    constructor(context: Context) : this(context.getSharedPreferences("reading", Context.MODE_PRIVATE))

    var style: ReaderStyle
        get() = ReaderStyle.decode(load("style"))
        set(value) = write("style", value.encode(), emptyList())

    fun read(id: ReadingKey?): ReadingMark? {
        val record = load(id?.key ?: return null)?.split(':', limit = 3) ?: return null
        if (record.size != 3 || record[1] != id.stamp) return null
        return ReadingMark.decode(record[2])
    }

    /** Called only after a page is displayed. A canceled or broken open must not erase a good position. */
    fun save(id: ReadingKey?, mark: ReadingMark) {
        if (id == null) return
        val old = load(id.key)
        val data = id.stamp + ":" + mark.encode()
        if (old?.substringAfter(':') == data) return
        val other = if (old == null) all().filterKeys { it != "style" } else emptyMap<String, String>()
        val expired = if (other.size < LIMIT) emptyList() else other.entries.sortedBy {
            (it.value as? String)?.substringBefore(':')?.toLongOrNull() ?: 0L
        }.take(other.size - LIMIT + 1).map { it.key }
        write(id.key, System.currentTimeMillis().toString() + ":" + data, expired)
    }

    fun forgetProfile(profile: String) {
        val prefix = ReadingKey.profilePrefix(profile)
        val keys = all().keys.filter { it.startsWith(prefix) }
        if (keys.isNotEmpty()) write(null, null, keys)
    }

    companion object { const val LIMIT = 300 }
}
