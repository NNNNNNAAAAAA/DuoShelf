package cn.duoshelf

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
        put(label(msg(R.string.from_path, request.origin), 13, muted), top = 9)
        put(label(msg(R.string.to_path, request.target), 13, accent, true), top = 4)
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
    root.put(heading(if (pending == null) msg(R.string.advanced_transfer) else msg(R.string.resume_transfer), selection.remote.share + "  ·  " + selection.remote.server))
    root.put(fileCard(selection.remote, selection.size, selection.folder), top = 18)
    pending?.let { root.put(label(msg(R.string.resume_bytes, formatSize(it.completed())), 13, accent), top = 11) }
    val (left,right) = columns(root)
    val options = panel()
    val workers = button("", false) {}
    val block = button("", false) {}
    val effective = label("", 13, muted)
    fun update() {
        workers.text = msg(R.string.menu_choice, msg(R.string.workers, selection.plan.workers))
        block.text = msg(R.string.menu_choice, msg(R.string.kib_count, selection.plan.request / KIB))
        val limit = selection.plan.bounded(2 * MIB)
        effective.text = if (limit == selection.plan) msg(R.string.parallel_read_hint)
            else msg(R.string.request_limit, limit.request / KIB)
    }
    workers.setOnClickListener {
        AlertDialog.Builder(ctx).setTitle(msg(R.string.parallel_reads)).setSingleChoiceItems(
            (1..16).map { msg(R.string.workers, it) }.toTypedArray(), selection.plan.workers - 1
        ) { dialog, index ->
            selection.plan = selection.plan.copy(workers = index + 1)
            update()
            dialog.dismiss()
        }.show()
    }
    block.setOnClickListener {
        AlertDialog.Builder(ctx).setTitle(msg(R.string.block_size)).setSingleChoiceItems(
            REQUEST_KIB.map { msg(R.string.kib_count, it) }.toTypedArray(), REQUEST_KIB.indexOf(selection.plan.request / KIB)
        ) { dialog, index ->
            selection.plan = selection.plan.copy(request = REQUEST_KIB[index] * KIB)
            update()
            dialog.dismiss()
        }.show()
    }
    options.put(row().apply {
        flex(column().apply {
            put(label(msg(R.string.parallel_reads), 14, ink, true))
            put(workers, top = 9)
        })
        flex(column().apply {
            put(label(msg(R.string.block_size), 14, ink, true))
            put(block, top = 9)
        }, 12)
    })
    update()
    options.put(effective, top = 12)
    options.put(View(ctx).apply { setBackgroundColor(line) }, h = 1, top = 14)
    options.put(row().apply {
        flex(label(msg(R.string.auto_test), 16, ink, true))
        put(link(if (selection.tested == null) msg(R.string.start_speed_test) else msg(R.string.test_again)) {
            if (selection.size == 0L) toast(msg(R.string.empty_speed_test)) else start(selection, true)
        }, WRAP)
    }, top = 3)
    val result = selection.tested
    if (result != null) {
        options.put(label(msg(R.string.recommended_result, result.plan, speed(result.average)), 14, accent, true))
        options.put(link(msg(R.string.test_details)) {
            AlertDialog.Builder(ctx).setTitle(msg(R.string.segment_test)).setView(scroll(trialPanel(result)))
                .setPositiveButton(msg(R.string.close), null).show()
        }, WRAP)
    } else {
        options.put(label(msg(R.string.auto_test_hint), 13, muted))
    }
    if (selection.remote.server.protocol == Protocol.SMB) left.put(options, top = 13)
    else left.put(label(selection.remote.server.protocol.title + "   ·   " + msg(R.string.single_range), 14, muted), top = 14)
    val integrity = panel()
    integrity.put(label(msg(R.string.integrity), 15, ink, true))
    integrity.put(label(msg(R.string.integrity_hint), 13, muted), top = 6)
    val hash = input(msg(R.string.expected_hash), selection.expected, msg(R.string.hash_hint),
        InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
    if (!pending?.expected.isNullOrEmpty()) {
        hash.isFocusable = false
        hash.isCursorVisible = false
        hash.setTextIsSelectable(true)
        hash.keyListener = null
        integrity.put(label(msg(R.string.keep_hash), 12, accent), top = 7)
    } else hash.watch { selection.expected = it }
    integrity.put(hash, top = 10)
    right.put(integrity, top = 13)
    right.put(button(if (pending != null) msg(R.string.verify_resume) else msg(R.string.copy_local)) { start(selection, false) }, top = 16)
    if (pending != null) right.put(link(msg(R.string.discard_checkpoint), ui.error) { confirmDiscard() })
    else right.put(label(msg(R.string.auto_rename), 12, muted).apply { gravity = Gravity.CENTER }, top = 10)
    root.gap(12)
    scroll(root)
}

