package com.subtrans.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** ประวัติคำแปล เก็บเป็นไฟล์ JSON ในเครื่อง (สูงสุด 500 รายการล่าสุด) */
object HistoryStore {

    data class Entry(val time: Long, val source: String, val thai: String)

    private const val FILE = "history.json"
    private const val MAX = 500
    private var cache: MutableList<Entry>? = null

    private fun file(ctx: Context) = File(ctx.filesDir, FILE)

    @Synchronized
    fun load(ctx: Context): List<Entry> = ensure(ctx).toList()

    @Synchronized
    fun add(ctx: Context, source: String, thai: String) {
        val list = ensure(ctx)
        if (list.isNotEmpty() && list.last().source == source) return
        list.add(Entry(System.currentTimeMillis(), source, thai))
        while (list.size > MAX) list.removeAt(0)
        save(ctx, list)
    }

    @Synchronized
    fun update(ctx: Context, time: Long, newThai: String) {
        val list = ensure(ctx)
        val idx = list.indexOfFirst { it.time == time }
        if (idx >= 0) {
            list[idx] = list[idx].copy(thai = newThai)
            save(ctx, list)
        }
    }

    @Synchronized
    fun clear(ctx: Context) {
        ensure(ctx).clear()
        file(ctx).delete()
    }

    private fun ensure(ctx: Context): MutableList<Entry> {
        cache?.let { return it }
        val list = mutableListOf<Entry>()
        runCatching {
            val f = file(ctx)
            if (f.exists()) {
                val arr = JSONArray(f.readText())
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    list.add(Entry(o.getLong("t"), o.getString("s"), o.getString("th")))
                }
            }
        }
        cache = list
        return list
    }

    private fun save(ctx: Context, list: List<Entry>) {
        runCatching {
            val arr = JSONArray()
            list.forEach { arr.put(JSONObject().put("t", it.time).put("s", it.source).put("th", it.thai)) }
            val tmp = File(ctx.filesDir, "$FILE.tmp")
            tmp.writeText(arr.toString())
            tmp.renameTo(file(ctx))
        }
    }

    /** แปลงประวัติเป็นข้อความ .txt */
    fun formatTxt(entries: List<Entry>): String = buildString {
        entries.forEach { e ->
            val time = android.text.format.DateFormat.format("yyyy-MM-dd HH:mm:ss", e.time)
            append("[$time]\n")
            append(e.source).append('\n')
            append(e.thai).append("\n\n")
        }
    }

    /** แปลงประวัติเป็นไฟล์ซับ .srt (อิงเวลาบันทึกจริง) */
    fun formatSrt(entries: List<Entry>): String {
        if (entries.isEmpty()) return ""
        val base = entries.first().time
        return buildString {
            entries.forEachIndexed { idx, e ->
                val startMs = (e.time - base).coerceAtLeast(0L)
                val nextMs = entries.getOrNull(idx + 1)?.let { it.time - base } ?: (startMs + 3000L)
                val endMs = nextMs.coerceIn(startMs + 1000L, startMs + 5000L)
                append(idx + 1).append('\n')
                append(srtTime(startMs)).append(" --> ").append(srtTime(endMs)).append('\n')
                append(e.thai).append("\n\n")
            }
        }
    }

    private fun srtTime(ms: Long): String {
        val h = ms / 3_600_000
        val m = (ms % 3_600_000) / 60_000
        val s = (ms % 60_000) / 1000
        val r = ms % 1000
        return String.format("%02d:%02d:%02d,%03d", h, m, s, r)
    }
}
