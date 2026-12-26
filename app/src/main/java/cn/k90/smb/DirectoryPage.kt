package cn.k90.smb

import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.StateListDrawable
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.BaseAdapter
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

internal fun MainActivity.directoryPage(tab: Tab): View = with(ui) {
    val page = page()
    val at = tab.at
    val remote = at as? Place.Share
    val profile = remote?.let { book.profile(it.id) }
    val local = at as? Place.Device
    val root = profile?.isSmb == true && remote.share.isEmpty()
    val mountable = profile?.isSmb == true && !root
    val preview = remote == null && at != Place.Bin && settings.getBoolean("thumbnails", true)
    val focused = workspace.current == tab
    fun focus() { workspace.select(tab) }
    page.put(header(tab, if (tab.choosing) "已选 " + tab.selected.size + " 项" else title(at), true,
        iconButton(Glyph.MORE, "目录操作") { focus(); folderOptions(tab) }))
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
        at is Place.Kind && at.type == Category.RECENT -> "最近修改的 100 个本机文件"
        else -> "本机文件"
    }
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
        if (tab.rows.isNotEmpty()) put(label(tab.rows.size.toString() + " 项" +
            if (tv && (!tab.grid || tab.choosing)) "    → 文件操作" else "", 12, muted), top = 3)
    })
    if (mountable && !tab.choosing && !tab.loading && tab.error.isBlank()) {
        val exists = book.mounts().any { it.profile == remote.id && it.share == remote.share && it.path == remote.path }
        head.put(link(if (exists) "卸载" else "挂载") { focus(); mountFolder(tab, remote) }, WRAP)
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
        val all = tab.rows.isNotEmpty() && tab.rows.all { !it.item.name.contains(tab.query.trim(), true) || it in tab.selected }
        head.put(link(if (all) "取消全选" else "全选") { focus(); selectAll(tab) }, WRAP)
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

    val grid = GridView(ctx).apply {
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
        put(token(if (at == Place.Bin) Glyph.TRASH else Glyph.FOLDER, muted), 52, 52)
        put(label(when (at) {
            Place.Bin -> "回收站为空"
            Place.Favorites -> "长按本机文件或文件夹即可收藏"
            else -> if (root) "没有列出可用共享" else "没有匹配的项目"
        }, 14, muted), WRAP, top = 12)
        if (root) put(link("手动填写共享名") { manualShare(tab, profile) }, WRAP)
    }
    val date = SimpleDateFormat("yyyy-MM-dd  HH:mm", Locale.ROOT)
    val staged = workspace.clip?.takeIf { it.from(at) }
    val marked = staged?.items?.mapTo(hashSetOf()) { it.item.name }.orEmpty()
    var shown = tab.rows.arranged(tab.order, tab.reverse, tab.query)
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
                val thumbnail = if (preview && (category == Category.PICTURES || category == Category.VIDEO))
                    PreviewIcon(ui, glyph, color) else token(glyph, color)
                val view = if (tab.grid) column().apply {
                    pad(5, 6)
                    layoutParams = AbsListView.LayoutParams(MATCH, dp(133))
                    gravity = Gravity.CENTER_HORIZONTAL
                    put(thumbnail, 50, 50, top = 6)
                    put(text, top = 8)
                } else row().apply {
                    pad(12, 12)
                    minimumHeight = dp(69)
                    put(thumbnail, 42, 42)
                    flex(text, 11)
                    if (type == 1) put(icon(Glyph.NEXT, muted), 17, 17, left = 6)
                }
                if (type == 0) view.background = shape(mint, 14)
                view
            }
            if (data.file != null) (tile.getChildAt(0) as? PreviewIcon)?.bind(item, data.file, type == Category.VIDEO.ordinal + 3)
            val texts = tile.getChildAt(1) as LinearLayout
            (texts.getChildAt(0) as TextView).text = item.name
            val pending = item.name in marked && !tab.choosing
            tile.alpha = if (pending && staged?.move == true) 0.62f else 1f
            val note = if (!pending) "" else if (staged?.move == true) "待移动   ·   " else "待复制   ·   "
            (texts.getChildAt(1) as TextView).text = note + when {
                root -> "共享文件夹"
                item.folder -> "文件夹"
                else -> formatSize(item.size)
            } + if (item.modified > 0 && !tab.grid) "   ·   " + date.format(Date(item.modified)) else ""
            return tile
        }
    }

    grid.adapter = adapter
    grid.emptyView = empty
    grid.setSelection(tab.index.coerceAtMost((shown.size - 1).coerceAtLeast(0)))
    grid.setOnScrollListener(object : AbsListView.OnScrollListener {
        override fun onScrollStateChanged(view: AbsListView, state: Int) {}
        override fun onScroll(view: AbsListView, first: Int, visible: Int, total: Int) {
            if (visible > 0 && view.isAttachedToWindow && tab.at == at) tab.index = first
        }
    })
    if (tv) {
        bindRemoteKeys(grid, tab)
        grid.onFocusChangeListener = View.OnFocusChangeListener { _, hasFocus -> if (hasFocus) focus() }
        grid.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (grid.hasFocus() && tab.at == at) tab.focusIndex = position
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
        }
        if (focused && !tab.searching && shown.isNotEmpty()) {
            val position = tab.focusIndex.coerceIn(0, shown.lastIndex)
            grid.post { if (grid.isAttachedToWindow && tab == workspace.current && tvDrawer == null) {
                grid.requestFocus()
                grid.setSelection(position)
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
            item.folder -> openFolder(tab, entry)
            else -> launchFile(tab, entry)
        }
    }
    grid.setOnItemLongClickListener { _, _, index, _ ->
        focus()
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
            flex(button("复制", false) { copySelection(tab, false) })
            flex(button("剪切", false) { copySelection(tab, true) }, 7)
            if (remote == null) flex(button("移走", false, true) { trashSelected(tab) }, 7)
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
