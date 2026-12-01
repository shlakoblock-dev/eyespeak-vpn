package com.v2ray.ang

import android.content.Context
import android.util.Base64
import android.util.Log
import com.v2ray.ang.dto.ServerConfig
import com.v2ray.ang.dto.SubscriptionItem
import com.v2ray.ang.util.AngConfigManager
import com.v2ray.ang.util.MmkvManager
import com.v2ray.ang.util.Utils
import kotlinx.coroutines.*
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * EyeSearch — порт speed.py для Android.
 * Ищет живые VPN-серверы из публичных GitHub-источников,
 * проверяет TCP-порт, потом реальный пинг через Xray core,
 * сортирует по пингу и кладёт в подписку "eyespeak vpn".
 *
 * ⚠️  Kotlin не компилировался в sandbox — возможны опечатки.
 *     Если Android Studio ругается, посмотри на импорты и типы.
 */
object EyeSearch {

    // ─── настройки (аналог speed.py) ────────────────────────────────────
    private const val TIMEOUT_MS   = 1500L   // TCP соединение
    private const val PING_TIMEOUT = 2000L   // реальный пинг
    private const val MAX_PING_MS  = 2000
    private const val BATCH_SIZE   = 30      // конфигов за один замер
    private const val FIRST        = 10      // опубликовать первые N
    private const val NEED         = 35      // столько нашли — стоп
    private const val TIME_LIMIT   = 120_000L // мс (2 минуты)
    private const val SUB_NAME     = "eyespeak vpn"
    private const val SUB_ID       = ""      // используем пустую строку — системная подписка

    // флаги стран для первых двух букв кода
    private val FLAG = mapOf(
        "RU" to "🇷🇺","DE" to "🇩🇪","NL" to "🇳🇱","FR" to "🇫🇷","GB" to "🇬🇧",
        "US" to "🇺🇸","JP" to "🇯🇵","KR" to "🇰🇷","SG" to "🇸🇬","HK" to "🇭🇰",
        "CN" to "🇨🇳","TR" to "🇹🇷","IR" to "🇮🇷","UA" to "🇺🇦","PL" to "🇵🇱",
        "SE" to "🇸🇪","NO" to "🇳🇴","FI" to "🇫🇮","CA" to "🇨🇦","AU" to "🇦🇺",
        "BR" to "🇧🇷","IN" to "🇮🇳","IT" to "🇮🇹","ES" to "🇪🇸","AT" to "🇦🇹"
    )

    // источники (мертвые из speed.py убраны)
    private val SOURCES = listOf(
        "https://raw.githubusercontent.com/PizdukVPN/PizdukVPN/main/vless.txt",
        "https://raw.githubusercontent.com/AetrisVPN/AetrisVPN-black-list/main/vless.txt",
        "https://raw.githubusercontent.com/HavenVPN/HavenVPN/main/vless.txt",
        "https://raw.githubusercontent.com/korol-vpn/korol/main/vless.txt",
        "https://raw.githubusercontent.com/Buffetbarko/whitelist/main/xray.txt",
        "https://raw.githubusercontent.com/mahdibland/V2RayAggregator/master/sub/splitted/vmess.txt",
        "https://raw.githubusercontent.com/mahdibland/V2RayAggregator/master/sub/splitted/vless.txt",
        "https://raw.githubusercontent.com/mahdibland/V2RayAggregator/master/sub/splitted/trojan.txt",
        "https://raw.githubusercontent.com/mahdibland/V2RayAggregator/master/sub/splitted/shadowsocks.txt",
        "https://raw.githubusercontent.com/NiREvil/vless/main/sub/sni.txt",
        "https://raw.githubusercontent.com/Ramin-Hossain-rakib/server/main/server.txt"
    )

    // хосты-пустышки (CDN и т.п.) — одинаково с Python
    private val BLACKLIST = setOf(
        "cloudflare.com","chatgpt.com","openai.com","google.com","googleapis.com",
        "microsoft.com","amazon.com","aws.com","cdn77.com","fastly.com","akamai.com"
    )

    // ─── кэш TCP (host:port → живой?) чтобы не проверять повторно ───────
    private val portCache = ConcurrentHashMap<String, Boolean>()

    // ─── интерфейс для прогресса → MainActivity отправляет в JS ─────────
    interface Callback {
        fun onLog(line: String)         // строчка консоли
        fun onProgress(phase: String, found: Int, total: Int)
        fun onServerFound(id: String, name: String, pingMs: Int)
        fun onDone(servers: List<FoundServer>)
    }

    data class FoundServer(val config: String, val ping: Int, val name: String)

