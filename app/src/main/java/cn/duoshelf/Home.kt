package cn.duoshelf

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Environment
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import java.io.File

private data class Shortcut(val title: String, val icon: Glyph, val color: Int, val place: Place)

internal fun MainActivity.section(title: String, action: String? = null, onClick: () -> Unit = {}) = with(ui) {
    row().apply {
        minimumHeight = dp(38)
        flex(label(title, 17, ink, true), 1)
        if (action != null) put(link(action, accent, onClick), WRAP)
    }
}

private fun MainActivity.storageCard(tab: Tab, volume: Volume) = with(ui) {
    val example = (applicationContext as? PrivateStorage)?.privateVolume == volume.root
    val total = if (example) 128L * 1024 * MIB else volume.root.totalSpace
    val free = if (example) 56L * 1024 * MIB else volume.root.usableSpace
    val used = if (total > 0) ((total - free) * 1.0 / total).toFloat().coerceIn(0f, 1f) else 0f
    panel(hero).apply {
        background = ripple(hero, 21)
        put(row().apply {
            put(icon(Glyph.DRIVE, bright), 23, 23)
            flex(label(volume.name, 16, Color.WHITE, true), 9)
            put(label(if (total > 0) msg(R.string.storage_used, (used * 100).toInt()) else msg(R.string.open), 13, pale, true), WRAP)
            put(icon(Glyph.NEXT, pale), 18, 18, left = 5)
        })
        if (total > 0) {
            put(row().apply {
                put(label(formatSize(free), 25, Color.WHITE, true), WRAP)
                flex(label(msg(R.string.free_of, formatSize(total)), 13, pale), 10)
            }, top = 14)
            put(row().apply {
                background = shape(0x33FFFFFF, 5)
                put(View(ctx).apply { background = shape(if (used >= .95f) 0xFFFFB46F.toInt() else bright, 5) },
                    0, 7, used)
                put(View(ctx), 0, 7, 1 - used)
            }, top = 13)
        }
        press { go(tab, Place.Device(volume.root)) }
    }
}

