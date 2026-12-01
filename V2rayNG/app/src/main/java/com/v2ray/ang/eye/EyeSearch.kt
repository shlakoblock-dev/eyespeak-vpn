package com.v2ray.ang.eye

import android.content.Context
import android.util.Base64
import com.v2ray.ang.core.CoreConfigManager
import com.v2ray.ang.core.CoreNativeManager
import com.v2ray.ang.dto.entities.SubscriptionItem
import com.v2ray.ang.handler.AngConfigManager
import com.v2ray.ang.handler.MmkvManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL

/**
 * Порт speed.py на Kotlin. Пишет серверы в подписку eyespeak (SUB_ID),
 * пинг считает через реальный Xray core (CoreNativeManager.measureOutboundDelay).
 *
 * Имена классов сверены по исходникам v2rayNG (handler/, dto/entities/, core/).
 * На телефоне НЕ проверено: если сборка упадёт, пришли лог.
 */
object EyeSearch {

    const val SUB_ID = "eyespeak"
    const val SUB_NAME = "eyespeak vpn"

    private const val TCP_TIMEOUT_MS = 1500
    private const val MAX_PING_MS = 2000L
    private const val BATCH = 30
    private const val NEED = 35
    private const val TIME_LIMIT_MS = 120_000L
    private const val TEST_URL = "https://www.gstatic.com/generate_204"

    // мёртвые источники из speed.py (404)
    private val SOURCES = listOf(
        "https://raw.githubusercontent.com/PizdukVPN/PizdukVPN/main/vless.txt",
        "https://raw.githubusercontent.com/AetrisVPN/AetrisVPN-black-list/main/vless.txt",
        "https://raw.githubusercontent.com/HavenVPN/HavenVPN/main/vless.txt",
        "https://raw.githubusercontent.com/korol-vpn/korol/main/vless.txt",
        "https://raw.githubusercontent.com/Buffetbarko/whitelist/main/xray.txt",
        "https://raw.githubusercontent.com/mahdibland/V2RayAggregator/master/sub/splitted/vmess.txt",
        "https://raw.githubusercontent.com/mahdibland/V2RayAggregator/master/sub/splitted/vless.txt",
        "https://raw.githubusercontent.com/mahdibland/V2RayAggregator/master/sub/splitted/trojan.txt",
        "https://raw.githubusercontent.com/mahdibland/V2RayAggregator/master/sub/splitted/shadowsocks.txt"
    )

    private val BLACKLIST = listOf(
        "cloudflare", "chatgpt", "openai", "google", "googleapis",
        "microsoft", "amazon", "aws", "cdn"
    )

    private val PROTO_RE = Regex("""(?:vmess|vless|trojan|ss)://[^\s"<>]+""")

    interface Callback {
        fun onLog(line: String)
        fun onProgress(phase: String, found: Int, total: Int)
        fun onFound(guid: String, name: String, pingMs: Long)
    }