    // ─── публичный вход ───────────────────────────────────────────────────
    fun search(context: Context, cb: Callback) {
        CoroutineScope(Dispatchers.IO).launch {
            try { run(context, cb) }
            catch (e: CancellationException) { cb.onLog("[INFO] Поиск отменён") }
            catch (e: Exception) { cb.onLog("[FAIL] ${e.message}"); cb.onDone(emptyList()) }
        }
    }

    // ─── основной пайплайн ───────────────────────────────────────────────
    private suspend fun run(context: Context, cb: Callback) = withContext(Dispatchers.IO) {
        val start = System.currentTimeMillis()
        cb.onLog("[....] Скачиваю источники...")
        cb.onProgress("fetch", 0, 0)

        // 1. Параллельно качаем все источники
        val rawConfigs = SOURCES.map { url ->
            async { fetchText(url) }
        }.awaitAll()
            .joinToString("\n")

        // 2. Извлекаем и дедуплицируем конфиги (аналог extract_configs + ключ)
        val all = extractConfigs(rawConfigs)
        cb.onLog("[....] Уникальных конфигов: ${all.size}")
        cb.onProgress("parse", 0, all.size)

        // 3. TCP pre-check параллельно (до BATCH_SIZE * 10 воркеров)
        cb.onLog("[....] TCP проверка портов...")
        val portOk = all.entries.map { (k, raw) ->
            async {
                val info = parseConfig(raw) ?: return@async null
                if (info.host.isBlank()) return@async null
                val key = "${info.host}:${info.port}"
                val alive = portCache.getOrPut(key) { tcpCheck(info.host, info.port) }
                if (alive) Pair(k, raw) else null
            }
        }.awaitAll().filterNotNull()

        cb.onLog("[....] Порт открыт: ${portOk.size}/${all.size}")
        cb.onProgress("tcp", 0, portOk.size)

        // 4. Реальный пинг через Xray core батчами
        val good = mutableListOf<FoundServer>()
        val deadline = start + TIME_LIMIT
        val total = portOk.size
        val idx = AtomicInteger(0)

        for (i in portOk.indices step BATCH_SIZE) {
            if (good.size >= NEED || System.currentTimeMillis() > deadline) break
            val batch = portOk.subList(i, minOf(i + BATCH_SIZE, portOk.size))
            cb.onProgress("ping", good.size, total)
            cb.onLog("[PING] Батч ${i/BATCH_SIZE + 1} | живых: ${good.size} | осталось ${(deadline - System.currentTimeMillis())/1000}с")

            // пингуем батч параллельно
            val results = batch.map { (_, raw) ->
                async {
                    val info = parseConfig(raw) ?: return@async null
                    // импортируем конфиг временно для замера
                    val guid = importTempConfig(context, raw) ?: return@async null
                    val ms = pingConfig(context, guid)
                    removeTempConfig(context, guid)
                    if (ms in 1..MAX_PING_MS) Pair(raw, ms) else null
                }
            }.awaitAll().filterNotNull()

            for ((raw, ms) in results) {
                val info = parseConfig(raw) ?: continue
                val flag = FLAG[info.country] ?: "🌐"
                val name = "$flag ${info.country} • $SUB_NAME"
                good.add(FoundServer(raw, ms, name))
                cb.onServerFound("s_${good.size}", name, ms)
            }

            good.sortBy { it.ping }
        }

        // 5. Сохраняем лучшие в подписку "eyespeak vpn"
        if (good.isNotEmpty()) {
            saveToSubscription(context, good.take(NEED))
            cb.onLog("[ OK ] Найдено: ${good.size} серверов")
        } else {
            cb.onLog("[WARN] Живых не нашлось")
        }

        cb.onDone(good.take(NEED))
    }

    // ─── парсинг одного конфига → хост, порт, страна ─────────────────────
    data class ConfigInfo(val host: String, val port: Int, val country: String)

    private fun parseConfig(raw: String): ConfigInfo? = try {
        when {
            raw.startsWith("vmess://") -> {
                val json = JSONObject(String(Base64.decode(
                    raw.removePrefix("vmess://").substringBefore("#").trim(), Base64.DEFAULT)))
                val host = json.optString("add", "")
                val port = json.optString("port", "0").toIntOrNull() ?: 0
                val country = host.take(2).uppercase().let { if (it.matches(Regex("[A-Z]{2}")) && it in FLAG) it else "??" }
                ConfigInfo(host, port, country)
            }
            raw.startsWith("vless://") || raw.startsWith("trojan://") -> {
                val noScheme = raw.substringAfter("://").substringBefore("#")
                val atIdx = noScheme.lastIndexOf('@')
                val hostPort = if (atIdx >= 0) noScheme.substring(atIdx + 1) else noScheme
                val (host, portStr) = splitHostPort(hostPort)
                val port = portStr.toIntOrNull() ?: 443
                ConfigInfo(host, port, "??")
            }
            raw.startsWith("ss://") -> {
                val noScheme = raw.substringAfter("@").substringBefore("#")
                val (host, portStr) = splitHostPort(noScheme)
                ConfigInfo(host, portStr.toIntOrNull() ?: 8388, "??")
            }
            else -> null
        }
    } catch (e: Exception) { null }

