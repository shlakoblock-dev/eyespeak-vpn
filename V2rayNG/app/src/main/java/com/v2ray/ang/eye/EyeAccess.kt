package com.v2ray.ang.eye

import android.content.Context
import android.provider.Settings
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Код подключения: приложение шлёт код и ID устройства на сервер, сервер отдаёт конфиги
 * только если код свободен или закреплён за этим же устройством.
 * Пока ENDPOINT не вписан, работает старый способ (прямой гист), чтобы сборка не ломалась.
 */
object EyeAccess {

    /** Адрес Worker'а, см. worker/README.md. Вставь свой, дописав /connect. */
    private const val ENDPOINT = "https://YOUR-WORKER.workers.dev/connect"
    private const val PREFS = "eye_access"

    class AccessException(val reason: String) : Exception(reason)

    fun saveCode(context: Context, code: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("code", code.trim().uppercase()).apply()
    }

    fun savedCode(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("code", "") ?: ""

    fun deviceId(context: Context): String =
        Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID) ?: "unknown"

    /**
     * Возвращает текст конфигов или кидает AccessException с причиной:
     * NO_CODE, BAD_CODE, USED, UPSTREAM, NETWORK. Возвращает null, если сервер не настроен.
     */
    fun fetchConfigs(context: Context): String? {
        if (ENDPOINT.startsWith("https://YOUR-")) return null
        val code = savedCode(context)
        if (code.isEmpty()) throw AccessException("NO_CODE")
        val body = JSONObject().put("code", code).put("device", deviceId(context)).toString()
        return try {
            val conn = (URL(ENDPOINT).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                connectTimeout = 10000
                readTimeout = 15000
            }
            conn.outputStream.use { it.write(body.toByteArray()) }
            val status = conn.responseCode
            if (status in 200..299) {
                conn.inputStream.bufferedReader().use { it.readText() }
            } else {
                val text = (conn.errorStream?.bufferedReader()?.use { it.readText() }) ?: ""
                val err = try { JSONObject(text).optString("error") } catch (_: Exception) { "" }
                throw AccessException(if (err.isEmpty()) "NETWORK" else err)
            }
        } catch (e: AccessException) {
            throw e
        } catch (e: Exception) {
            throw AccessException("NETWORK")
        }
    }
}
