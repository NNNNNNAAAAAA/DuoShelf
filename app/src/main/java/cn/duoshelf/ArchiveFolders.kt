package cn.duoshelf

import android.app.AlertDialog
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.ListView
import java.io.File

internal fun MainActivity.folderLabel(folder: File): String {
    val volume = volumes().firstOrNull { folder.toPath().startsWith(it.root.toPath()) } ?: return folder.path
    val relative = folder.relativeTo(volume.root).path
    return volume.name + if (relative.isEmpty()) "" else " / " + relative.replace("/", " / ")
}

/** Keep the archive form (including any password) in place while browsing all writable volumes. */
internal fun MainActivity.pickArchiveFolder(initial: File, picked: (File) -> Unit) {
    val fs = files
    val label = ui.label("", 14, ui.accent, true)
    val state = ui.label("", 14, ui.muted).apply { pad(9, 12) }
    val list = ListView(this).apply {
        divider = null
        isVerticalScrollBarEnabled = true
    }
    var folder: File? = null
    var version = 0
    lateinit var load: (File?) -> Unit
    fun up() {
        val dir = folder ?: return
        load(if (fs.volumes.any { it.root == dir }) null else dir.parentFile)
    }
    val parent = ui.iconButton(Glyph.UP, msg(R.string.parent_folder)) { up() }
    val root = ui.column().apply {
        pad(16, 8)
        put(ui.row().apply {
            put(parent, 44, 44)
            flex(label, 10)
        })
        put(state)
        put(list, h = (resources.configuration.screenHeightDp / 2).coerceIn(128, 420), top = 6)
    }
    val dialog = AlertDialog.Builder(this).setTitle(msg(R.string.choose_save_folder)).setView(root)
        .setNegativeButton(msg(R.string.cancel), null)
        .setPositiveButton(msg(R.string.save_here)) { _, _ -> folder?.let(picked) }.create()
    dialog.setOnDismissListener { version++ }
    dialog.show()
    val commit = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
    load = { dir ->
        val ticket = ++version
        folder = dir
        label.text = if (dir == null) msg(R.string.device_storage) else folderLabel(dir)
        parent.isEnabled = dir != null
        parent.alpha = if (parent.isEnabled) 1f else 0.35f
        commit.isEnabled = false
        list.visibility = View.GONE
        state.visibility = View.VISIBLE
        state.text = msg(R.string.loading_folder)
        async({
            if (dir == null) fs.volumes.map { it.root }
            else fs.list(dir, hidden).filter { it.isDirectory }.sortedBy { it.name.lowercase() }
        }) { result ->
            if (ticket != version || !dialog.isShowing) return@async
            val rows = result.getOrElse {
                state.text = it.explain()
                return@async
            }
            commit.isEnabled = dir != null
            state.text = if (rows.isEmpty()) msg(R.string.no_subfolders) else ""
            state.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
            list.visibility = if (rows.isEmpty()) View.GONE else View.VISIBLE
            list.adapter = object : ArrayAdapter<File>(this, 0, rows) {
                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                    val text = if (dir == null) folderLabel(rows[position]) else rows[position].name
                    return (convertView as? android.widget.TextView ?: ui.label("").apply {
                        pad(10, 13)
                        minHeight = dp(48)
                    }).apply { this.text = text }
                }
            }
            list.setOnItemClickListener { _, _, index, _ ->
                if (ticket == version) load(rows[index])
            }
            if (tv) {
                if (rows.isNotEmpty()) list.requestFocus() else commit.requestFocus()
            }
        }
    }
    load(initial.takeIf { it.isDirectory })
}
