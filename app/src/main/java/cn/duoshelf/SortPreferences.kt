package cn.duoshelf

import android.content.SharedPreferences
import java.util.Base64

/** Only an explicit change writes a preference. No directory listing, path or login is stored. */
internal class SortPreferences private constructor(
    private val load: (String) -> String?,
    private val save: (String, String?) -> Unit,
    private val removePrefix: (String) -> Unit
) {
    constructor(values: MutableMap<String, String> = mutableMapOf()) : this(
        values::get,
        { key, value -> if (value == null) values.remove(key) else values[key] = value },
        { prefix -> values.keys.removeAll { it.startsWith(prefix) } }
    )

    constructor(prefs: SharedPreferences) : this(
        { key -> try { prefs.getString(key, null) } catch (_: ClassCastException) { null } },
        { key, value -> prefs.edit().putString(key, value).apply() },
        { prefix ->
            val editor = prefs.edit()
            prefs.all.keys.filter { it.startsWith(prefix) }.forEach { editor.remove(it) }
            editor.apply()
        }
    )

    private fun digest(value: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(sha256().digest(value.toByteArray()))

    private fun remotePrefix(id: String) = "sort.remote.${digest(id)}."

    // The profile can be edited in place. Drop its choices if the host or account changes.
    fun forgetProfile(id: String) = removePrefix(remotePrefix(id))

    private fun key(place: Place): String? = when (place) {
        is Place.Device -> "sort.local." + digest(place.folder.toPath().toAbsolutePath().normalize().toString())
        is Place.Share -> remotePrefix(place.id) + digest(place.share + "\u0000" + place.path)
        is Place.Kind -> if (place.type == Category.RECENT) "recentSortOrder" else "sort.category." + place.type.name
        Place.Bin -> "sort.bin"
        Place.Favorites -> "sort.favorites"
        else -> null
    }

    private fun default(place: Place) =
        SortChoice(if (place == Place.Kind(Category.RECENT)) Order.MODIFIED else Order.NAME)

    fun read(place: Place): SortChoice {
        val raw = key(place)?.let(load) ?: return default(place)
        val label = raw.removePrefix("-")
        val order = Order.entries.firstOrNull { it.name == label } ?: return default(place)
        return SortChoice(order, raw.startsWith('-'))
    }

    fun write(place: Place, choice: SortChoice) {
        val key = key(place) ?: return
        val encoded = if (choice == default(place)) null else (if (choice.reverse) "-" else "") + choice.order.name
        save(key, encoded)
    }
}
