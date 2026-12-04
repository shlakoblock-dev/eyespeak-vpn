package com.v2ray.ang.eye

import android.content.Context
import com.v2ray.ang.core.CoreConfigManager
import com.v2ray.ang.util.LogUtil
import com.v2ray.ang.AppConfig
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger

/**
 * Замер как в sub.py: запускаем настоящий бинарник xray (libxray.so из nativeLibraryDir),
 * поднимаем SOCKS на своём порту, качаем через него gstatic и засекаем время.
 * Если бинарника нет (например, не та ABI) — возвращаем -2, и вызывающий код откатывается на ядро.
 */
object XrayMeasure {

    private const val TEST = "https://www.gstatic.com/generate_204"
    private const val START_WAIT_MS = 3000L
    private const val TIMEOUT_MS = 4000
    private val nextPort = AtomicInteger(0)
    @Volatile private var lastError = "-"
    @Volatile private var lastOk = "-"

    /** Строка для оверлея: есть ли бинарник, последний успех и последняя ошибка. */
    fun status(context: Context): String =
        "bin=" + (if (available(context)) "yes" else "no") + " ok=" + lastOk + " err=" + lastError

    fun available(context: Context): Boolean =
        File(context.applicationInfo.nativeLibraryDir, "libxray.so").canExecute()

    fun measure(context: Context, guid: String): Long {
        val bin = File(context.applicationInfo.nativeLibraryDir, "libxray.so")
        if (!bin.canExecute()) return -2L
        val port = 21000 + (nextPort.getAndIncrement() % 2000)
        val cfgFile = File(context.filesDir, "xr_$port.json")
        var proc: Process? = null
        return try {
            val res = CoreConfigManager.getV2rayConfig4Speedtest(context, guid)
            if (!res.status) { lastError = "config"; return -1L }
            val json = JSONObject(res.content)
            // в speedtest-конфиге инбаундов нет (их вычищает postProcessForSpeedtest), добавляем свой SOCKS
            val inbounds = json.optJSONArray("inbounds") ?: org.json.JSONArray().also { json.put("inbounds", it) }
            if (inbounds.length() == 0) {
                inbounds.put(JSONObject()
                    .put("listen", "127.0.0.1")
                    .put("port", port)
                    .put("protocol", "socks")
                    .put("settings", JSONObject().put("udp", false)))
            } else {
                inbounds.getJSONObject(0).put("port", port)
            }
            cfgFile.writeText(json.toString())

            proc = ProcessBuilder(bin.absolutePath, "run", "-c", cfgFile.absolutePath)
                .redirectErrorStream(true)
                .start()
            // дождаться, пока SOCKS поднимется
            val until = System.currentTimeMillis() + START_WAIT_MS
            while (!portOpen(port)) {
                if (System.currentTimeMillis() > until || !proc.isAlive) {
                    lastError = "no socks: " + (if (proc.isAlive) "timeout" else "exit " + proc.exitValue())
                    return -1L
                }
                Thread.sleep(100)
            }
            val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", port))
            val t0 = System.currentTimeMillis()
            val conn = URL(TEST).openConnection(proxy) as HttpURLConnection
            conn.connectTimeout = TIMEOUT_MS
            conn.readTimeout = TIMEOUT_MS
            conn.instanceFollowRedirects = false
            val code = conn.responseCode
            conn.disconnect()
            if (code == 204 || code == 200) {
                lastOk = "yes"
                System.currentTimeMillis() - t0
            } else {
                lastError = "http " + code
                -1L
            }
        } catch (e: Exception) {
            lastError = (e.javaClass.simpleName + ": " + (e.message ?: "")).take(80)
            LogUtil.e(AppConfig.TAG, "eye xray measure failed: ${e.message}", e)
            -1L
        } finally {
            proc?.destroy()
            cfgFile.delete()
        }
    }

    private fun portOpen(port: Int): Boolean = try {
        Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 200); true }
    } catch (e: Exception) { false }
}