internal fun MainActivity.homePage(tab: Tab): View = with(ui) {
    val root = page()
    root.put(header(tab, if (wide) msg(R.string.file_manager) else msg(R.string.app_name),
        extra = iconButton(Glyph.TUNE, msg(R.string.settings)) { preferences() }))
    val home = if (spread) column() else root
    val remote = if (spread) column() else root
    if (spread) root.put(row().apply {
        gravity = Gravity.TOP
        flex(home)
        flex(remote, 18)
    })
    val list = volumes()
    home.put(storageCard(tab, list.first()), top = 16)
    list.drop(1).forEach { volume ->
        home.put(actionRow(Glyph.DRIVE, volume.name, msg(R.string.free_space, formatSize(volume.root.usableSpace)), blue) {
            go(tab, Place.Device(volume.root))
        }.apply { background = ripple(card, 16) }, top = 9)
    }
    val cols = homeColumns
    val shots = listOf(
        Shortcut(msg(R.string.downloads), Glyph.DOWNLOAD, blue, Place.Device(File(primaryRoot, Environment.DIRECTORY_DOWNLOADS))),
        Shortcut(msg(R.string.pictures), Glyph.IMAGE, green, Place.Kind(Category.PICTURES)),
        Shortcut(msg(R.string.video), Glyph.MOVIE, violet, Place.Kind(Category.VIDEO)),
        Shortcut(msg(R.string.audio), Glyph.MUSIC, rose, Place.Kind(Category.AUDIO)),
        Shortcut(msg(R.string.documents), Glyph.FILE, sky, Place.Kind(Category.DOCS)),
        Shortcut(msg(R.string.archives), Glyph.ARCHIVE, orange, Place.Kind(Category.ARCHIVES)),
        Shortcut(msg(R.string.packages), Glyph.APPS, green, Place.Kind(Category.PACKAGES)),
        Shortcut(msg(R.string.favorites), Glyph.STAR, orange, Place.Favorites))
    home.put(column().apply {
        background = shape(card, 21)
        pad(6, 8)
        shots.chunked(cols).forEach { group ->
            put(row().apply {
                group.forEach { shot ->
                    flex(column().apply {
                        gravity = Gravity.CENTER
                        pad(3, 10)
                        background = ripple(Color.TRANSPARENT, 15)
                        put(token(shot.icon, shot.color), 41, 41)
                        put(label(shot.title, 13, ink, true).apply {
                            gravity = Gravity.CENTER
                            fitCaption()
                        }, top = 6)
                        press { go(tab, shot.place) }
                    })
                }
                repeat(cols - group.size) { flex(View(ctx)) }
            })
        }
    }, top = 13)
    home.put(row().apply {
        flex(actionRow(Glyph.CLOCK, msg(R.string.recent_files), "", sky, false) {
            go(tab, Place.Kind(Category.RECENT))
        }.apply { background = ripple(card, 16) })
        flex(actionRow(Glyph.SPLIT, if (workspace.pair == null) msg(R.string.dual_pane) else msg(R.string.disable_dual), "", accent, false) {
            workspace.select(tab)
            workspace.dual()
            refreshAll()
        }.apply { background = ripple(card, 16) }, 10)
    }, top = 12)
    Updates.offered(this@homePage)?.let { latest ->
        remote.put(actionRow(Glyph.DOWNLOAD, msg(R.string.new_version_found, latest.name),
            if (Updates.ready(ctx,latest)) msg(R.string.update_downloaded) else msg(R.string.view_changes),accent) {
            UpdateActivity.open(ctx)
        }.apply { background = ripple(mint,17) },top=13)
    }
    val profiles = book.profiles()
    remote.put(section(msg(R.string.connections), if (profiles.isEmpty()) msg(R.string.add) else msg(R.string.all)) {
        if (profiles.isEmpty()) addProtocol(tab) else go(tab, Place.NetworkHome)
    }, top = 8)
    remote.put(column().apply {
        background = shape(card, 19)
        pad(4, 4)
        if (profiles.isEmpty()) {
            put(actionRow(Glyph.SERVER, "Windows / NAS", msg(R.string.list_shares_hint), accent) {
                connectionForm(tab, null, Protocol.SMB)
            })
            put(actionRow(Glyph.WEB, msg(R.string.other_servers), "SFTP · FTPS · FTP · WebDAV", blue) { addProtocol(tab) })
        } else {
            profiles.take(3).forEach { put(connectionRow(tab, it)) }
            put(actionRow(Glyph.PLUS, msg(R.string.add_connection), "", accent, false) { addProtocol(tab) })
        }
    })
    val record = workspace.pending
    if (record != null && TransferService.current?.running != true) {
        remote.put(actionRow(Glyph.CLOCK, msg(R.string.resume_transfer), record.remote.name, orange) { resume(record, tab) }
            .apply { background = ripple(card, 18) }, top = 12)
    }
    remote.put(row().apply {
        flex(actionRow(Glyph.MOUNT, msg(R.string.manage_mounts), "", violet, false) { showMounts(tab) }.apply { background = ripple(card, 16) })
        flex(actionRow(Glyph.TRASH, msg(R.string.trash), "", muted, false) { go(tab, Place.Bin) }.apply { background = ripple(card, 16) }, 10)
    }, top = 12)
    if (tv && spread) remote.put(panel().apply {
        put(row().apply {
            put(icon(Glyph.SPLIT), 21, 21)
            flex(label(msg(R.string.remote_control), 15, ink, true), 9)
        })
        put(label(msg(R.string.tv_hint), 13, muted), top = 9)
        put(button(msg(R.string.open_windows), false) { showWindows() }, top = 12)
    }, top = 13)
    root.gap(12)
    val view = scroll(root)
    view.setOnScrollChangeListener { _, _, y, _, _ -> tab.index = y }
    view.post { view.scrollTo(0, tab.index) }
    view
}

