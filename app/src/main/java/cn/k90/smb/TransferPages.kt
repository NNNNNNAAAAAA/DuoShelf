package cn.k90.smb

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ClipDrawable
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale

private fun Ui.fileCard(remote: Remote, size: Long, folder: String = "") = row().apply {
    background = shape(card, 18)
    pad(14)
    put(icon(Glyph.FILE).apply { background = shape(mint, 13) }, 44, 44)
    flex(column().apply {
        put(label(remote.name, 16, ink, true).apply { maxLines = 4; ellipsize = TextUtils.TruncateAt.END })
        put(label(formatSize(size) + "   ·   " + (folder.ifEmpty { "Download" }).substringAfterLast('/') + "/", 13, muted), top = 6)
    }, 12)
}

private fun Ui.requestCard(request: TransferRequest) = when (request) {
    is Request -> fileCard(request.remote, request.size, request.folder)
    is BatchRequest -> panel().apply {
        put(badge(request.operation + "   ·   " + request.route), WRAP)
        put(label(request.name, 16, ink, true).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END }, top = 10)
        put(label("从  " + request.clip.origin, 13, muted), top = 9)
        put(label("到  " + request.target, 13, accent, true), top = 4)
    }
}

private fun Ui.stat(name: String, data: String, dark: Boolean = false) = column().apply {
    put(label(name, 12, if (dark) pale else muted))
    put(label(data, 16, if (dark) Color.WHITE else ink, true), top = 5)
}

private fun TransferActivity.columns(root: LinearLayout): Pair<LinearLayout, LinearLayout> {
    if (!split) return root to root
    val left = ui.column()
    val right = ui.column()
    root.put(ui.row().apply {
        gravity = Gravity.TOP
        flex(left)
        flex(right, 16)
    })
    return left to right
}

