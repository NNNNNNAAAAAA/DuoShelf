package cn.duoshelf

import java.io.Closeable
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** A token is either one temporary viewer grant or one system document mount. */
internal data class PlaybackKey(val profile: String, val remote: Remote, val token: String)

/**
 * Players often open the same URI for probing, then close and reopen for actual
 * playback. Only share within this grant. Never hold the registry lock for I/O.
 */
internal object PlaybackSessions {
    private const val LIMIT = 4
    private const val GRACE_MS = 1500L
    private val sessions = linkedMapOf<PlaybackKey, Entry>()
    private val cleanup = ScheduledThreadPoolExecutor(2) { task ->
        Thread(task, "DuoShelf-release").apply { isDaemon = true }
    }.apply {
        removeOnCancelPolicy = true
        setKeepAliveTime(15, TimeUnit.SECONDS)
        allowCoreThreadTimeOut(true)
    }

    private class Entry(val stream: SmbPlayback) {
        var users = 0
        var timeout: ScheduledFuture<*>? = null
    }

    class Lease(val stream: SmbPlayback, private val release: () -> Unit) : Closeable {
        private var closed = false
        @Synchronized override fun close() {
            if (closed) return
            closed = true
            release()
        }
    }

    @Synchronized fun acquire(key: PlaybackKey, allowed: () -> Boolean, open: () -> Reader): Lease? {
        val existing = sessions[key]
        if (existing == null && sessions.size >= LIMIT) {
            // Further simultaneous grants still work through the direct descriptor.
            val idle = sessions.entries.firstOrNull { it.value.users == 0 } ?: return null
            remove(idle.key)
        }
        val entry = existing ?: Entry(SmbPlayback(allowed, open)).also { sessions[key] = it }
        entry.timeout?.cancel(false)
        entry.timeout = null
        entry.users++
        return Lease(entry.stream) { release(key, entry) }
    }

    @Synchronized private fun release(key: PlaybackKey, entry: Entry) {
        if (sessions[key] !== entry || --entry.users != 0) return
        entry.timeout = cleanup.schedule({
            synchronized(this) {
                if (sessions[key] === entry && entry.users == 0) remove(key)
            }
        }, GRACE_MS, TimeUnit.MILLISECONDS)
    }

    @Synchronized fun revokeProfile(profile: String) {
        sessions.keys.filter { it.profile == profile }.forEach { remove(it) }
    }

    @Synchronized fun revokeToken(token: String) {
        sessions.keys.filter { it.token == token }.forEach { remove(it) }
    }

    private fun remove(key: PlaybackKey) {
        val removed = sessions.remove(key) ?: return
        removed.timeout?.cancel(false)
        removed.stream.revoke()
        cleanup.execute { removed.stream.close() }
    }
}
