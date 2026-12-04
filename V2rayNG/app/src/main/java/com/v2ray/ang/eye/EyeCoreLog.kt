package com.v2ray.ang.eye

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Последние строки, которые ядро Xray отдаёт через onEmitStatus. Видны в логе впн в приложении. */
object EyeCoreLog {

    private const val MAX = 300
    private val lines = ArrayDeque<String>()
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    @Synchronized
    fun add(status: Long, msg: String?) {
        val text = msg?.trim().orEmpty()
        if (text.isEmpty()) return
        lines.addLast("${fmt.format(Date())} core[$status] $text")
        while (lines.size > MAX) lines.removeFirst()
    }

    @Synchronized
    fun dump(): List<String> = lines.toList()
}
