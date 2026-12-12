package com.v2ray.ang.eye

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Учёт времени под VPN. Сессия открывается, когда поднимается ядро, и закрывается, когда оно гаснет,
 * независимо от того, открыт ли интерфейс. Поэтому время считается за всё время работы туннеля.
 */
object EyeStats {
    private const val FILE = "eye_stats.json"      // закрытые сессии: [{s, e, c}]
    private const val OPEN = "eye_session_open.json" // текущая сессия: {s, c}

    /** Начало сессии. remarks вида «🇩🇪 DE • eyespeak vpn», страна берётся из первых двух заглавных букв. */
    @Synchronized
    fun start(dir: File, remarks: String) {
        try {
            val c = Regex("[A-Z]{2}").find(remarks.substringBefore(" • "))?.value ?: "??"
            File(dir, OPEN).writeText(JSONObject().put("s", System.currentTimeMillis()).put("c", c).toString())
        } catch (_: Exception) { }
    }

    /** Конец сессии: переносит открытую сессию в закрытые. Без открытой ничего не делает. */
    @Synchronized
    fun end(dir: File) {
        try {
            val open = File(dir, OPEN)
            if (!open.exists()) return
            val o = JSONObject(open.readText())
            val s = o.getLong("s")
            val e = System.currentTimeMillis()
            open.delete()
            if (e - s > 2000) {
                val arr = JSONArray(readClosed(dir))
                arr.put(JSONObject().put("s", s).put("e", e).put("c", o.getString("c")))
                File(dir, FILE).writeText(arr.toString())
            }
        } catch (_: Exception) { }
    }

    /** Закрытые сессии плюс текущая (с концом «сейчас») одним JSON-массивом. */
    @Synchronized
    fun read(dir: File): String {
        val arr = try { JSONArray(readClosed(dir)) } catch (_: Exception) { JSONArray() }
        try {
            val open = File(dir, OPEN)
            if (open.exists()) {
                val o = JSONObject(open.readText())
                arr.put(JSONObject().put("s", o.getLong("s")).put("e", System.currentTimeMillis()).put("c", o.getString("c")))
            }
        } catch (_: Exception) { }
        return arr.toString()
    }

    private fun readClosed(dir: File): String {
        val f = File(dir, FILE)
        return if (f.exists()) f.readText() else "[]"
    }
}
