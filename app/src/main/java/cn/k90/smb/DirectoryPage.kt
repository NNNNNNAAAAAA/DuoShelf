package cn.k90.smb

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.StateListDrawable
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.LinearLayout
import android.widget.TextView
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal fun MainActivity.parentsOf(at: Place) = when (at) {
    is Place.Device -> at.parents(runCatching { files.volume(at.folder) }.getOrNull())
    is Place.Share -> at.parents(profile = book.profile(at.id))
    else -> emptyList()
}

internal fun MainActivity.ascend(tab: Tab, target: Place) {
    workspace.select(tab)
    if (!tab.choosing && !tab.searching && tab.history.lastOrNull()?.at == target) back()
    else go(tab, target)
}

private fun MainActivity.pathMenu(tab: Tab, parents: List<Place>) = actions("跳转到上级目录") {
    parents.forEachIndexed { index, place ->
        val host = place is Place.Share && place.share.isEmpty()
        val name = title(place) + if (host) " · 全部共享" else ""
        val root = index == parents.lastIndex
        val icon = if (host) Glyph.SERVER else if (root) Glyph.DRIVE else Glyph.FOLDER
        option(icon, name, if (index == 0) "上一级" else "") { ascend(tab, place) }
    }
}

/** GridView's inherited setSelectionFromTop can try to lay out row -1 in touch mode,
 * particularly when a new grid is built before it is attached. Use GridView's own
 * setSelection (which handles touch mode) and align the actual row in that layout. */
internal open class DirectoryGrid(context: Context) : GridView(context) {
    private var anchor = INVALID_POSITION
    private var offset = 0

    override fun setSelection(position: Int) {
        anchor = INVALID_POSITION
        super.setSelection(position)
    }

    override fun setSelectionFromTop(position: Int, y: Int) {
        anchor = position
        offset = y
        super.setSelection(position)
    }

    override fun layoutChildren() {
        super.layoutChildren()
        val target = anchor
        if (target == INVALID_POSITION || height == 0) return
        anchor = INVALID_POSITION
        if (target !in 0 until count) return
        // A data change or a switch from touch to D-pad can replace the pending
        // selection during the first pass. Resolve it once against the new rows.
        if (target !in firstVisiblePosition..lastVisiblePosition ||
            !isInTouchMode && selectedItemPosition != target) {
            super.setSelection(target)
            super.layoutChildren()
        }
        val row = getChildAt(target - firstVisiblePosition) ?: return
        val delta = row.top - paddingTop - offset
        if (delta != 0) scrollListBy(delta)
    }
}

private data class EntryViews(val preview: PreviewIcon?, val labels: LinearLayout, val star: Symbol)

private fun MainActivity.favoriteButton(tab: Tab): View? = with(ui) {
    if (tab.loading || tab.error.isNotEmpty()) return null
    val current = !tab.choosing
    val items = if (current) listOfNotNull(tab.at.favorite())
        else tab.selected.mapNotNull { tab.at.favorite(it) }
    if (items.isEmpty()) return null
    val star = iconButton(Glyph.STAR, "添加收藏") {
        workspace.select(tab)
        val saved = favorites.snapshot()
        changeFavorites(tab, items, items.any { it !in saved })
    }
    fun update() {
        val saved = favorites.snapshot()
        val on = items.all { it in saved }
        star.starState(on, if (on) orange else ink)
        star.contentDescription = if (current) {
            if (on) "取消收藏此目录" else "收藏此目录"
        } else if (on) "取消收藏" else "添加收藏"
    }
    update()
    favoriteObservers.add(::update)
    star
}