    private fun splitHostPort(s: String): Pair<String, String> {
        val lastColon = s.lastIndexOf(':')
        return if (lastColon < 0) Pair(s, "443")
        else Pair(s.substring(0, lastColon), s.substring(lastColon + 1))
    }

    // ─── extract_configs: regex + base64 fallback (как в Python) ─────────
    private val PROTO_RE = Regex("""(?:vmess|vless|trojan|ss)://[^\s"<>]+""")
    private fun configKey(c: String) =
        if (c.lowercase().startsWith("vmess://")) c else c.substringBefore("#")

    private fun extractConfigs(text: String): Map<String, String> {
        val found = mutableMapOf<String, String>()
        // прямые ссылки
        PROTO_RE.findAll(text).forEach { m ->
            val c = m.value.trim()
            if (!isBlacklisted(c)) found.putIfAbsent(configKey(c), c)
        }
        // base64-блоки (каждая строка)
        text.lines().forEach { line ->
            if (PROTO_RE.containsMatchIn(line)) return@forEach  // уже нашли
            try {
                val decoded = String(Base64.decode(line.trim(), Base64.DEFAULT))
                PROTO_RE.findAll(decoded).forEach { m ->
                    val c = m.value.trim()
                    if (!isBlacklisted(c)) found.putIfAbsent(configKey(c), c)
                }
            } catch (_: Exception) {}
        }
        return found
    }

    private fun isBlacklisted(config: String): Boolean {
        val info = parseConfig(config) ?: return false
        return BLACKLIST.any { bl -> info.host.endsWith(bl) }
    }

    // ─── сеть ─────────────────────────────────────────────────────────────
    private fun fetchText(url: String): String = try {
        URL(url).openConnection().also { it.connectTimeout = 5000; it.readTimeout = 8000 }
            .inputStream.bufferedReader().readText()
    } catch (e: Exception) { "" }

    private fun tcpCheck(host: String, port: Int): Boolean = try {
        Socket().use { s ->
            s.connect(InetSocketAddress(host, port), TIMEOUT_MS.toInt())
            true
        }
    } catch (e: Exception) { false }

    // ─── временный импорт конфига для замера пинга ────────────────────────
    private fun importTempConfig(context: Context, raw: String): String? = try {
        // importBatchConfig возвращает список GUID-ов добавленных профилей
        val guids = AngConfigManager.importBatchConfig(raw, SUB_ID, false)
        guids?.firstOrNull()
    } catch (e: Exception) { null }

    private fun removeTempConfig(context: Context, guid: String) {
        try { MmkvManager.removeServerViaSubid(guid) } catch (_: Exception) {}
    }

    // ─── реальный пинг через Xray ─────────────────────────────────────────
    private fun pingConfig(context: Context, guid: String): Int = try {
        val configJson = CoreConfigManager.getV2rayConfig4Speedtest(context, guid) ?: return -1
        val testUrl = "https://www.gstatic.com/generate_204"
        CoreNativeManager.measureOutboundDelay(configJson, testUrl).toInt()
    } catch (e: Exception) { -1 }

    // ─── сохранение результатов в подписку ───────────────────────────────
    private fun saveToSubscription(context: Context, servers: List<FoundServer>) {
        // очищаем старые серверы этой подписки
        MmkvManager.removeServerViaSubid(SUB_ID)

        // добавляем свежие, переименовывая
        val configs = servers.joinToString("\n") { s ->
            renameConfig(s.config, s.name)
        }
        AngConfigManager.importBatchConfig(configs, SUB_ID, false)

        // сохраняем пинг для каждого (чтобы v2rayNG показывал его в своём UI)
        val list = MmkvManager.decodeAllServerList()
        servers.forEachIndexed { i, s ->
            if (i < list.size) {
                MmkvManager.encodeServerTestDelayMillis(list[i], s.ping)
            }
        }
    }

    // переименовываем #fragment конфига
    private fun renameConfig(raw: String, newName: String): String {
        val base = raw.substringBefore("#")
        return "$base#${newName.replace(" ", "%20")}"
    }
}