internal fun MainActivity.preferences() = actions(msg(R.string.file_settings)) {
    languageOption(this)
    option(Glyph.FOLDER, if (hidden) msg(R.string.hide_dotfiles) else msg(R.string.show_hidden),
        if (hidden) msg(R.string.hidden_visible) else msg(R.string.hidden_invisible)) {
        settings.edit().putBoolean("hidden", !hidden).apply()
        refreshAll()
    }
    option(Glyph.REFRESH, if (liveRefresh) msg(R.string.disable_refresh) else msg(R.string.enable_refresh),
        if (liveRefresh) msg(R.string.refresh_on_hint) else msg(R.string.refresh_off_hint)) {
        settings.edit().putBoolean("liveRefresh", !liveRefresh).apply()
        directories.sync()
        toast(if (liveRefresh) msg(R.string.refresh_on) else msg(R.string.refresh_off))
    }
    val preview = settings.getBoolean("thumbnails",true)
    option(Glyph.IMAGE, if (preview) msg(R.string.disable_thumbnails) else msg(R.string.enable_thumbnails),
        msg(R.string.local_thumbnail_hint)) {
        settings.edit().putBoolean("thumbnails", !preview).apply()
        if (preview) LocalPreview.clear()
        render()
    }
    val policies = linkedMapOf("auto" to msg(R.string.unmetered), "always" to msg(R.string.all_networks), "off" to msg(R.string.no_auto_read))
    val policy = settings.getString("remoteImages", "auto")
    option(Glyph.IMAGE, msg(R.string.remote_thumbnails), policies[policy].orEmpty() + " · " + msg(R.string.memory_only)) {
        actions(msg(R.string.remote_thumbnails)) {
            for ((key, title) in policies) option(if (key == policy) Glyph.CHECK else Glyph.IMAGE, title) {
                settings.edit().putString("remoteImages", key).apply()
                RemoteThumbnail.clear()
                render()
            }
            root.put(ui.label(msg(R.string.thumbnail_policy_hint), 13, ui.muted)
                .apply { pad(9, 8) })
        }
    }
    option(Glyph.DRIVE, msg(R.string.file_access), if (canManage()) msg(R.string.access_granted) else if (android.os.Build.VERSION.SDK_INT < 29) msg(R.string.access_required) else msg(R.string.download_without_access)) {
        if (!canManage()) requestStorage(Place.Device(primaryRoot))
        else startActivity(android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            android.net.Uri.parse("package:$packageName")))
    }
    option(Glyph.MOUNT, msg(R.string.system_mounts), msg(R.string.mount_share_hint)) { showMounts(workspace.current) }
    option(Glyph.TABS, msg(R.string.window_options)) { showWindows() }
    val current = packageManager.getPackageInfo(packageName,0).versionName.orEmpty()
    option(Glyph.DOWNLOAD, msg(R.string.version_updates), msg(R.string.current_release, current)) { UpdateActivity.open(this@preferences) }
    option(Glyph.INFO, msg(R.string.about), msg(R.string.two_way)) {
        android.app.AlertDialog.Builder(this@preferences).setTitle(msg(R.string.app_name))
            .setMessage(msg(R.string.about_text))
            .setPositiveButton(msg(R.string.got_it), null).show()
    }
}

