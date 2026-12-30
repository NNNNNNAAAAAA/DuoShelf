package cn.duoshelf

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File

/** In-process only. Never put file names, URLs or credentials on the Android clipboard. */
internal object FileClipboard {
    var version = 0L
        private set
    var revision = 0L
        private set
    var value: FileClip? = null
        set(value) {
            field = value
            version++
        }
    @Volatile var progress: String? = null
    @Volatile var stopped = false
    fun filesChanged() { revision++ }
}

/** Save just the navigation state. Never persist directory results, file data or secrets. */
internal object WorkspaceState {
    private const val VERSION = 3
    private const val LIMIT = 128 * 1024
    private fun DataOutputStream.place(place: Place) {
        when (place) {
            Place.Home -> writeByte(0)
            Place.NetworkHome -> writeByte(1)
            Place.Transfers -> writeByte(2)
            Place.Favorites -> writeByte(3)
            Place.Bin -> writeByte(4)
            is Place.Device -> { writeByte(5); writeUTF(place.folder.path) }
            is Place.Kind -> { writeByte(6); writeUTF(place.type.name) }
            is Place.Share -> {
                writeByte(7)
                writeUTF(place.id)
                writeUTF(place.share)
                writeUTF(place.path)
            }
        }
    }
    private fun DataInputStream.place(): Place = when (readByte().toInt()) {
        0 -> Place.Home
        1 -> Place.NetworkHome
        2 -> Place.Transfers
        3 -> Place.Favorites
        4 -> Place.Bin
        5 -> Place.Device(File(readUTF()))
        6 -> Place.Kind(Category.valueOf(readUTF()))
        7 -> Place.Share(readUTF(),readUTF(),readUTF())
        else -> error("Unknown location")
    }

    private fun encode(ws: Workspace, levels: Int): ByteArray {
        val bytes = ByteArrayOutputStream()
        val out = DataOutputStream(bytes)
        with(out) {
            writeInt(VERSION)
            writeInt(ws.tabs.size)
            writeInt(ws.tabs.indexOf(ws.current))
            writeInt(ws.tabs.indexOf(ws.pair?.first))
            writeInt(ws.tabs.indexOf(ws.pair?.second))
            for (tab in ws.tabs) {
                place(tab.at)
                writeInt(tab.index)
                writeInt(tab.focusIndex)
                writeBoolean(tab.grid)
                writeUTF(tab.order.name)
                writeBoolean(tab.reverse)
                writeUTF(tab.query.take(512))
                writeBoolean(tab.searching)
                val history = tab.history.takeLast(levels)
                writeInt(history.size)
                for (prev in history) {
                    place(prev.at)
                    writeInt(prev.index)
                    writeUTF(prev.query.take(512))
                    writeInt(prev.focus)
                }
                check(bytes.size() <= LIMIT)
            }
            flush()
        }
        return bytes.toByteArray()
    }
    fun save(ws: Workspace): ByteArray? = runCatching { encode(ws, 20) }
        .recoverCatching { encode(ws, 0) }.getOrNull()

    fun restore(data: ByteArray?, sorts: SortPreferences = SortPreferences()): Workspace? = runCatching {
        if (data == null || data.size > LIMIT) return null
        val ws = Workspace(sorts)
        DataInputStream(ByteArrayInputStream(data)).use { input ->
            with(input) {
                val version = readInt()
                require(version in 1..VERSION)
                val n = readInt()
                require(n in 1..data.size / 12)
                val current = readInt()
                val a = readInt()
                val b = readInt()
                ws.tabs.clear()
                repeat(n) {
                    val tab = Tab(place(), sorts)
                    tab.index = readInt().coerceAtLeast(0)
                    tab.focusIndex = readInt().coerceAtLeast(0)
                    tab.grid = readBoolean()
                    // Versions 1 and 3 store just the visible sort. Version 2 additionally
                    // stored the recent list next to the old global setting. Never persist
                    // these restored choices over a folder preference from another window.
                    tab.sorting = SortChoice(Order.valueOf(readUTF()), readBoolean())
                    if (version == 2) {
                        val recent = SortChoice(Order.valueOf(readUTF()), readBoolean())
                        if (tab.at == Place.Kind(Category.RECENT)) tab.sorting = recent
                    }
                    tab.query = readUTF()
                    tab.searching = readBoolean()
                    val count = readInt()
                    require(count in 0..20)
                    repeat(count) {
                        tab.history.addLast(Previous(place(), readInt().coerceAtLeast(0), readUTF(), readInt().coerceAtLeast(0)))
                    }
                    ws.tabs.add(tab)
                }
                ws.current = ws.tabs[current]
                if (a != b && current in listOf(a,b)) ws.pair = ws.tabs[a] to ws.tabs[b]
                check(read() == -1)
            }
        }
        ws
    }.getOrNull()
}