    /** Главная функция. Возвращает число найденных серверов. Вызывать из корутины IO. */
    suspend fun run(context: Context, cb: Callback): Int = withContext(Dispatchers.IO) {
        val start = System.currentTimeMillis()
        CoreNativeManager.initCoreEnv(context)

        cb.onLog("[....] Скачиваю источники...")
        cb.onProgress("fetch", 0, 0)
        val texts = SOURCES.map { url -> async { fetch(url) } }.awaitAll()

        // дедупликация: прошлые/мелкие первыми, как в Python
        val uniq = LinkedHashMap<String, String>()
        texts.sortedBy { it.length }.forEach { t ->
            extract(t).forEach { c -> uniq.putIfAbsent(key(c), c) }
        }
        cb.onLog("[....] Уникальных конфигов: ${uniq.size}")

        // старые записи подписки удаляем, чтобы список был свежим
        MmkvManager.encodeSubscription(SUB_ID, SubscriptionItem(remarks = SUB_NAME, url = ""))
        MmkvManager.removeServerViaSubid(SUB_ID)

        // TCP-фильтр параллельно
        cb.onProgress("tcp", 0, uniq.size)
        val alive = uniq.values.chunked(100).flatMap { chunk ->
            chunk.map { c -> async { if (portOpen(c)) c else null } }.awaitAll().filterNotNull()
        }
        cb.onLog("[....] Порт открыт: ${alive.size}/${uniq.size}")

        // реальный пинг батчами, пока не наберём NEED или не выйдет время
        var found = 0
        var i = 0
        while (i < alive.size && found < NEED && System.currentTimeMillis() - start < TIME_LIMIT_MS) {
            val batch = alive.subList(i, minOf(i + BATCH, alive.size))
            i += BATCH
            cb.onLog("[PING] батч, живых: $found")
            cb.onProgress("ping", found, alive.size)
            for (raw in batch) {
                if (found >= NEED) break
                val guid = addProfile(raw) ?: continue
                val ms = measure(context, guid)
                if (ms in 1..MAX_PING_MS) {
                    MmkvManager.encodeServerTestDelayMillis(guid, ms)
                    val name = MmkvManager.decodeServerConfig(guid)?.remarks ?: SUB_NAME
                    cb.onFound(guid, name, ms)
                    found++
                } else {
                    MmkvManager.removeServer(guid)
                }
            }
        }
        cb.onLog(if (found > 0) "[ OK ] Найдено: $found" else "[WARN] Живых не нашлось")
        found
    }

    /** Пинг одного уже импортированного профиля (для кнопки ping_all). */
    fun measure(context: Context, guid: String): Long = try {
        val res = CoreConfigManager.getV2rayConfig4Speedtest(context, guid)
        if (!res.status) -1L else CoreNativeManager.measureOutboundDelay(res.content, TEST_URL)
    } catch (e: Exception) { -1L }

    private fun addProfile(raw: String): String? = try {
        val before = MmkvManager.decodeServerList(SUB_ID).toSet()
        AngConfigManager.importBatchConfig(raw, SUB_ID, true)
        MmkvManager.decodeServerList(SUB_ID).firstOrNull { it !in before }
    } catch (e: Exception) { null }

    private fun key(c: String) = if (c.lowercase().startsWith("vmess://")) c else c.substringBefore("#")

    private fun extract(text: String): List<String> {
        val out = mutableListOf<String>()
        PROTO_RE.findAll(text).forEach { out.add(it.value.trim()) }
        text.lines().forEach { line ->
            if (PROTO_RE.containsMatchIn(line)) return@forEach
            try {
                val dec = String(Base64.decode(line.trim(), Base64.DEFAULT))
                PROTO_RE.findAll(dec).forEach { out.add(it.value.trim()) }
            } catch (_: Exception) { }
        }
        return out.filter { c -> !BLACKLIST.any { hostOf(c).contains(it) } }
    }

    private fun hostOf(c: String): String {
        val noScheme = c.substringAfter("://").substringBefore("#")
        if (c.startsWith("vmess://")) return "" // хост внутри base64, не разбираем тут
        val at = noScheme.lastIndexOf('@')
        return (if (at >= 0) noScheme.substring(at + 1) else noScheme).substringBefore("?").substringBeforeLast(":")
    }

    private fun portOpen(c: String): Boolean {
        if (c.startsWith("vmess://")) return true // порт внутри json, проверит пинг
        return try {
            val hp = c.substringAfter("://").substringBefore("#").substringAfterLast("@").substringBefore("?")
            val host = hp.substringBeforeLast(":")
            val port = hp.substringAfterLast(":").toIntOrNull() ?: return false
            Socket().use { s -> s.connect(InetSocketAddress(host, port), TCP_TIMEOUT_MS); true }
        } catch (e: Exception) { false }
    }

    private fun fetch(url: String): String = try {
        URL(url).openConnection().apply { connectTimeout = 5000; readTimeout = 8000 }
            .getInputStream().bufferedReader().use { it.readText() }
    } catch (e: Exception) { "" }
}