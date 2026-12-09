package com.v2ray.ang.eye

import android.content.Context
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Промокод и доступ к списку серверов.
 * Приложение шлёт код на скрипт (Google Apps Script). Скрипт проверяет код, сжигает его
 * и выдаёт токен устройства. По токену скрипт отдаёт список серверов.
 * Ссылок на источники и секретов GitHub в приложении нет.
 */
object EyeGate {

    // Сюда вставить URL веб-приложения из Google Apps Script (заканчивается на /exec)
    private const val SCRIPT_URL = "https://script.google.com/macros/s/AKfycbxhFGtZjukin5VvIB8U2m8TmTKI6R141PoT6WETFzyju3iIt3hcecVirqld8EOlV9H0_Q/exec"
    private const val PREFS = "eye_gate"

    fun isUnlocked(context: Context): Boolean =
        prefs(context).getBoolean("ok", false) && prefs(context).getString("tok", null) != null

    /** true — код принят (и сгорел), false — такого кода нет, null — сервер недоступен. */
    fun check(context: Context, input: String): Boolean? {
        val code = input.trim().uppercase()
        if (code.isEmpty()) return false
        val text = get(SCRIPT_URL + "?code=" + URLEncoder.encode(code, "UTF-8")) ?: return null
        return try {
            val j = JSONObject(text)
            val ok = j.optBoolean("ok", false)
            if (ok) {
                prefs(context).edit()
                    .putBoolean("ok", true)
                    .putString("tok", j.optString("token"))
                    .apply()
            }
            ok
        } catch (e: Exception) {
            EyeCoreLog.add(-7, "промокод: ответ не JSON, начало: " + text.take(120).replace("\n", " "))
            null
        }
    }

    /** Источники серверов: основной текст и запасные. null — нет доступа (нет токена) или сервер недоступен. */
    fun sources(context: Context): Pair<String, List<String>>? {
        val tok = prefs(context).getString("tok", null) ?: return null
        val text = get(SCRIPT_URL + "?action=sources&token=" + URLEncoder.encode(tok, "UTF-8")) ?: return null
        return try {
            val j = JSONObject(text)
            if (!j.optBoolean("ok", false)) return null
            val arr = j.optJSONArray("backup")
            val backup = if (arr == null) emptyList() else (0 until arr.length()).map { arr.optString(it) }
            j.optString("main") to backup
        } catch (e: Exception) {
            null
        }
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun get(url: String): String? = try {
        val c = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15000
            readTimeout = 60000
            instanceFollowRedirects = true
        }
        if (c.responseCode !in 200..299) {
            EyeCoreLog.add(-7, "промокод: сервер ответил HTTP ${c.responseCode}")
            null
        } else {
            c.inputStream.bufferedReader().use { it.readText() }
        }
    } catch (e: Exception) {
        EyeCoreLog.add(-7, "промокод: ${e.javaClass.simpleName}: ${e.message}")
        null
    }
}
