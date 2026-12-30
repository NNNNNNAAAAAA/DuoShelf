package cn.duoshelf

import org.json.JSONObject

// Releases through 1.1.7 persisted Chinese labels. Only decode known metadata, never file names or paths.
internal fun JSONObject.isMove() = optString("operation") in setOf("move", "移动")
internal fun JSONObject.needsReview() = optString("operation") in setOf("review", "已复制，需核对原件")

internal fun JSONObject.operationLabel() = msg(when (optString("operation")) {
    "compress", "压缩" -> R.string.compress
    "extract", "解压" -> R.string.extract
    "move", "移动" -> R.string.move
    "review", "已复制，需核对原件" -> R.string.copied_needs_review
    else -> R.string.copy
})

internal fun JSONObject.historyName(): String {
    val count = optInt("items")
    return if (count > 1) msg(R.string.item_count, count) else optString("name")
}

internal fun JSONObject.routeLabel(): String {
    val route = optString("protocol")
    if (route == "LOCAL → LOCAL" || route == "本机 → 本机") return msg(R.string.local_route)
    return route.split(" → ").joinToString(" → ") {
        when (it) {
            "LOCAL", "本机" -> msg(R.string.local)
            "SHARED" -> msg(R.string.incoming_source)
            else -> it
        }
    }
}

internal fun JSONObject.planLabel(): String {
    val workers = optInt("workers")
    val request = optInt("request")
    if (workers in 1..16 && request in 1..2 * MIB) return Plan(workers, request).toString()
    return when (val plan = optString("plan")) {
        "direct", "共享内移动" -> msg(R.string.within_share)
        "verify", "逐项回读校验" -> msg(R.string.verify_each)
        "local_move", "本机移动" -> msg(R.string.local_move)
        "local_copy", "本机复制" -> msg(R.string.local_copy)
        else -> {
            val old = plan.substringBefore(" 路 · ", "").toIntOrNull()
            if (old == null) plan else msg(R.string.workers, old) + " · " + plan.substringAfter(" 路 · ")
        }
    }
}

internal fun JSONObject.noteLabel(): String {
    if (!has("detailCount")) return when (val old = optString("note")) {
        "已在同一 SMB 共享内直接移动" -> msg(R.string.moved_directly)
        "移动完成，已核验全部目标文件" -> msg(R.string.verified_move)
        "复制完成，已核验全部目标文件" -> msg(R.string.verified_copy)
        else -> old
    }
    val count = optInt("detailCount")
    return when {
        needsReview() -> msg(R.string.unconfirmed_removals, count)
        optString("operation") == "extract" -> msg(R.string.extracted_count, count)
        optString("operation") == "compress" -> msg(R.string.compressed_count, count)
        optString("plan") == "direct" -> msg(R.string.moved_directly)
        isMove() -> msg(R.string.verified_move)
        else -> msg(R.string.verified_copy)
    }
}