private fun Ui.trialPanel(result: Progress) = panel().apply {
    put(label(msg(R.string.same_range_speed), 16, ink, true))
    put(label(msg(R.string.benchmark_summary, formatSize(result.startOffset), formatSize(result.total)), 12, muted), top = 6)

    val topSpeed = result.trials.maxOfOrNull { it.rate }?.coerceAtLeast(0.001) ?: 1.0
    for (sample in result.trials) {
        val pick = sample.plan == result.plan
        put(row().apply {
            put(label(sample.plan.toString(), 12, if (pick) accent else muted, pick).apply { fitCaption() }, 134)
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
    put(label(msg(R.string.benchmark_tie), 12, muted), top = 15)
}

private fun Ui.toneBar() = if (dark) Color.rgb(67, 144, 136) else Color.rgb(120, 185, 171)

internal class ProgressView(private val activity: TransferActivity, private val job: TransferJob) {
    private val ui = activity.ui
    private val title = ui.label("", 23, ui.ink, true)
    private val speed = ui.label("0.0", 44, Color.WHITE, true)
    private val rateLabel = ui.label(msg(R.string.live_speed), 13, ui.pale)
    private val plot = SpeedPlot(activity, ui.bright)
    private val ratio = ui.label("", 16, Color.WHITE, true)
    private val amount = ui.label("", 12, ui.pale)
    private val remaining = ui.label("", 14, ui.pale, true)
    private val info = ui.label("", 13, ui.muted)
    private val details = ui.label("", 16, ui.ink, true)
    private val bar = ClipDrawable(ui.shape(ui.bright, 4), Gravity.START, ClipDrawable.HORIZONTAL)
    private val controls = ui.row()
    private val pause = ui.button(msg(R.string.pause), false) { job.pause(); update(job.view()) }
    val root: View

    init {
        with(ui) {
            val page = activity.page()
            page.put(row().apply {
                flex(title)
                put(link(msg(R.string.return_to_browse)) { activity.finish() }, WRAP)
            })
            val (left, right) = activity.columns(page)
            if (!activity.split) page.put(requestCard(job.request), top = 12)
            left.put(panel(hero).apply {
                put(rateLabel)
                put(row().apply {
                    put(speed, WRAP)
                    put(label(msg(R.string.speed_unit), 18, bright, true), WRAP, left = 9)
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
            controls.flex(button(if (job.request.benchmark) msg(R.string.stop_speed_test) else msg(R.string.cancel_transfer), false, true) {
                if (job.request.benchmark) job.control.stop(Stop.CANCEL)
                else AlertDialog.Builder(ctx).setTitle(msg(R.string.cancel_transfer_question)).setMessage(
                    if (job.request is BatchRequest) msg(R.string.stop_batch_hint)
                    else msg(R.string.cancel_chunk_hint))
                    .setPositiveButton(msg(R.string.cancel_transfer)) { _, _ -> job.control.stop(Stop.CANCEL) }
                    .setNegativeButton(msg(R.string.keep_task), null).show()
            }, if (job.request.benchmark) 0 else 10)
            right.put(controls, top = 16)
            root = activity.scroll(page)
            update(job.view())
        }
    }

    fun update(p: Progress) {
        val stop = job.control.reason
        pause.text = if (job.control.holding) msg(R.string.resume) else msg(R.string.pause)
        title.text = when (stop) {
            Stop.PAUSE -> msg(R.string.saving_resume)
            Stop.CANCEL -> msg(R.string.stopping)
            else -> job.phaseTitle(p)
        }
        rateLabel.text = when (p.phase) {
            Phase.CHECKPOINT -> if (job.request is ArchiveRequest) msg(R.string.remote_read_speed) else msg(R.string.verification_speed)
            Phase.VERIFYING -> msg(R.string.verification_speed)
            Phase.PROBING -> msg(R.string.test_group, p.trials.size + 1)
            else -> msg(R.string.transfer_speed)
        }
        speed.text = cn.duoshelf.speed(p.rate)
        plot.push(p.rate)
        val streaming = job.request is ArchiveRequest && p.phase == Phase.COPYING && p.total == 0L
        ratio.text = if (streaming) msg(R.string.processed) else String.format(AppText.locale, "%.1f%%", p.fraction * 100)
        amount.text = if (streaming) formatSize(p.done) else msg(R.string.progress_bytes, formatSize(p.done), formatSize(p.total))
        bar.level = (p.fraction * 10000).toInt()
        remaining.text = if (p.total > 0) msg(R.string.remaining, eta(p.total - p.done, p.rate)) else ""
        details.text = if (job.request is BatchRequest) job.request.route else p.plan.toString() + if (p.connections > 0) "   ·   " + msg(R.string.connection_count, p.connections) else ""
        info.text = p.info.ifEmpty { when (p.phase) {
            Phase.CHECKPOINT -> msg(R.string.checking_chunks)
            Phase.VERIFYING -> msg(R.string.verifying_chunks)
            Phase.PROBING -> msg(R.string.benchmark_read_only)
            Phase.COPYING -> msg(R.string.average_retries, cn.duoshelf.speed(p.average), p.retries)
            else -> msg(R.string.preparing_transfer)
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
    val title = if (batch != null && p.phase == Phase.COMPLETE) when {
        batch is ArchiveRequest -> if (batch.extract) msg(R.string.extraction_done) else msg(R.string.compression_done)
        batch.move -> msg(R.string.move_done)
        else -> msg(R.string.copy_done)
    } else p.phase.title
    val received = batch is IncomingRequest && p.phase == Phase.COMPLETE
    root.put(heading(title, if (received) p.filename.ifEmpty { job.request.name } else job.request.name))
    val (left,right) = columns(root)
    if (batch != null) {
        left.put(requestCard(batch), top = 16)
        right.put(panel().apply {
            put(label(p.info, 15, if (p.phase == Phase.FAILED || p.phase == Phase.RETAINED) ui.error else ink, true))
            put(label(formatSize(p.done) + " / " + formatSize(p.total), 14, muted), top = 10)
            if (p.hash.isNotEmpty()) put(label("SHA-256\n" + p.hash, 13, muted).apply { setTextIsSelectable(true) }, top = 9)
        }, top = 14)
        if (batch is PasteRequest && (p.phase == Phase.FAILED || p.phase == Phase.CANCELLED)) {
            right.put(button(msg(R.string.restore_clipboard), false) {
                FileClipboard.value = batch.clip
                toast(msg(R.string.check_before_paste))
                files()
            }, top = 14)
        }
        if (batch is IncomingRequest) {
            if (received) right.put(button(msg(R.string.open_directory)) {
                SaveLocationActivity.open(this@resultPage, batch)
                files()
            }, top = 14)
            right.put(button(msg(R.string.close), false) { files() }, top = 14)
        } else right.put(button(msg(R.string.back_to_files)) { files() }, top = 14)
        return@with scroll(root)
    }
    when (p.phase) {
        Phase.COMPLETE -> {
            left.put(panel(hero).apply {
                put(label(msg(R.string.saved_to) + " " + job.request.folder.ifEmpty { "Download" }, 14, bright, true))
                put(label(p.filename, 21, Color.WHITE, true), top = 11)
                put(row().apply {
                    flex(stat(msg(R.string.file_size), formatSize(p.total), true))
                    flex(stat(msg(R.string.copy_average), msg(R.string.speed_value, speed(p.average)), true), 10)
                }, top = 22)
                put(label(p.plan.toString() + "   ·   " + msg(R.string.elapsed, speed(p.duration)), 13, pale), top = 14)
            }, top = 18)
            right.put(panel().apply {
                put(badge(if ((job.request as Request).expected.isNotEmpty()) msg(R.string.hash_and_chunks_ok) else msg(R.string.all_chunks_ok)), WRAP)
                put(label(msg(R.string.local_hash), 14, ink, true), top = 17)
                put(label(p.hash, 13, muted).apply { setTextIsSelectable(true) }, top = 7)
                put(link(msg(R.string.copy_checksum)) {
                    getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("SHA-256", p.hash))
                    toast(msg(R.string.checksum_copied))
                }, WRAP, top = 3)
            }, top = 13)
            right.put(button(msg(R.string.back_to_files)) { files() }, top = 16)
        }
        Phase.TUNED -> {
            left.put(panel(hero).apply {
                put(label(msg(R.string.recommendation), 13, pale))
                put(label(p.plan.toString(), 25, Color.WHITE, true), top = 7)
                put(label(msg(R.string.max_read, speed(p.average), formatSize(p.ceiling.toLong())), 13, bright), top = 10)
            }, top = 15)
            right.put(trialPanel(p), top = 12)
            if (current != null) left.put(button(msg(R.string.copy_recommended)) { start(current, false) }, top = 15)
            left.put(link(msg(R.string.back_to_settings)) { settings() })
        }
        else -> {
            left.put(panel().apply {
                put(label(p.info, 15, if (p.phase == Phase.FAILED) ui.error else ink, true))
                this@resultPage.pending?.let {
                    put(label(msg(R.string.resume_point, formatSize(it.completed()), formatSize(it.stamp.size)), 14, muted), top = 12)
                }
                put(label(p.plan.toString(), 13, muted), top = 10)
            }, top = 16)
            if (current != null && p.phase != Phase.CANCELLED) {
                right.put(button(if (job.request.benchmark) msg(R.string.test_again) else if (p.phase == Phase.PAUSED) msg(R.string.resume_transfer) else msg(R.string.retry)) {
                    start(current, job.request.benchmark)
                }, top = 16)
            }
            right.put(button(msg(R.string.advanced_transfer), false) { settings() }, top = 10)
            right.put(link(msg(R.string.back_to_files)) { files() })
            if (this@resultPage.pending != null) right.put(link(msg(R.string.discard_checkpoint), ui.error) { confirmDiscard() })
        }
    }
    root.gap(12)
    scroll(root)
}
