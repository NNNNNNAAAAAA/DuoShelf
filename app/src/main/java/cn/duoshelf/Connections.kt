package cn.duoshelf

import android.content.Context
import android.provider.DocumentsContract
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import org.json.JSONObject
import java.nio.CharBuffer
import java.security.KeyStore
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class Profile(
    val id: String,
    val name: String,
    val server: Server,
    val user: String,
    val domain: String = "",
    val root: String = "",
    val pin: String = "",
    val saved: Boolean = false
) {
    val protocol get() = server.protocol
    val isSmb get() = protocol == Protocol.SMB
    val firstShare get() = if (isSmb) root.substringBefore('\\') else protocol.name
    val firstFolder get() = if (isSmb) root.substringAfter('\\', "") else root
    val aad get() = listOf(id, protocol.name, server.host, server.port.toString(), user, domain, pin)
        .joinToString("\u0000").toByteArray()
    init {
        require(name.isNotBlank() && user.isNotBlank())
        require(root.isEmpty() || root.split('\\').all(::validName)) { msg(R.string.invalid_start_folder) }
    }
}

data class Mount(val id: String, val profile: String, val share: String, val path: String, val title: String)

private object PhoneKey {
    private const val ALIAS = "duoshelf.connection.v1"
    @Synchronized private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build())
            generateKey()
        }
    }

    fun seal(profile: Profile, password: CharArray): String {
        val encoded = Charsets.UTF_8.encode(CharBuffer.wrap(password))
        val data = ByteArray(encoded.remaining()).also { encoded.get(it) }
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key())
            cipher.updateAAD(profile.aad)
            return Base64.getEncoder().encodeToString(cipher.iv + cipher.doFinal(data))
        } finally {
            data.fill(0)
            if (encoded.hasArray()) encoded.array().fill(0)
            password.fill('\u0000')
        }
    }

    fun open(profile: Profile, value: String): CharArray {
        val message = Base64.getDecoder().decode(value)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, message, 0, 12))
        cipher.updateAAD(profile.aad)
        val bytes = cipher.doFinal(message, 12, message.size - 12)
        return try {
            val decoded = Charsets.UTF_8.decode(java.nio.ByteBuffer.wrap(bytes))
            val password = CharArray(decoded.remaining())
            decoded.get(password)
            if (decoded.hasArray()) decoded.array().fill('\u0000')
            password
        } finally { bytes.fill(0) }
    }
}

/** Shared by the file manager and system document provider, in the same process. */
class Connections(context: Context) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("connections", Context.MODE_PRIVATE)

    companion object {
        private val sessions = ConcurrentHashMap<String, Login>()
        private val events = java.util.concurrent.atomic.AtomicLong()
        internal val revision get() = events.get()
    }

    private fun saved(key: String) = prefs.getString(key, null)?.let(::JSONObject)
    fun profile(id: String): Profile? = saved("profile.$id")?.run {
        val protocol = Protocol.valueOf(getString("protocol"))
        Profile(id, getString("name"), Server(getString("host"), getInt("port"), protocol),
            getString("user"), optString("domain"), optString("root"), optString("pin"), has("box"))
    }
    fun profiles() = prefs.all.keys.filter { it.startsWith("profile.") }
        .mapNotNull { profile(it.removePrefix("profile.")) }.sortedBy { it.name.lowercase() }

    fun ready(id: String) = sessions.containsKey(id) || profile(id)?.saved == true
    fun login(id: String): Login {
        sessions[id]?.let { return it.duplicate() }
        val p = profile(id) ?: throw RemoteProblem(msg(R.string.connection_missing))
        val box = saved("profile.$id")?.optString("box").orEmpty()
        if (box.isEmpty()) throw RemoteProblem(msg(R.string.sign_in_manager))
        val secret = try { PhoneKey.open(p, box) }
            catch (_: Exception) { throw RemoteProblem(msg(R.string.password_unlock_failed)) }
        return Login(p.server, p.user, p.domain, secret, p.pin)
    }

    fun remember(p: Profile, login: Login) {
        require(p.server == login.server && p.user == login.user && p.pin == login.pin)
        val objectValue = JSONObject().apply {
            put("name", p.name)
            put("host", p.server.host)
            put("port", p.server.port)
            put("protocol", p.protocol.name)
            put("user", p.user)
            put("domain", p.domain)
            put("root", p.root)
            put("pin", p.pin)
            if (p.saved) put("box", PhoneKey.seal(p, login.secret()))
        }
        val old = profile(p.id)
        if (old != null && !old.aad.contentEquals(p.aad)) {
            unmountAll(p.id)
            OpenFiles.revoke(p.id)
            forgetFilePreferences(p.id)
        }
        check(prefs.edit().putString("profile." + p.id, objectValue.toString()).commit())
        if (old != null && (!old.aad.contentEquals(p.aad) || old.root != p.root)) {
            FavoriteStore(app).prune(p.id, p.takeIf { old.aad.contentEquals(p.aad) })
        }
        sessions.put(p.id, login.duplicate())?.close()
        rootsChanged()
    }

    private fun forgetFilePreferences(id: String) {
        SortPreferences(app.getSharedPreferences("manager", Context.MODE_PRIVATE)).forgetProfile(id)
        ReadingHistory(app).forgetProfile(id)
    }

    internal fun releaseSession(id: String) { sessions.remove(id)?.close() }

    fun disconnect(id: String, remove: Boolean = false) {
        unmountAll(id)
        OpenFiles.revoke(id)
        sessions.remove(id)?.close()
        val key = "profile.$id"
        val obj = saved(key) ?: return
        obj.remove("box")
        if (remove) {
            prefs.edit().remove(key).apply()
            FavoriteStore(app).prune(id)
            forgetFilePreferences(id)
        } else prefs.edit().putString(key, obj.toString()).apply()
        rootsChanged()
    }

    fun mounts(): List<Mount> = prefs.all.keys.filter { it.startsWith("mount.") }.mapNotNull { key ->
        saved(key)?.run {
            Mount(key.removePrefix("mount."), getString("profile"), getString("share"), getString("path"), getString("title"))
        }
    }
    fun mounted(id: String) = prefs.contains("mount." + id)
    fun mount(p: Profile, share: String, path: String): Mount {
        require(p.isSmb && ready(p.id) && validName(share) && (path.isEmpty() || path.split('\\').all(::validName)))
        mounts().firstOrNull { it.profile == p.id && it.share == share && it.path == path }?.let { return it }
        val id = UUID.randomUUID().toString()
        val title = if (path.isEmpty()) share else path.substringAfterLast('\\')
        val item = Mount(id, p.id, share, path, title)
        val value = JSONObject().put("profile", p.id).put("share", share).put("path", path).put("title", title)
        prefs.edit().putString("mount.$id", value.toString()).apply()
        rootsChanged()
        return item
    }
    fun unmount(id: String) {
        prefs.edit().remove("mount.$id").apply()
        PlaybackSessions.revokeToken("mount/$id")
        rootsChanged()
    }
    private fun unmountAll(profile: String) {
        mounts().filter { it.profile == profile }.forEach { unmount(it.id) }
    }
    private fun rootsChanged() {
        events.incrementAndGet()
        app.contentResolver.notifyChange(DocumentsContract.buildRootsUri(app.packageName + ".documents"), null)
    }
}