internal fun MainActivity.tasksPage(tab: Tab): View = with(ui) {
    val root = page()
    val history = History(this@tasksPage)
    val entries = history.entries()
    root.put(header(tab, msg(R.string.transfer_center), true))
    val job = TransferService.current
    val record = workspace.pending
    if (job != null && job.view().phase != Phase.COMPLETE) {
        val p = job.view()
        root.put(actionRow(Glyph.TASKS, job.phaseTitle(p) + " · " + job.request.name,
            job.request.route + if (p.phase.terminal) "   ·   " + p.info else "   ·   " + msg(R.string.view_details),
            if (p.phase == Phase.FAILED || p.phase == Phase.RETAINED) orange else accent) {
            TransferActivity.launch(this@tasksPage)
        }.apply { background = ripple(card, 16) }, top = 14)
    }
    if (record != null && job?.running != true) {
        root.put(panel().apply {
            put(badge(msg(R.string.awaiting_resume)), WRAP)
            put(label(record.remote.name, 16, ink, true), top = 13)
            put(label(formatSize(record.completed()) + " / " + formatSize(record.stamp.size), 14, muted), top = 9)
            put(row().apply {
                flex(button(msg(R.string.resume_transfer)) { resume(record, tab) })
                flex(button(msg(R.string.discard_checkpoint), false, true) {
                    confirm(msg(R.string.discard_question), msg(R.string.discard_hint), msg(R.string.discard)) {
                        if (TransferService.current?.running != true) async({ store.discard(record) }) {
                            it.onFailure { error -> toast(error.explain()) }.onSuccess { TransferService.dismiss(); readPending() }
                        }
                    }
                }, 10)
            }, top = 14)
        }, top = 14)
    }
    if (workspace.broken) root.put(button(msg(R.string.clear_bad_checkpoint), false, true) {
        confirm(msg(R.string.clear_checkpoint_question), msg(R.string.clear_checkpoint_hint), msg(R.string.clean)) {
            if (TransferService.current?.running != true) async({ store.forgetBroken() }) { readPending() }
        }
    }, top = 14)
    root.put(section(msg(R.string.completed), if (entries.isEmpty()) null else msg(R.string.clear_history)) {
        confirm(msg(R.string.clear_history_question), msg(R.string.clear_history_hint), msg(R.string.clear)) { history.clear(); render() }
    }, top = 14)
    if (entries.isEmpty()) root.put(panel().apply {
        gravity = Gravity.CENTER
        put(token(Glyph.TASKS), 50, 50)
        put(label(msg(R.string.no_transfers), 16, ink, true), WRAP, top = 12)
        put(label(msg(R.string.transfer_empty_hint), 13, muted), WRAP, top = 7)
        put(row().apply {
            flex(button(msg(R.string.local_files), false) { go(tab, Place.Device(primaryRoot)) })
            flex(button(msg(R.string.connections), false) { go(tab, Place.NetworkHome) }, 8)
        }, top = 18)
    })
    else root.put(column().apply {
        background = shape(card, 18)
        pad(4)
        for (row in entries) {
            val operation = row.operationLabel()
            val route = row.routeLabel()
            val size = row.getLong("size")
            val caption = operation + "   ·   " + route + if (size == 0L && row.isMove()) "" else "   ·   " + formatSize(size)
            val rate = row.getDouble("rate")
            put(actionRow(if (row.needsReview()) Glyph.INFO else Glyph.CHECK, row.historyName(), caption) {
                val hash = row.optString("hash")
                val profile = row.optString("profile")
                val folder = row.optString("folder")
                val local = File(folder.ifEmpty { File(primaryRoot, "Download").path })
                val dest = row.optString("destination", local.path)
                val details = listOf(
                    caption, msg(R.string.saved_destination, dest),
                    row.planLabel() + if (rate > 0) "   ·   " + msg(R.string.speed_value, speed(rate)) else "",
                    row.noteLabel(),
                    if (hash.isNotEmpty()) "SHA-256\n" + hash else ""
                ).filter { it.isNotBlank() }.joinToString("\n\n")
                val dialog = android.app.AlertDialog.Builder(ctx).setTitle(row.historyName())
                    .setMessage(details)
                    .setPositiveButton(msg(R.string.open_directory)) { _, _ ->
                        if (profile.isEmpty()) go(tab, Place.Device(local))
                        else go(tab, Place.Share(profile, row.getString("share"), folder.removePrefix("/").replace('/', '\\')))
                    }.setNegativeButton(msg(R.string.close), null)
                if (hash.isNotEmpty()) dialog.setNeutralButton(msg(R.string.copy_hash)) { _, _ ->
                    getSystemService(android.content.ClipboardManager::class.java).setPrimaryClip(
                        android.content.ClipData.newPlainText("SHA-256", hash))
                }
                dialog.show()
            })
        }
    })
    scroll(root)
}

internal fun MainActivity.resume(record: Record, tab: Tab) {
    val candidates = book.profiles().filter { it.server == record.remote.server }
    val p = candidates.firstOrNull { it.id == record.profileId } ?: candidates.singleOrNull()
    if (p == null && candidates.size > 1) {
        actions(msg(R.string.select_original_account)) {
            for (account in candidates) option(Glyph.SERVER, account.name, account.user) {
                resume(record.copy(profileId = account.id), tab)
            }
        }
        return
    }
    if (p == null) {
        toast(msg(R.string.add_original_server))
        addProtocol(tab)
        return
    }
    val start = { TransferActivity.launch(this, Selection(p.id, record.remote, record.stamp.size,
        record.plan, record.expected, record.localFolder())) }
    if (book.ready(p.id)) start() else connectionForm(tab, p, p.protocol) { start() }
}
