package cn.k90.smb

import android.graphics.Color
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.GridView

/** The list stays attached under the drawer, keeping its adapter, focus position and scroll offset. */
internal class TvFileActions(
    private val screen: MainActivity,
    private val tab: Tab,
    private val grid: GridView,
    private val entry: Entry?,
    private val position: Int,
    private val returnTo: View = grid
) {
    private val ui = screen.ui
    private val overlay = FrameLayout(screen)
    private val menu = ui.column()
    private val buttons = ArrayList<View>()
    private val at = tab.at
    private val oldTop = grid.selectedView?.top
    private val oldFirst = grid.firstVisiblePosition

    private val page = screen.frame.getChildAt(0) as? ViewGroup
    private val focusMode = page?.descendantFocusability
    private val accessibilityMode = page?.importantForAccessibility
    private var cursor = 0
    private var confirmKey = KeyEvent.KEYCODE_UNKNOWN

    private fun focusAction() {
        if (screen.tvDrawer === this && !buttons[cursor].isFocused) buttons[cursor].requestFocus()
    }

    /** Handle a burst of remote keys even before the first layout pass can focus a row. */
    fun dispatch(event: KeyEvent): Boolean {
        val key = event.keyCode
        val down = event.action == KeyEvent.ACTION_DOWN
        when (key) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_TAB -> if (down) {
                val up = key == KeyEvent.KEYCODE_DPAD_UP || key == KeyEvent.KEYCODE_TAB && event.isShiftPressed
                cursor = (cursor + buttons.size + if (up) -1 else 1) % buttons.size
                confirmKey = KeyEvent.KEYCODE_UNKNOWN
                focusAction()
            }
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE,
            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_BUTTON_Y -> {
                if (down && event.repeatCount == 0) close()
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> Unit
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
            KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_BUTTON_A -> {
                // A long press may have opened us. Its unmatched key-up must not activate Copy.
                if (down && event.repeatCount == 0) confirmKey = key
                if (event.action == KeyEvent.ACTION_UP && key == confirmKey) {
                    confirmKey = KeyEvent.KEYCODE_UNKNOWN
                    if (!event.isCanceled) buttons[cursor].performClick()
                }
            }
            else -> return false
        }
        return true
    }

    fun close(restore: Boolean = true) {
        if (screen.tvDrawer !== this) return
        screen.tvDrawer = null
        screen.frame.removeView(overlay)
        if (focusMode != null) page?.descendantFocusability = focusMode
        if (accessibilityMode != null) page?.importantForAccessibility = accessibilityMode
        if (!restore || !returnTo.isAttachedToWindow || tab.at != at) return
        if (returnTo !== grid) returnTo.requestFocus()
        else if (position in 0 until grid.count) {
            grid.requestFocus()
            if (grid.selectedItemPosition != position || grid.firstVisiblePosition != oldFirst) {
                if (oldTop != null) grid.setSelectionFromTop(position, oldTop - grid.paddingTop)
                else grid.setSelection(position)
            }
            tab.focusIndex = position
        }
    }

    private fun option(glyph: Glyph, name: String, danger: Boolean = false, action: () -> Unit) {
        val color = if (danger) ui.error else ui.accent
        val line = ui.row().apply {
            isFocusable = true
            isFocusableInTouchMode = true
            minimumHeight = screen.dp(44)
            contentDescription = name
            pad(12, 6)
            val text = ui.label(name, 15, if (danger) color else ui.ink, true).apply { singleLineEnd() }
            put(ui.icon(glyph, color), 21, 21)
            flex(text, 12)
            val hint = ui.icon(Glyph.NEXT, color).apply { visibility = View.INVISIBLE }
            put(hint, 16, 16)
            onFocusChangeListener = View.OnFocusChangeListener { _, focused ->
                background = if (focused) ui.shape(if (danger) ui.peach else ui.mint, 12, color)
                    else ui.ripple(Color.TRANSPARENT, 12)
                text.setTextColor(if (focused || danger) color else ui.ink)
                hint.visibility = if (focused) View.VISIBLE else View.INVISIBLE
            }
            setOnClickListener {
                if (screen.tvDrawer === this@TvFileActions) {
                    close()
                    if (tab.at == at) action()
                }
            }
        }
        buttons += line
        menu.put(line, top = 3)
    }

    private fun addActions() = with(screen) {
        val clip = workspace.clip
        val selected = if (tab.choosing) tab.selected.toList() else listOfNotNull(entry)
        val other = workspace.visible().firstOrNull { it != tab }
        val fromHere = !tab.choosing && clip != null && clip.from(at)
        fun switchPane() {
            if (other != null) option(Glyph.SPLIT, "切换到另一栏") { workspace.select(other); render() }
        }
        fun pickTarget() = option(Glyph.TABS, "选择目标位置") { chooseDestination(tab) }
        if (fromHere) {
            switchPane()
            pickTarget()
        } else if (!tab.choosing && clip != null && at.canPaste()) {
            option(Glyph.PASTE, "粘贴 " + clip.items.size + " 项") { paste(tab) }
        }
        if (at.canSelect()) {
            if (selected.isNotEmpty() && selected.none { it.shortcut != null }) {
                option(Glyph.COPY, "复制") { copySelection(tab, false, selected) }
                option(Glyph.MOVE, "剪切") { copySelection(tab, true, selected) }
            }
            if (!tab.choosing && entry != null) {
                option(Glyph.MULTI, "多选") {
                    tab.selected.clear()
                    tab.selected += entry
                    tab.choosing = true
                    render()
                }
            }
            if (tab.choosing) {
                option(Glyph.MULTI, if (tab.rows.all { !it.item.name.contains(tab.query.trim(), true) || it in tab.selected }) "取消全选" else "全选") { selectAll(tab) }
                option(Glyph.CLOSE, "退出多选") { tab.choosing = false; tab.selected.clear(); render() }
            }
        }
        if (!tab.choosing && entry != null && at.canSelect() && entry.trash == null && entry.shortcut == null) {
            option(Glyph.EDIT, "重命名") { renameEntry(at, entry) }
        }
        favoriteAction(tab, selected.mapNotNull { at.favorite(it) }) { label, action ->
            option(Glyph.STAR, label, action = action)
        }
        if (!tab.choosing && entry != null && !entry.item.folder && entry.trash == null && entry.shortcut !is Favorite.Local) {
            option(Glyph.APPS, "打开方式") { launchFile(tab, entry, choose = true) }
        }
        if (!tab.choosing && entry != null && at == Place.Favorites) {
            favoriteParent(entry)?.let { parent ->
                option(Glyph.UP, "打开所在目录") { go(tab, parent) }
            }
        }
        if (!fromHere) switchPane()
        if (clip != null && !tab.choosing) {
            if (!fromHere) pickTarget()
            option(Glyph.CANCEL, "取消粘贴") { workspace.clip = null; render() }
        }
        if (!tab.choosing && entry != null) {
            val trashed = entry.trash
            if (trashed != null) {
                option(Glyph.REFRESH, "恢复到原目录") { restoreTrashed(trashed) }
                option(Glyph.TRASH, "永久删除", true) { eraseTrashed(trashed) }
            } else {
                if (entry.item.folder) option(Glyph.FOLDER, "在新标签打开") {
                    if (entry.shortcut != null) openShortcut(tab, entry.shortcut, true) else openFolder(tab, entry, true)
                }
                option(Glyph.MORE, "更多文件操作") { entryOptions(tab, entry) }
            }
        }
        if (at.canSelect() && selected.isNotEmpty() && selected.none { it.shortcut != null || it.trash != null }) {
            val one = selected.singleOrNull()
            if (one != null && !one.item.folder && ArchiveFormat.detect(one.item.name) != null) {
                option(Glyph.ARCHIVE, "解压或查看") { launchFile(tab, one) }
            }
            option(Glyph.ARCHIVE, "压缩") { pack(tab, selected) }
        }
        if (!tab.choosing) option(Glyph.TUNE, "目录操作") { folderOptions(tab) }
        if (selected.isNotEmpty() && selected.all { it.file != null && it.trash == null }) {
            option(Glyph.TRASH, "移入回收站", true) { confirmTrash(selected) }
        } else if (at is Place.Share && canDeleteRemote(at, selected)) {
            // Keep last so a single UP from the first action reaches Delete.
            option(Glyph.TRASH, "删除", true) { confirmRemoteDelete(tab, at, selected) }
        }
    }

    fun show() = with(screen) {
        tvDrawer?.close(false)
        workspace.select(tab)
        tab.focusIndex = position.coerceAtLeast(0)
        addActions()
        if (buttons.isEmpty()) return@with
        val heading = if (tab.choosing) "已选 " + tab.selected.size + " 项" else "文件操作"
        val panel = ui.column().apply {
            background = ui.shape(ui.card, 22)
            elevation = dp(12).toFloat()
            pad(14, 14)
            put(ui.label(heading, 14, ui.accent, true).apply { pad(8, 1) })
            put(ui.label(if (tab.choosing) title(at) else entry?.item?.name ?: title(at), 18, ui.ink, true).apply {
                pad(8, 1)
                singleLineEnd()
            }, top = 5)
            put(View(this@with).apply { setBackgroundColor(ui.line) }, h = 1, top = 12)
            put(scroll(menu).apply { isFocusable = false }, MATCH, 0, 1f, 5)
            put(ui.label("← 返回列表      ↑↓ 选择      确认", 12, ui.muted, true).apply {
                gravity = Gravity.CENTER
            }, top = 8)
            setOnClickListener { }
            isFocusable = false
        }
        overlay.setBackgroundColor(0x55000000)
        overlay.setOnClickListener { close() }
        overlay.isFocusable = false
        val width = minOf(dp(276), frame.width - dp(36)).coerceAtLeast(dp(200))
        overlay.addView(panel, FrameLayout.LayoutParams(width,MATCH,Gravity.END).apply {
            setMargins(dp(10),dp(10),dp(10),dp(10))
        })
        tvDrawer = this@TvFileActions
        frame.addView(overlay, FrameLayout.LayoutParams(MATCH,MATCH))
        page?.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        page?.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        focusAction()
        // The user may already be on the second or third action. Never reset to the first.
        overlay.post { focusAction() }
        overlay.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> focusAction() }
    }
}

internal fun MainActivity.bindRemoteKeys(grid: GridView, tab: Tab, target: View = grid) {
    target.setOnKeyListener { _, code, event ->
        if (code != KeyEvent.KEYCODE_DPAD_RIGHT || event.isAltPressed || event.isCtrlPressed)
            return@setOnKeyListener false
        if (target !== grid) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0)
                TvFileActions(this, tab, grid, null, -1, target).show()
            return@setOnKeyListener true
        }
        val index = grid.selectedItemPosition.takeIf { it in 0 until grid.count }
            ?: tab.focusIndex.takeIf { it in grid.firstVisiblePosition..grid.lastVisiblePosition && it < grid.count }
            ?: return@setOnKeyListener false
        if (tab.grid && !tab.choosing && grid.numColumns > 1 &&
            (index + 1) % grid.numColumns != 0 && index < grid.count - 1) return@setOnKeyListener false
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0)
            TvFileActions(this, tab, grid, grid.getItemAtPosition(index) as Entry, index).show()
        true
    }
}