internal fun TransferActivity.selectionPage(selection: Selection): View = with(ui) {
    val pending = this@selectionPage.pending?.takeIf { it.remote == selection.remote }
    val root = page()
    root.put(heading(if (pending == null) "高级传输选项" else "继续传输", selection.remote.share + "  ·  " + selection.remote.server))
    root.put(fileCard(selection.remote, selection.size, selection.folder), top = 18)
    pending?.let { root.put(label("已保存 " + formatSize(it.completed()) + "，续传前会重新校验", 13, accent), top = 11) }
    val (left,right) = columns(root)
    val options = panel()
    val workers = button("", false) {}
    val block = button("", false) {}
    val effective = label("", 13, muted)
    fun update() {
        workers.text = selection.plan.workers.toString() + " 路  ﹀"
        block.text = (selection.plan.request / KIB).toString() + " KiB  ﹀"
        val limit = selection.plan.bounded(2 * MIB)
        effective.text = if (limit == selection.plan) "使用同一文件的不同偏移，块大小按服务器上限调整。"
            else "为限制内存，每次实际请求最多 " + limit.request / KIB + " KiB。"
    }
    workers.setOnClickListener {
        AlertDialog.Builder(ctx).setTitle("并发读取").setSingleChoiceItems(
            (1..16).map { "$it 路" }.toTypedArray(), selection.plan.workers - 1
        ) { dialog, index ->
            selection.plan = selection.plan.copy(workers = index + 1)
            update()
            dialog.dismiss()
        }.show()
    }
    block.setOnClickListener {
        AlertDialog.Builder(ctx).setTitle("请求块大小").setSingleChoiceItems(
            REQUEST_KIB.map { "$it KiB" }.toTypedArray(), REQUEST_KIB.indexOf(selection.plan.request / KIB)
        ) { dialog, index ->
            selection.plan = selection.plan.copy(request = REQUEST_KIB[index] * KIB)
            update()
            dialog.dismiss()
        }.show()
    }
    options.put(row().apply {
        flex(column().apply {
            put(label("并发读取", 14, ink, true))
            put(workers, top = 9)
        })
        flex(column().apply {
            put(label("请求块大小", 14, ink, true))
            put(block, top = 9)
        }, 12)
    })
    update()
    options.put(effective, top = 12)
    options.put(View(ctx).apply { setBackgroundColor(line) }, h = 1, top = 14)
    options.put(row().apply {
        flex(label("自动测速", 16, ink, true))
        put(link(if (selection.tested == null) "开始测速" else "重新测速") {
            if (selection.size == 0L) toast("空文件无法测速") else start(selection, true)
        }, WRAP)
    }, top = 3)
    val result = selection.tested
    if (result != null) {
        options.put(label("推荐 " + result.plan + "   ·   " + speed(result.average) + " MB/s", 14, accent, true))
        options.put(link("查看测速明细") {
            AlertDialog.Builder(ctx).setTitle("同段读取测速").setView(scroll(trialPanel(result)))
                .setPositiveButton("关闭", null).show()
        }, WRAP)
    } else {
        options.put(label("在同一段数据上比较 1、2、4、6、8 路和不同分块，自动选择参数。只读取，不保存。", 13, muted))
    }
    if (selection.remote.server.protocol == Protocol.SMB) left.put(options, top = 13)
    else left.put(label(selection.remote.server.protocol.title + "   ·   单路按偏移读取", 14, muted), top = 14)
    val integrity = panel()
    integrity.put(label("完整性校验", 15, ink, true))
    integrity.put(label("自动回读并比对每段，也可以填入源文件的 SHA-256。", 13, muted), top = 6)
    val hash = input("预期 SHA-256", selection.expected, "选填，64 位十六进制",
        InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
    if (!pending?.expected.isNullOrEmpty()) {
        hash.isFocusable = false
        hash.isCursorVisible = false
        hash.setTextIsSelectable(true)
        hash.keyListener = null
        integrity.put(label("沿用建立断点时的摘要", 12, accent), top = 7)
    } else hash.watch { selection.expected = it }
    integrity.put(hash, top = 10)
    right.put(integrity, top = 13)
    right.put(button(if (pending != null) "校验断点并继续" else "复制到本机") { start(selection, false) }, top = 16)
    if (pending != null) right.put(link("丢弃断点", ui.error) { confirmDiscard() })
    else right.put(label("同名文件将自动改名保存", 12, muted).apply { gravity = Gravity.CENTER }, top = 10)
    root.gap(12)
    scroll(root)
}

private fun Ui.trialPanel(result: Progress) = panel().apply {
    put(label("同段读取  ·  MB/s", 16, ink, true))
    put(label("偏移 " + formatSize(result.startOffset) + "   ·   每次 " + formatSize(result.total) +
        "   ·   未写盘", 12, muted), top = 6)
    val topSpeed = result.trials.maxOfOrNull { it.rate }?.coerceAtLeast(0.001) ?: 1.0
    for (sample in result.trials) {
        val pick = sample.plan == result.plan
        put(row().apply {
            put(label(sample.plan.toString(), 12, if (pick) accent else muted, pick), 115)
            flex(LinearLayout(ctx).apply {
                background = shape(field, 4)
                orientation = LinearLayout.HORIZONTAL
                val share = (sample.rate / topSpeed).toFloat().coerceIn(0.001f, 1f)
                put(View(ctx).apply { background = shape(if (pick) accent else toneBar(), 4) }, 0, 7, share)
                put(View(ctx), 0, 7, 1 - share)
            }, 4)
            put(label(speed(sample.rate), 14, if (pick) accent else ink, true).apply { gravity = Gravity.END }, 60)
        }, top = 12)
    }
    put(label("速度差在 3% 以内时，优先使用更少的并发和更小的块。", 12, muted), top = 15)
}

private fun Ui.toneBar() = if (dark) Color.rgb(67, 144, 136) else Color.rgb(120, 185, 171)

internal class ProgressView(private val activity: TransferActivity, private val job: TransferJob) {
    private val ui = activity.ui
    private val title = ui.label("", 23, ui.ink, true)
    private val speed = ui.label("0.0", 44, Color.WHITE, true)
    private val rateLabel = ui.label("实时速度", 13, ui.pale)
    private val plot = SpeedPlot(activity, ui.bright)
    private val ratio = ui.label("", 16, Color.WHITE, true)
    private val amount = ui.label("", 12, ui.pale)
    private val remaining = ui.label("", 14, ui.pale, true)
    private val info = ui.label("", 13, ui.muted)
    private val details = ui.label("", 16, ui.ink, true)
    private val bar = ClipDrawable(ui.shape(ui.bright, 4), Gravity.START, ClipDrawable.HORIZONTAL)
    private val controls = ui.row()
    private val pause = ui.button("暂停", false) { job.pause(); update(job.view()) }
    val root: View

    init {
        with(ui) {
            val page = activity.page()
            page.put(row().apply {
                flex(title)
                put(link("返回浏览") { activity.finish() }, WRAP)
            })
            val (left, right) = activity.columns(page)
            if (!activity.split) page.put(requestCard(job.request), top = 12)
            left.put(panel(hero).apply {
                put(rateLabel)
                put(row().apply {
                    put(speed, WRAP)
                    put(label("MB/s", 18, bright, true), WRAP, left = 9)
                }, top = 5)
                put(plot, h = 66, top = 6)
                put(row().apply {
                    flex(ratio)
                    put(remaining, WRAP)
                }, top = 12)
                put(View(ctx).apply { background = shape(0x33FFFFFF, 5); foreground = bar }, h = 7, top = 11)
                put(amount, top = 12)
            }, top = 13)
            if (activity.split) right.put(requestCard(job.request), top = 13)
            right.put(panel().apply {
                put(details)
                put(info, top = 8)
            }, top = 13)
            if (!job.request.benchmark) {
                controls.flex(pause)
            }
            controls.flex(button(if (job.request.benchmark) "停止测速" else "取消传输", false, true) {
                if (job.request.benchmark) job.control.stop(Stop.CANCEL)
                else AlertDialog.Builder(ctx).setTitle("取消传输？").setMessage(
                    if (job.request is BatchRequest) "停止传输并尝试清理临时项目，已经保存的项目会保留。"
                    else "会删除本次传输的临时分片。想稍后继续，可以选择暂停。")
                    .setPositiveButton("取消传输") { _, _ -> job.control.stop(Stop.CANCEL) }
                    .setNegativeButton("保留任务", null).show()
            }, if (job.request.benchmark) 0 else 10)
            right.put(controls, top = 16)
            root = activity.scroll(page)
            update(job.view())
        }
    }

    fun update(p: Progress) {
        val stop = job.control.reason
        pause.text = if (job.control.holding) "继续" else "暂停"
        title.text = when (stop) {
            Stop.PAUSE -> "正在保存断点…"
            Stop.CANCEL -> "正在停止…"
            else -> job.phaseTitle(p)
        }
        rateLabel.text = when (p.phase) {
            Phase.CHECKPOINT -> if (job.request is ArchiveRequest) "远程读取速度" else "校验速度"
            Phase.VERIFYING -> "校验速度"
            Phase.PROBING -> "只读测速  ·  第 " + (p.trials.size + 1) + " 组"
            else -> "实时传输速度"
        }
        speed.text = cn.k90.smb.speed(p.rate)
        plot.push(p.rate)
        val streaming = job.request is ArchiveRequest && p.phase == Phase.COPYING && p.total == 0L
        ratio.text = if (streaming) "已处理" else String.format(Locale.ROOT, "%.1f%%", p.fraction * 100)
        amount.text = formatSize(p.done) + if (streaming) "" else "  /  " + formatSize(p.total)
        bar.level = (p.fraction * 10000).toInt()
        remaining.text = if (p.total > 0) "剩余 " + eta(p.total - p.done, p.rate) else ""
        details.text = if (job.request is BatchRequest) job.request.route else p.plan.toString() + if (p.connections > 0) "   ·   " + p.connections + " 个连接" else ""
        info.text = p.info.ifEmpty { when (p.phase) {
            Phase.CHECKPOINT -> "检查已保存的分片，损坏部分将重新读取"
            Phase.VERIFYING -> "回读本机文件，比对分段摘要并计算 SHA-256"
            Phase.PROBING -> "同一文件、同一偏移，仅读取，不写盘"
            Phase.COPYING -> "本轮平均 " + cn.k90.smb.speed(p.average) + " MB/s   ·   重试 " + p.retries + " 次"
            else -> "正在准备传输…"
        } }
        controls.visibility = if (stop != null || p.phase == Phase.PUBLISHING || p.phase == Phase.REMOVING) View.INVISIBLE else View.VISIBLE
    }
}

internal fun TransferActivity.resultPage(job: TransferJob): View = with(ui) {
    val p = job.view()
    val root = page()
    val current = this@resultPage.selection
    fun settings() {
        TransferService.dismiss()
        render()
    }
    fun files() {
        TransferService.dismiss()
        finish()
    }
    val batch = job.request as? BatchRequest
    val title = if (batch != null && p.phase == Phase.COMPLETE) batch.operation + "完成" else p.phase.title
    root.put(heading(title, job.request.name))
    val (left,right) = columns(root)
    if (batch != null) {
        left.put(requestCard(batch), top = 16)
        right.put(panel().apply {
            put(label(p.info, 15, if (p.phase == Phase.FAILED || p.phase == Phase.RETAINED) ui.error else ink, true))
            put(label(formatSize(p.done) + " / " + formatSize(p.total), 14, muted), top = 10)
            if (p.hash.isNotEmpty()) put(label("SHA-256\n" + p.hash, 13, muted).apply { setTextIsSelectable(true) }, top = 9)
        }, top = 14)
        if (batch is PasteRequest && (p.phase == Phase.FAILED || p.phase == Phase.CANCELLED)) {
            right.put(button("重新放入剪贴板", false) {
                FileClipboard.value = batch.clip
                toast("请核对源目录后重新粘贴")
                files()
            }, top = 14)
        }
        right.put(button("返回文件列表") { files() }, top = 14)
        return@with scroll(root)
    }
    when (p.phase) {
        Phase.COMPLETE -> {
            left.put(panel(hero).apply {
                put(label("已保存到 " + job.request.folder.ifEmpty { "Download" }, 14, bright, true))
                put(label(p.filename, 21, Color.WHITE, true), top = 11)
                put(row().apply {
                    flex(stat("文件大小", formatSize(p.total), true))
                    flex(stat("本轮复制均速", speed(p.average) + " MB/s", true), 10)
                }, top = 22)
                put(label(p.plan.toString() + "   ·   本轮 " + speed(p.duration) + " 秒", 13, pale), top = 14)
            }, top = 18)
            right.put(panel().apply {
                put(badge(if ((job.request as Request).expected.isNotEmpty()) "分片与源摘要均匹配" else "所有分片回读一致"), WRAP)
                put(label("本地 SHA-256", 14, ink, true), top = 17)
                put(label(p.hash, 13, muted).apply { setTextIsSelectable(true) }, top = 7)
                put(link("复制校验值") {
                    getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("SHA-256", p.hash))
                    toast("已复制 SHA-256")
                }, WRAP, top = 3)
            }, top = 13)
            right.put(button("返回文件列表") { files() }, top = 16)
        }
        Phase.TUNED -> {
            left.put(panel(hero).apply {
                put(label("推荐设置", 13, pale))
                put(label(p.plan.toString(), 25, Color.WHITE, true), top = 7)
                put(label(speed(p.average) + " MB/s   ·   单次读取上限 " + formatSize(p.ceiling.toLong()), 13, bright), top = 10)
            }, top = 15)
            right.put(trialPanel(p), top = 12)
            if (current != null) left.put(button("按推荐设置复制") { start(current, false) }, top = 15)
            left.put(link("返回调整参数") { settings() })
        }
        else -> {
            left.put(panel().apply {
                put(label(p.info, 15, if (p.phase == Phase.FAILED) ui.error else ink, true))
                this@resultPage.pending?.let {
                    put(label("断点  " + formatSize(it.completed()) + " / " + formatSize(it.stamp.size), 14, muted), top = 12)
                }
                put(label(p.plan.toString(), 13, muted), top = 10)
            }, top = 16)
            if (current != null && p.phase != Phase.CANCELLED) {
                right.put(button(if (job.request.benchmark) "重新测速" else if (p.phase == Phase.PAUSED) "继续传输" else "重试") {
                    start(current, job.request.benchmark)
                }, top = 16)
            }
            right.put(button("高级传输选项", false) { settings() }, top = 10)
            right.put(link("返回文件列表") { files() })
            if (this@resultPage.pending != null) right.put(link("丢弃断点", ui.error) { confirmDiscard() })
        }
    }
    root.gap(12)
    scroll(root)
}
