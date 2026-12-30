package cn.duoshelf

internal data class Request(
    val login: Login,
    val remote: Remote,
    val size: Long,
    override val plan: Plan,
    val expected: String = "",
    override val benchmark: Boolean = false,
    val profileId: String = "",
    override val folder: String = ""
) : TransferRequest {
    override val name get() = remote.name
    override val route get() = remote.server.protocol.title + " → " + msg(R.string.local)
    override fun uses(id: String) = profileId == id
    override fun close() = login.close()
}

internal class TransferJob(val request: TransferRequest) {
    val control = if (request is IncomingRequest) Control(request::cancel) else Control()
    val meter = Meter(request.plan)
    @Volatile var running = true
        private set
    private var record: Record? = null

    fun view(): Progress {
        val progress = meter.view()
        return if (!running || !control.holding || progress.phase.terminal) progress else
            progress.copy(phase = Phase.HOLDING, rate = 0.0, info = msg(R.string.hold_hint))
    }

    fun phaseTitle(progress: Progress) = when {
        request is ArchiveRequest && progress.phase == Phase.CHECKPOINT -> msg(R.string.read_remote_archive)
        request is ArchiveRequest && progress.phase == Phase.COPYING -> if (request.extract) msg(R.string.extracting) else msg(R.string.compressing)
        request is ArchiveRequest && progress.phase == Phase.COMPLETE -> if (request.extract) msg(R.string.extraction_done) else msg(R.string.compression_done)
        else -> progress.phase.title
    }

    fun pause() {
        if (request is BatchRequest) control.toggleHold() else control.stop(Stop.PAUSE)
    }

    fun run(store: DownloadStore) {
        try {
            if (request is BatchRequest) {
                request.run(control, meter)
                return
            }
            check(request is Request)
            withRetries(control, { attempt, seconds ->
                meter.begin(Progress(Phase.RETRYING, request.size, record?.completed() ?: 0,
                    plan = request.plan, retries = attempt, info = msg(R.string.reconnect_delay, seconds, attempt)))
            }) { attempt ->
                meter.begin(Progress(total = request.size, plan = request.plan, retries = attempt))
                Sources { Network.open(request.login, request.remote) }.use { sources ->
                    if (request.benchmark) probe(sources, attempt)
                    else download(request, store, sources, attempt)
                }
            }
        } catch (e: Throwable) {
            val current = meter.view()
            val pending = record
            val stopped = control.reason
            val final = when {
                stopped == Stop.CANCEL -> try {
                    if (pending != null) store.discard(pending)
                    current.copy(phase = Phase.CANCELLED, info = msg(R.string.task_cancelled))
                } catch (_: Exception) {
                    current.copy(phase = Phase.FAILED, info = msg(R.string.cancel_cleanup_failed))
                }
                stopped == Stop.PAUSE && pending != null -> {
                    val persisted = runCatching { store.load() }.getOrNull()
                    if (persisted == null) current.copy(phase = Phase.FAILED, info = msg(R.string.resume_unavailable))
                    else current.copy(phase = Phase.PAUSED, total = persisted.stamp.size,
                        done = persisted.completed(), info = msg(R.string.resume_saved))
                }
                stopped == Stop.PAUSE -> current.copy(phase = Phase.PAUSED, info = msg(R.string.restart_transfer))
                else -> current.copy(phase = Phase.FAILED, total = (request as? Request)?.size ?: 0, done = pending?.completed() ?: 0,
                    info = e.explain())
            }
            meter.begin(final.copy(rate = 0.0))
            if (e is VirtualMachineError) throw e
        } finally {
            request.close()
            running = false
        }
    }

    private fun probe(sources: Sources, attempt: Int) {
        val handles = sources.obtain(4, control)
        val results = mutableListOf<Trial>()
        val max = handles.minOf { it.maxRead }
        val tests = Benchmark(handles, control).run(
            onStart = { plan, start, bytes ->
                meter.begin(Progress(Phase.PROBING, bytes, plan = plan, connections = minOf(plan.workers, handles.size),
                    startOffset = start, trials = results.toList(), retries = attempt, ceiling = max))
            },
            onBytes = meter::add,
            onResult = { results += it }
        )
        val pick = Benchmark.choose(tests)
        control.check()
        meter.begin(meter.view().copy(phase = Phase.TUNED, trials = tests,
            plan = pick.plan, average = pick.rate, rate = 0.0, done = pick.bytes,
            connections = minOf(pick.plan.workers, handles.size)))
    }

    private fun download(request: Request, store: DownloadStore, sources: Sources, attempt: Int) {
        val primary = sources.obtain(1, control).first()
        val stamp = primary.stamp()
        val persisted = store.load()
        if (stamp.size != request.size) throw SourceChanged()
        if (persisted != null && persisted.remote != request.remote)
            throw LocalFailure(msg(R.string.resolve_other_transfer))
        if (persisted != null) primary.confirm(persisted, control)
        val handles = sources.obtain(minOf(request.plan.workers, partCount(stamp.size).coerceAtLeast(1)), control)
        val max = handles.minOf { it.maxRead }
        val plan = request.plan.bounded(max)
        control.check()
        val state = if (persisted == null) {
            val sample = primary.fingerprint(stamp.size, control)
            control.check()
            store.create(request.remote, stamp, sample, request.plan, request.expected, request.folder, request.profileId)
        } else {
            if (persisted.localFolder() != request.folder) throw LocalFailure(msg(R.string.resume_original_folder))
            if (persisted.expected.isNotEmpty() && persisted.expected != request.expected)
                throw LocalFailure(msg(R.string.resume_hash_fixed))
            persisted.copy(plan = request.plan, expected = request.expected, profileId = request.profileId)
        }
        record = state
        val base = Progress(total = stamp.size, plan = plan, connections = handles.size,
            retries = attempt, ceiling = max)
        val hash: String
        store.open(state).use { output ->
            val engine = TransferEngine(state, output, control, store::save)
            if (persisted != null) {
                meter.begin(base.copy(phase = Phase.CHECKPOINT, total = state.completed()))
                engine.verify(false, meter::set)
                store.save(state)
            }
            val saved = state.completed()
            store.checkSpace(stamp.size - saved, request.folder)
            meter.begin(base.copy(phase = Phase.COPYING, done = saved))
            engine.transfer(handles, meter::add)
            val copied = meter.view()
            meter.begin(copied.copy(phase = Phase.VERIFYING, rate = 0.0, done = 0))
            // The input is stable and all bytes durable. Don't hold SMB read locks during local verification.
            sources.close()
            hash = engine.verify(true, meter::set)
        }
        control.check()
        meter.begin(meter.view().copy(phase = Phase.PUBLISHING, rate = 0.0))
        val name = store.publish(state)
        record = null
        meter.begin(meter.view().copy(phase = Phase.COMPLETE, hash = hash, filename = name, done = stamp.size))
    }
}
