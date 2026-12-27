package com.flightbox.data

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile

/**
 * Append-only JSONL store for [StatsEvent]s at
 * `<filesDir>/stats/events.jsonl`.
 *
 * Writes are single-writer and serialized in-process; a torn last line
 * left by a crash is truncated back to the previous newline before the
 * next append, and readers skip any malformed line. Reading is a full
 * scan (the log is ~1 MB at 10k events) and makes no assumption that
 * `ts` is monotonic (device clock can be adjusted).
 */
class StatsEventStore(context: Context) {

    private val appContext = context.applicationContext
    private val dir = File(appContext.filesDir, "stats")
    private val file = File(dir, "events.jsonl")
    private val lock = Any()

    fun append(event: StatsEvent) = appendAll(listOf(event))

    fun appendAll(events: List<StatsEvent>) {
        if (events.isEmpty()) return
        synchronized(lock) {
            if (!dir.exists()) dir.mkdirs()
            repairTornTailIfNeeded()
            FileOutputStream(file, true).use { out ->
                for (e in events) {
                    out.write((e.toJson() + "\n").toByteArray(Charsets.UTF_8))
                }
                out.flush()
            }
        }
    }

    /** Full scan; corrupt lines are skipped. */
    fun readAll(): List<StatsEvent> {
        if (!file.exists()) return emptyList()
        val out = ArrayList<StatsEvent>()
        try {
            file.forEachLine(Charsets.UTF_8) { line ->
                val trimmed = line.trim()
                if (trimmed.isNotEmpty()) {
                    StatsEvent.fromJson(trimmed)?.let { out.add(it) }
                }
            }
        } catch (_: Exception) {
            // Keep whatever was parsed before the failure.
        }
        return out
    }

    /** Remove the event log and the legacy SharedPreferences stats file. */
    fun clear() {
        synchronized(lock) {
            if (file.exists()) file.delete()
            appContext.getSharedPreferences(LEGACY_STATS_PREFS, Context.MODE_PRIVATE)
                .edit().clear().apply()
        }
    }

    private fun repairTornTailIfNeeded() {
        if (!file.exists() || file.length() == 0L) return
        try {
            RandomAccessFile(file, "rw").use { raf ->
                val len = raf.length()
                raf.seek(len - 1)
                if (raf.read() == '\n'.code) return
                val buf = ByteArray(4096)
                var cursor = len
                while (cursor > 0L) {
                    val start = maxOf(0L, cursor - buf.size)
                    val n = (cursor - start).toInt()
                    raf.seek(start)
                    raf.readFully(buf, 0, n)
                    for (i in n - 1 downTo 0) {
                        if (buf[i] == '\n'.code.toByte()) {
                            raf.setLength(start + i + 1)
                            return
                        }
                    }
                    cursor = start
                }
                raf.setLength(0L)
            }
        } catch (_: Exception) {
            // If repair fails, leave the file as is; appends still happen.
        }
    }

    private companion object {
        const val LEGACY_STATS_PREFS = "flightbox_stats"
    }
}