internal fun MainActivity.directoryPage(tab: Tab): View = with(ui) {
    val page = page()
    val at = tab.at
    val remote = at as? Place.Share
    val profile = remote?.let { book.profile(it.id) }
    val local = at as? Place.Device
    val root = profile?.isSmb == true && remote.share.isEmpty()
    val mountable = profile?.isSmb == true && !root
    val remoteImages = remote != null && !root && profile != null &&
        settings.getString("remoteImages", "auto") != "off"
    val preview = remoteImages || remote == null && at != Place.Bin && settings.getBoolean("thumbnails", true)
    val focused = workspace.current == tab
    fun focus() { workspace.select(tab) }
    page.put(header(tab, if (tab.choosing) "已选 " + tab.selected.size + " 项" else title(at), true,
        iconButton(Glyph.MORE, "目录操作") { focus(); folderOptions(tab) }, favoriteButton(tab)))
    val head = row()
    val parents = if (tab.choosing) emptyList() else parentsOf(at)
    if (parents.isNotEmpty()) head.put(iconButton(Glyph.UP, "上一级") {
        ascend(tab, parents.first())
    }, 40, 42)
    val breadcrumb = when {
        remote != null -> {
            val prefix = profile?.name.orEmpty() + "  ·  " + tab.protocol
            val host = if (profile?.isSmb == true && remote.path.isNotEmpty()) prefix + "  /  " + remote.share else prefix
            if (remote.path.isEmpty()) host else host + "  /  " + remote.path.replace("\\"," / ")
        }
        local != null -> runCatching {
            val v = files.volume(local.folder)
            v.name + local.folder.path.removePrefix(v.root.path).replace("/", "  /  ")
        }.getOrDefault(local.folder.path)
        at == Place.Bin -> "长按可永久删除"
        at == Place.Favorites -> "本机与远程收藏"
        at is Place.Kind && at.type == Category.RECENT -> "最近修改的 100 个本机文件"
        else -> "本机文件"
    }
    val count = label("", 12, muted)
    fun showCount(warning: String = "") {
        val message = if (warning.isNotEmpty()) warning else tab.rows.size.toString() + " 项" +
            if (tv && (!tab.grid || tab.choosing)) "    → 文件操作" else ""
        if (count.text != message) {
            count.text = message
            count.setTextColor(if (warning.isEmpty()) muted else ui.error)
        }
        count.visibility = if (tab.rows.isEmpty() && warning.isEmpty()) View.GONE else View.VISIBLE
    }
    showCount()
    head.flex(column().apply {
        if (parents.isNotEmpty()) {
            contentDescription = "目录层级 · $breadcrumb"
            background = ripple(Color.TRANSPARENT, 10)
            minimumHeight = dp(42)
            gravity = Gravity.CENTER_VERTICAL
            pad(6, 2)
            press { focus(); pathMenu(tab, parents) }
        }
        put(label(breadcrumb, 12, if (focused) accent else muted, true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.START
        })
        put(count, top = 3)
    })
    if (mountable && !tab.choosing && !tab.loading && tab.error.isBlank()) {
        val exists = book.mounts().any { it.profile == remote.id && it.share == remote.share && it.path == remote.path }
        head.put(link(if (exists) "卸载" else "挂载") { focus(); mountFolder(tab, remote) }, WRAP)
    }
    var selectButton: TextView? = null
    fun selectTitle(): String {
        val all = tab.rows.isNotEmpty() && tab.rows.all { !it.item.name.contains(tab.query.trim(), true) || it in tab.selected }
        return if (all) "取消全选" else "全选"
    }
    if (!tab.choosing) {
        head.put(iconButton(Glyph.SEARCH, "搜索") {
            focus()
            tab.searching = !tab.searching
            tab.query = ""
            render()
        }, 42, 42, left = 5)
        head.put(iconButton(if (tab.grid) Glyph.LIST else Glyph.GRID, if (tab.grid) "列表显示" else "网格显示") {
            focus()
            tab.grid = !tab.grid
            render()
        }, 42, 42, left = 6)
    } else {
        selectButton = link(selectTitle()) { focus(); selectAll(tab) }
        head.put(selectButton, WRAP)
        head.put(link("完成") { focus(); back() }, WRAP)
    }
    page.put(head, top = 10)
    if (tab.loading || tab.error.isNotEmpty()) {
        page.put(column().apply {
            gravity = Gravity.CENTER
            if (tab.loading) {
                put(android.widget.ProgressBar(ctx), 34, 34)
                put(label("正在打开…", 14, muted), WRAP, top = 13)
            } else {
                put(label(tab.error, 14, ui.error).apply { gravity = Gravity.CENTER }, top = 10)
                if (remote != null && profile != null) {
                    if (profile.isSmb) put(button("指定共享名", false) { manualShare(tab, profile) }, top = 10)
                    put(button("重新登录") { connectionForm(tab, profile) }, top = 10)
                } else if (!canManage()) put(button("管理本机权限") { requestStorage(at) }, top = 12)
                put(link("重新加载") { refresh(tab) }, top = 8)
            }
        }, MATCH, 0, 1f)
        return@with page
    }

    var scrolling = false
    var touching = false
    val grid = object : DirectoryGrid(ctx) {
        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> touching = true
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> touching = false
            }
            return super.dispatchTouchEvent(event).also {
                if (!it && event.actionMasked == MotionEvent.ACTION_DOWN) touching = false
            }
        }
    }.apply {
        numColumns = if (tab.grid) GridView.AUTO_FIT else 1
        if (tab.grid) columnWidth = dp(105)
        stretchMode = GridView.STRETCH_COLUMN_WIDTH
        isVerticalScrollBarEnabled = true
        clipToOutline = true
        setDrawSelectorOnTop(true)
        selector = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), shape(tint(accent), 14))
            addState(intArrayOf(android.R.attr.state_selected), shape(tint(accent), 14, accent))
            addState(intArrayOf(android.R.attr.state_focused), shape(tint(accent), 14, accent))
            addState(intArrayOf(), shape(Color.TRANSPARENT, 14, accent))
        }
        background = shape(card, 18)
        descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        isFocusable = true
        isFastScrollEnabled = tab.rows.size > 200 && !tv
        overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
    }
    val empty = column().apply {
        gravity = Gravity.CENTER
        val emptyIcon = when (at) {
            Place.Bin -> Glyph.TRASH
            Place.Favorites -> Glyph.STAR
            else -> Glyph.FOLDER
        }
        put(token(emptyIcon, muted), 52, 52)
        put(label(when (at) {
            Place.Bin -> "回收站为空"
            Place.Favorites -> when {
                tab.query.isNotBlank() -> "没有匹配的收藏"
                tv -> "选中文件或文件夹，按右键选择「添加收藏」"
                else -> "点星标或长按文件、文件夹即可收藏"
            }
            else -> if (root) "没有列出可用共享" else "没有匹配的项目"
        }, 14, muted).apply { gravity = Gravity.CENTER }, WRAP, top = 12)
        if (root) put(link("手动填写共享名") { manualShare(tab, profile) }, WRAP)
    }
    val date = SimpleDateFormat("yyyy-MM-dd  HH:mm", Locale.ROOT)
    val staged = workspace.clip?.takeIf { it.from(at) }
    val marked = staged?.items?.mapTo(hashSetOf()) { it.item.name }.orEmpty()
    var shown = tab.rows.arranged(tab.order, tab.reverse, tab.query)
    val touchStars = !tv && !tab.grid && !tab.choosing && at != Place.Bin
    val adapter = object : BaseAdapter() {
        override fun getCount() = shown.size
        override fun getItem(position: Int) = shown[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getViewTypeCount() = Category.entries.size + 3
        override fun getItemViewType(position: Int): Int {
            val row = getItem(position)
            if (row in tab.selected) return 0
            if (row.item.folder) return 1
            val ext = row.item.name.substringAfterLast('.', "").lowercase()
            val n = Category.entries.indexOfFirst { it.extensions.contains(ext) }
            return n + 3
        }
        override fun getView(position: Int, convert: View?, parent: ViewGroup?): View {
            val data = getItem(position)
            val item = data.item
            val type = getItemViewType(position)
            val tile = convert as? LinearLayout ?: run {
                val category = Category.entries.getOrNull(type - 3)
                val color = when {
                    type == 0 -> accent
                    type == 1 -> orange
                    category == Category.PICTURES -> green
                    category == Category.VIDEO -> violet
                    category == Category.AUDIO -> rose
                    category == Category.PACKAGES -> green
                    category == Category.ARCHIVES -> orange
                    else -> blue
                }
                val glyph = when (type) {
                    0 -> Glyph.CHECK
                    1 -> if (root) Glyph.SERVER else Glyph.FOLDER
                    else -> category?.icon ?: Glyph.FILE
                }
                val text = column().apply {
                    put(label("", if (tab.grid) 13 else 15, ink, true).apply {
                        if (tab.grid) gravity = Gravity.CENTER
                        maxLines = 2
                        ellipsize = TextUtils.TruncateAt.END
                    })
                    put(label("", if (tab.grid) 11 else 12, muted).apply {
                        if (tab.grid) gravity = Gravity.CENTER
                        singleLineEnd()
                    }, top = 5)
                }
                val thumbnail = if (preview && (category == Category.PICTURES || !remoteImages && category == Category.VIDEO))
                    PreviewIcon(ui, glyph, color) else token(glyph, color)
                val star = icon(Glyph.STAR, muted)
                if (touchStars) star.background = ripple(Color.TRANSPARENT, 15)
                val view = if (tab.grid) column().apply {
                    pad(5, 6)
                    layoutParams = AbsListView.LayoutParams(MATCH, dp(133))
                    gravity = Gravity.CENTER_HORIZONTAL
                    put(FrameLayout(ctx).apply {
                        addView(thumbnail, FrameLayout.LayoutParams(MATCH, MATCH))
                        star.background = shape(card, 11)
                        addView(star, FrameLayout.LayoutParams(dp(20), dp(20), Gravity.BOTTOM or Gravity.END))
                    }, 50, 50, top = 6)
                    put(text, top = 8)
                } else row().apply {
                    pad(12, 12)
                    minimumHeight = dp(69)
                    put(thumbnail, 42, 42)
                    flex(text, 11)
                    if (touchStars) put(star, 48, 48, left = 3)
                    else {
                        put(star, 18, 18, left = 6)
                        if (type == 1) put(icon(Glyph.NEXT, muted), 17, 17, left = 6)
                    }
                }
                view.tag = EntryViews(thumbnail as? PreviewIcon, text, star)
                if (type == 0) view.background = shape(mint, 14)
                view
            }
            val (thumbnail, texts, star) = tile.tag as EntryViews
            thumbnail?.bind(item, data.file, type == Category.VIDEO.ordinal + 3,
                if (remoteImages && !item.unsafe && validName(item.name))
                    ViewerFile(item, remote = Remote(profile.server, remote.share, child(remote.path, item.name)),
                        profile = profile.id) else null)
            val favorite = at.favorite(data)
            val saved = favorite != null && favorite in favorites.snapshot()
            star.visibility = if (saved || touchStars && favorite != null) View.VISIBLE else View.GONE
            if (star.visibility == View.VISIBLE && favorite != null) {
                star.starState(saved, if (saved) orange else muted)
                if (touchStars) {
                    star.contentDescription = (if (saved) "取消收藏 · " else "添加收藏 · ") + item.name
                    star.setOnClickListener {
                        if (tab.at != at || tab.choosing) return@setOnClickListener
                        focus()
                        val add = favorite !in favorites.snapshot()
                        // A second tap can arrive before GridView's next layout and view rebind.
                        changeFavorites(tab, listOf(favorite), add)
                        val activeNow = favorite in favorites.snapshot()
                        star.starState(activeNow, if (activeNow) orange else muted)
                        star.contentDescription = (if (activeNow) "取消收藏 · " else "添加收藏 · ") + item.name
                    }
                } else star.contentDescription = "已收藏"
            }
            (texts.getChildAt(0) as TextView).text = item.name
            val pending = item.name in marked && !tab.choosing
            tile.alpha = if (pending && staged?.move == true) 0.62f else 1f
            val note = if (!pending) "" else if (staged?.move == true) "待移动   ·   " else "待复制   ·   "
            (texts.getChildAt(1) as TextView).text = note + when {
                data.origin.isNotEmpty() -> data.origin
                root -> "共享文件夹"
                item.folder -> "文件夹"
                else -> formatSize(item.size)
            } + if (item.modified > 0 && !tab.grid && data.origin.isEmpty()) "   ·   " + date.format(Date(item.modified)) else ""
            return tile
        }
    }

    grid.adapter = adapter
    favoriteObservers.add { grid.invalidateViews() }
    grid.emptyView = empty
    val generation = tab.generation
    val order = tab.order
    val reverse = tab.reverse
    var query = tab.query
    var displayed = tab.rows
    fun savePosition() {
        if (tab.generation != generation || tab.at != at || tab.order != order || tab.reverse != reverse ||
            tab.query != query || tab.rows !== displayed || !grid.isAttachedToWindow || grid.childCount == 0) return
        val first = grid.firstVisiblePosition
        // A tap clears GridView's selection. Preserve the tapped row, including when a
        // remote-control key later takes the picture viewer out of touch mode.
        val keys = if (tv && grid.hasFocus() && !grid.isInTouchMode) grid.selectedItemPosition else -1
        val anchor = when {
            keys in first..grid.lastVisiblePosition -> keys
            tab.focusIndex in first..grid.lastVisiblePosition -> tab.focusIndex
            else -> first
        }
        val child = grid.getChildAt(anchor - first) ?: return
        tab.index = first
        tab.focusIndex = anchor
        tab.position = DirectoryPosition.capture(shown, anchor, child.top - grid.paddingTop)
    }
    fun restorePosition() {
        if (shown.isEmpty()) {
            tab.index = 0
            tab.focusIndex = 0
            tab.position = null
            return
        }
        val saved = tab.position
        if (saved != null) {
            val position = saved.resolve(shown)
            tab.focusIndex = position
            grid.setSelectionFromTop(position, saved.offset)
        } else {
            grid.setSelection((if (tv) tab.focusIndex else tab.index).coerceIn(0, shown.lastIndex))
        }
    }
    restorePosition()
    if (at is Place.Device || at is Place.Share) {
        directories.views[tab] = DirectoryView(::savePosition,
            { touching || scrolling || grid.isPressed || grid.hasFocus() && grid.selectedView?.isPressed == true }
        ) { snapshot, warning ->
            if (snapshot != null) {
                val rows = snapshot.rows
                val wasEmpty = shown.isEmpty()
                val oldCount = tab.selected.size
                savePosition()
                tab.replaceRows(rows)
                shown = snapshot.shown
                if (oldCount != tab.selected.size || tv && workspace.pasteBar(tab) != null && wasEmpty != shown.isEmpty()) {
                    // Selection controls or the empty-folder paste target must be rebuilt too.
                    render()
                } else {
                    displayed = rows
                    selectButton?.text = selectTitle()
                    grid.isFastScrollEnabled = rows.size > 200 && !tv
                    adapter.notifyDataSetChanged()
                    if (wasEmpty && shown.isNotEmpty() && tv && workspace.current == tab && !tab.searching)
                        grid.requestFocus()
                    restorePosition()
                }
            }
            showCount(warning)
        }
    }
    grid.setOnScrollListener(object : AbsListView.OnScrollListener {
        override fun onScrollStateChanged(view: AbsListView, state: Int) {
            scrolling = state != AbsListView.OnScrollListener.SCROLL_STATE_IDLE
        }
        override fun onScroll(view: AbsListView, first: Int, visible: Int, total: Int) {
            if (visible > 0 && view.isAttachedToWindow && tab.at == at) tab.index = first
        }
    })
    if (tv) {
        bindRemoteKeys(grid, tab)
        grid.onFocusChangeListener = View.OnFocusChangeListener { _, hasFocus -> if (hasFocus) focus() }
        grid.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (grid.hasFocus() && !grid.isInTouchMode && tab.at == at) tab.focusIndex = position
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
        }
        if (focused && !tab.searching && shown.isNotEmpty()) {
            grid.post { if (grid.isAttachedToWindow && tab == workspace.current && tvDrawer == null) {
                // After a mouse or touch open, the first D-pad key must act on this row.
                grid.requestFocusFromTouch()
                restorePosition()
            } }
        }
    }
    grid.setOnItemClickListener { _, _, index, _ ->
        tab.focusIndex = index
        focus()
        hideKeyboard()
        val entry = shown[index]
        val item = entry.item
        when {
            tab.choosing -> {
                if (!tab.selected.add(entry)) tab.selected.remove(entry)
                render()
            }
            entry.trash != null -> entryOptions(tab, entry)
            entry.shortcut != null -> openShortcut(tab, entry.shortcut)
            item.folder -> openFolder(tab, entry)
            else -> launchFile(tab, entry)
        }
    }
    grid.setOnItemLongClickListener { _, _, index, _ ->
        focus()
        tab.focusIndex = index
        val entry = shown[index]
        if (tv) TvFileActions(this@directoryPage, tab, grid, entry, index).show()
        else if (tab.choosing) grid.performItemClick(null, index, index.toLong())
        else entryOptions(tab, entry)
        true
    }
    if (tab.searching) {
        val search = input("筛选当前目录", tab.query, "搜索当前目录",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
        search.watch {
            tab.query = it
            query = it
            tab.position = null
            tab.focusIndex = 0
            shown = tab.rows.arranged(tab.order, tab.reverse, it)
            adapter.notifyDataSetChanged()
            grid.setSelection(0)
        }
        page.put(search, top = 9)
        if (focused) search.post { search.requestFocus(); search.setSelection(search.length()) }
    }
    page.put(grid, MATCH, 0, 1f, 10)
    page.put(empty, MATCH, 0, 1f, 10)
    if (tab.choosing) {
        page.put(row().apply {
            if (tab.selected.any { it.shortcut != null }) {
                flex(button("取消收藏", false) {
                    changeFavorites(tab, tab.selected.mapNotNull { at.favorite(it) }, false)
                })
            } else {
                flex(button("复制", false) { copySelection(tab, false) })
                flex(button("剪切", false) { copySelection(tab, true) }, 7)
                flex(button("压缩", false) { focus(); pack(tab, tab.selected.toList()) }, 7)
                if (remote == null) flex(button("移走", false, true) { trashSelected(tab) }, 7)
                else if (remote.share.isNotEmpty()) flex(button("删除", false, true) {
                    focus()
                    confirmRemoteDelete(tab, remote, tab.selected.toList())
                }, 7)
            }
        }, top = 9)
    } else if (at.canPaste()) {
        workspace.pasteBar(tab)?.let { clip ->
            val same = clip.from(at)
            page.put(row().apply {
                background = shape(mint, 16)
                pad(10, 7)
                flex(column().apply {
                    put(label(clip.verb + " · " + clip.name, 14, accent, true).apply { singleLineEnd() })
                    put(label(if (same) "请选择目标目录" else "来自 " + clip.source.label, 12, muted).apply { singleLineEnd() }, top = 2)
                })
                val target = if (same) button("选位置", false) { focus(); chooseDestination(tab) }
                    else button("粘贴 " + clip.items.size + " 项") { focus(); paste(tab) }
                put(target, WRAP, left = 6)
                if (tv && shown.isEmpty() && !tab.searching && !tab.loading) {
                    bindRemoteKeys(grid, tab, target)
                    if (focused) target.post {
                        if (target.isAttachedToWindow && tab == workspace.current && tvDrawer == null)
                            target.requestFocus()
                    }
                }
                put(iconButton(Glyph.CLOSE, "取消粘贴") { workspace.clip = null; render() }, 40, 42, left = 4)
            }, top = 9)
        }
    }
    page
}
