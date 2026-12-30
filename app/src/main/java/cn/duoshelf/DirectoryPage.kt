package cn.duoshelf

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
import java.text.DateFormat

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

private fun MainActivity.pathMenu(tab: Tab, parents: List<Place>) = actions(msg(R.string.jump_parent)) {
    parents.forEachIndexed { index, place ->
        val host = place is Place.Share && place.share.isEmpty()
        val name = title(place) + if (host) " · " + msg(R.string.all_shares) else ""
        val root = index == parents.lastIndex
        val icon = if (host) Glyph.SERVER else if (root) Glyph.DRIVE else Glyph.FOLDER
        option(icon, name, if (index == 0) msg(R.string.up) else "") { ascend(tab, place) }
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
    val star = iconButton(Glyph.STAR, msg(R.string.add_favorite)) {
        workspace.select(tab)
        val saved = favorites.snapshot()
        changeFavorites(tab, items, items.any { it !in saved })
    }
    fun update() {
        val saved = favorites.snapshot()
        val on = items.all { it in saved }
        star.starState(on, if (on) orange else ink)
        star.contentDescription = if (current) {
            if (on) msg(R.string.unfavorite_folder) else msg(R.string.favorite_folder)
        } else if (on) msg(R.string.remove_favorite) else msg(R.string.add_favorite)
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
    page.put(header(tab, if (tab.choosing) msg(R.string.selected_count, tab.selected.size) else title(at), true,
        iconButton(Glyph.MORE, msg(R.string.folder_actions)) { focus(); folderOptions(tab) }, favoriteButton(tab)))
    val head = row()
    val parents = if (tab.choosing) emptyList() else parentsOf(at)
    if (parents.isNotEmpty()) head.put(iconButton(Glyph.UP, msg(R.string.up)) {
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
        at == Place.Bin -> msg(R.string.trash_long_press)
        at == Place.Favorites -> msg(R.string.favorite_sources)
        at is Place.Kind && at.type == Category.RECENT -> msg(R.string.recent_hundred)
        else -> msg(R.string.local_files)
    }
    val count = label("", 12, muted)
    fun showCount(warning: String = "") {
        val message = if (warning.isNotEmpty()) warning else msg(R.string.entry_count, tab.rows.size) +
            if (tv && (!tab.grid || tab.choosing)) "    → " + msg(R.string.file_actions) else ""
        if (count.text != message) {
            count.text = message
            count.setTextColor(if (warning.isEmpty()) muted else ui.error)
        }
        count.visibility = if (tab.rows.isEmpty() && warning.isEmpty()) View.GONE else View.VISIBLE
    }
    showCount()
    head.flex(column().apply {
        if (parents.isNotEmpty()) {
            contentDescription = msg(R.string.folder_path, breadcrumb)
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
        head.put(link(if (exists) msg(R.string.unmount) else msg(R.string.mount)) { focus(); mountFolder(tab, remote) }, WRAP)
    }
    var selectButton: TextView? = null
    fun selectTitle(): String {
        val all = tab.rows.isNotEmpty() && tab.rows.all { !it.item.name.contains(tab.query.trim(), true) || it in tab.selected }
        return if (all) msg(R.string.deselect_all) else msg(R.string.select_all)
    }
    if (!tab.choosing) {
        head.put(iconButton(Glyph.SEARCH, msg(R.string.search)) {
            focus()
            tab.searching = !tab.searching
            tab.query = ""
            render()
        }, 42, 42, left = 5)
        head.put(iconButton(if (tab.grid) Glyph.LIST else Glyph.GRID, if (tab.grid) msg(R.string.list_view) else msg(R.string.grid_view)) {
            focus()
            tab.grid = !tab.grid
            render()
        }, 42, 42, left = 6)
    } else {
        selectButton = link(selectTitle()) { focus(); selectAll(tab) }
        head.put(selectButton, WRAP)
        head.put(link(msg(R.string.done)) { focus(); back() }, WRAP)
    }
    page.put(head, top = 10)
    if (tab.loading || tab.error.isNotEmpty()) {
        page.put(column().apply {
            gravity = Gravity.CENTER
            if (tab.loading) {
                put(android.widget.ProgressBar(ctx), 34, 34)
                put(label(msg(R.string.opening), 14, muted), WRAP, top = 13)
            } else {
                put(label(tab.error, 14, ui.error).apply { gravity = Gravity.CENTER }, top = 10)
                if (remote != null && profile != null) {
                    if (profile.isSmb) put(button(msg(R.string.specify_share), false) { manualShare(tab, profile) }, top = 10)
                    put(button(msg(R.string.sign_in_again)) { connectionForm(tab, profile) }, top = 10)
                } else if (!canManage()) put(button(msg(R.string.manage_permissions)) { requestStorage(at) }, top = 12)
                put(link(msg(R.string.reload)) { refresh(tab) }, top = 8)
            }
        }, MATCH, 0, 1f)
        return@with page
    }

    var scrolling = false
    var touching = false
    fun useFastScroll() = !tv && tab.rows.size > 200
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
        isFastScrollEnabled = useFastScroll()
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
            Place.Bin -> msg(R.string.trash_empty)
            Place.Favorites -> when {
                tab.query.isNotBlank() -> msg(R.string.no_favorites_match)
                tv -> msg(R.string.tv_favorite_hint)
                else -> msg(R.string.favorite_hint)
            }
            else -> if (root) msg(R.string.no_shares) else msg(R.string.no_items_match)
        }, 14, muted).apply { gravity = Gravity.CENTER }, WRAP, top = 12)
        if (root) put(link(msg(R.string.enter_share)) { manualShare(tab, profile) }, WRAP)
    }
    val date = if (AppText.locale.language == "zh") SimpleDateFormat("yyyy-MM-dd  HH:mm", AppText.locale)
        else DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT, AppText.locale)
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
            if (touchStars) {
                // Fast scrolling can intercept a full 48dp strip even with a thin thumb.
                // Recheck recycled rows when a live directory crosses the threshold.
                val end = maxOf(dp(if (useFastScroll()) 48 else 24), grid.verticalScrollbarWidth)
                if (tile.paddingEnd != end)
                    tile.setPaddingRelative(tile.paddingStart, tile.paddingTop, end, tile.paddingBottom)
            }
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
                    star.contentDescription = (if (saved) msg(R.string.remove_favorite) + " · " else msg(R.string.add_favorite) + " · ") + item.name
                    star.setOnClickListener {
                        if (tab.at != at || tab.choosing) return@setOnClickListener
                        focus()
                        val add = favorite !in favorites.snapshot()
                        // A second tap can arrive before GridView's next layout and view rebind.
                        changeFavorites(tab, listOf(favorite), add)
                        val activeNow = favorite in favorites.snapshot()
                        star.starState(activeNow, if (activeNow) orange else muted)
                        star.contentDescription = (if (activeNow) msg(R.string.remove_favorite) + " · " else msg(R.string.add_favorite) + " · ") + item.name
                    }
                } else star.contentDescription = msg(R.string.favorited)
            }
            (texts.getChildAt(0) as TextView).text = item.name
            val pending = item.name in marked && !tab.choosing
            tile.alpha = if (pending && staged?.move == true) 0.62f else 1f
            val note = if (!pending) null else if (staged?.move == true) msg(R.string.pending_move)
                else msg(R.string.pending_copy)
            val summary = when {
                data.origin.isNotEmpty() -> data.origin
                root -> msg(R.string.shared_folder)
                item.folder -> msg(R.string.folder)
                else -> formatSize(item.size)
            }
            val modified = if (item.modified > 0 && !tab.grid && data.origin.isEmpty())
                date.format(Date(item.modified)) else null
            (texts.getChildAt(1) as TextView).text = listOfNotNull(note, summary, modified).joinToString("   ·   ")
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
                    grid.isFastScrollEnabled = useFastScroll()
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
        val search = input(msg(R.string.filter_folder), tab.query, msg(R.string.search_folder),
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
        val commands = buildList {
            if (tab.selected.any { it.shortcut != null }) {
                add(button(msg(R.string.remove_favorite), false) {
                    changeFavorites(tab, tab.selected.mapNotNull { at.favorite(it) }, false)
                })
            } else {
                add(button(msg(R.string.copy), false) { copySelection(tab, false) })
                add(button(msg(R.string.cut), false) { copySelection(tab, true) })
                add(button(msg(R.string.compress), false) { focus(); pack(tab, tab.selected.toList()) })
                if (remote == null) add(button(msg(R.string.trash_action), false, true) { trashSelected(tab) })
                else if (remote.share.isNotEmpty()) add(button(msg(R.string.delete), false, true) {
                    focus()
                    confirmRemoteDelete(tab, remote, tab.selected.toList())
                })
            }
        }
        page.put(SelectionButtons(ctx, commands), top = 9)
    } else if (at.canPaste()) {
        workspace.pasteBar(tab)?.let { clip ->
            val same = clip.from(at)
            page.put(row().apply {
                background = shape(mint, 16)
                pad(10, 7)
                flex(column().apply {
                    put(label(clip.verb + " · " + clip.name, 14, accent, true).apply { singleLineEnd() })
                    put(label(if (same) msg(R.string.select_destination) else msg(R.string.from_storage, clip.source.label), 12, muted).apply { singleLineEnd() }, top = 2)
                })
                val target = if (same) button(msg(R.string.pick_location), false) { focus(); chooseDestination(tab) }
                    else button(msg(R.string.paste_count, clip.items.size)) { focus(); paste(tab) }
                put(target, WRAP, left = 6)
                if (tv && shown.isEmpty() && !tab.searching && !tab.loading) {
                    bindRemoteKeys(grid, tab, target)
                    if (focused) target.post {
                        if (target.isAttachedToWindow && tab == workspace.current && tvDrawer == null)
                            target.requestFocus()
                    }
                }
                put(iconButton(Glyph.CLOSE, msg(R.string.cancel_paste)) { workspace.clip = null; render() }, 40, 42, left = 4)
            }, top = 9)
        }
    }
    page
}
