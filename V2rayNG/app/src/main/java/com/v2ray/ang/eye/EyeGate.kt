package com.v2ray.ang.eye

import android.content.Context
import java.net.HttpURLConnection
import java.net.URL

/**
 * Промокод: приложение сверяет введённый код со списком в гисте codes.txt (по одному коду в строке).
 * Если код найден, запоминаем, что доступ открыт, и больше не спрашиваем.
 */
object EyeGate {

    private const val CODES_URL = "https://gist.githubusercontent.com/shlakoblock-dev/e16553d5c5c959f256cc9423d603e837/raw/codes.txt"
    private const val PREFS = "eye_gate"

    fun isUnlocked(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("ok", false)

    /** true — код есть в гисте (запоминаем), false — такого кода нет, null — гист недоступен. */
    fun check(context: Context, input: String): Boolean? {
        val code = input.trim().uppercase()
        if (code.isEmpty()) return false
        val text = try {
            val c = (URL(CODES_URL + "?r=" + System.currentTimeMillis()).openConnection() as HttpURLConnection).apply {
                connectTimeout = 10000
                readTimeout = 10000
            }
            if (c.responseCode !in 200..299) return null
            c.inputStream.bufferedReader().use { it.readText() }
        } catch (e: Exception) {
            return null
        }
        val ok = text.lines().any { it.trim().uppercase() == code }
        if (ok) context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("ok", true).apply()
        return ok
    }
}
