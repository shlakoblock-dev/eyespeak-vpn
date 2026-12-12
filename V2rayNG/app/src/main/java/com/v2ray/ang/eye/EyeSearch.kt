package com.v2ray.ang.eye

import android.content.Context
import android.util.Base64
import com.v2ray.ang.core.CoreConfigManager
import com.v2ray.ang.core.CoreNativeManager
import com.v2ray.ang.dto.entities.SubscriptionItem
import com.v2ray.ang.handler.AngConfigManager
import com.v2ray.ang.handler.MmkvManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import kotlin.coroutines.coroutineContext

/**
 * Порт speed.py на Kotlin. Пишет серверы в подписку eyespeak (SUB_ID),
 * пинг считает через реальный Xray core (CoreNativeManager.measureOutboundDelay).
 * Не проверено на телефоне: если что-то падает, смотри строки [WARN]/[FAIL] в оверлее.
 */
object EyeSearch {

    const val SUB_ID = "eyespeak"
    const val SUB_NAME = "eyespeak vpn"
    // основной источник: список, который отдаёт speed.py; без кеша (случайный параметр)
    private const val GIST_URL = "https://gist.githubusercontent.com/shlakoblock-dev/e16553d5c5c959f256cc9423d603e837/raw/sub.txt"

    // резервные источники: только те, что дали живые серверы в анализе speed.py
    private val SOURCES = listOf(
        "https://raw.githubusercontent.com/PizdukMod/PizdukVPN/refs/heads/main/sub",
        "https://raw.githubusercontent.com/s0ulcoil/HavenVPN/refs/heads/main/Haven",
        "https://raw.githubusercontent.com/ALIILAPRO/v2rayNG-Config/main/server.txt",
        "https://raw.githubusercontent.com/ermaozi/get_subscribe/main/subscribe/v2ray.txt"
    )

    /** Сколько серверов пингуем одновременно (и в поиске, и в «пинг всех»). */
    const val PING_PARALLEL = 8

    /** Сколько раз пробуем пинг сервера, прежде чем признать его мёртвым. */
    const val PING_ATTEMPTS = 2
    private const val TCP_TIMEOUT_MS = 2500
    private const val MEASURE_TIMEOUT_MS = 4000L   // один конфиг не держит поиск дольше
    private const val MAX_PING_MS = 2500L
    private const val BATCH = 20
    private const val NEED = 35
    private const val TIME_LIMIT_MS = 120_000L
    private const val TEST_URL = "https://www.gstatic.com/generate_204"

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

    /** Главная функция. Возвращает число найденных серверов. */
    suspend fun run(context: Context, cb: Callback): Int = withContext(Dispatchers.IO) {
        val start = System.currentTimeMillis()
        try {
            CoreNativeManager.initCoreEnv(context)
        } catch (e: Throwable) {
            cb.onLog("[FAIL] initCoreEnv: ${e.message}")
            return@withContext 0
        }

        cb.onLog("[....] Скачиваю список из гиста...")
        cb.onProgress("fetch", 0, 0)
        val gist = fetch(GIST_URL + "?r=" + System.currentTimeMillis())

        // старую выдачу поиска убираем, новый список пишем с нуля
        try {
            MmkvManager.encodeSubscription(SUB_ID, SubscriptionItem(remarks = SUB_NAME, url = ""))
            MmkvManager.removeServerViaSubid(SUB_ID)
        } catch (e: Throwable) {
            cb.onLog("[WARN] очистка подписки: ${e.message}")
        }

        val seen = HashSet<String>()
        var found = 0
        var measured = 0

        // один проход: берём конфиги из текстов, пропускаем уже проверенные, пингуем, пока не наберём NEED
        suspend fun pass(texts: List<String>) {
            val uniq = LinkedHashMap<String, String>()
            texts.sortedBy { it.length }.forEach { t ->
                extract(t).forEach { c ->
                    val k = key(c)
                    if (seen.add(k)) uniq[k] = c
                }
            }
            cb.onLog("[....] Новых конфигов: ${uniq.size}")

            cb.onProgress("tcp", 0, uniq.size)
            val alive = uniq.values.chunked(20).flatMap { chunk ->
                ensureActive() // отмена между пачками: остановка занимает максимум одну пачку
                chunk.map { c -> async { if (portOpen(c)) c else null } }.awaitAll().filterNotNull()
            }
            cb.onLog("[....] Порт открыт: ${alive.size}/${uniq.size}")

            var i = 0
            while (i < alive.size && found < NEED && System.currentTimeMillis() - start < TIME_LIMIT_MS) {
                ensureActive() // отмена (впн, кнопка стоп, назад) сразу останавливает цикл
                val batch = alive.subList(i, minOf(i + BATCH, alive.size))
                i += BATCH
                cb.onProgress("ping", found, alive.size)

                // импорт по одному (он трогает общий storage), замер — параллельно
                val guids = batch.mapNotNull { addProfile(it, cb) }
                val results = guids.map { guid -> async { guid to measureSafe(context, guid) } }.awaitAll()
                measured += results.size

                for ((guid, ms) in results) {
                    if (found < NEED && ms in 1..MAX_PING_MS) {
                        MmkvManager.encodeServerTestDelayMillis(guid, ms)
                        val name = renameProfile(guid)
                        cb.onFound(guid, name, ms)
                        found++
                    } else {
                        try { MmkvManager.removeServer(guid) } catch (_: Throwable) { }
                    }
                }
                cb.onLog("[PING] проверено: $measured, живых: $found")
                cb.onLog("[XRAY] " + XrayMeasure.status(context))
            }
        }

        if (gist.isNotBlank()) {
            pass(listOf(gist))
        } else {
            cb.onLog("[WARN] Гист пуст или недоступен")
        }

        if (found < NEED && System.currentTimeMillis() - start < TIME_LIMIT_MS) {
            cb.onLog("[WARN] В основном списке живых $found из $NEED, проверяю резервные ссылки")
            pass(SOURCES.map { url -> async { fetch(url) } }.awaitAll())
        }

        cb.onLog(if (found > 0) "[ OK ] Найдено: $found" else "[WARN] Живых не нашлось")
        found
    }

    private val BUST_CHARS = ('0'..'9') + ('a'..'z') + ('A'..'Z')

    /** Случайный суффикс из 8 символов (цифры и латиница разного регистра), чтобы обойти кэш GitHub. */
    private fun bust(url: String): String {
        val rnd = (1..8).map { BUST_CHARS.random() }.joinToString("")
        return url + (if (url.contains("?")) "&" else "?") + "_=" + rnd
    }

    /** Загрузка, которую можно прервать: при отмене рвём соединение, а не ждём таймаут. */
    private suspend fun fetch(url: String): String = withContext(Dispatchers.IO) {
        val conn = URL(bust(url)).openConnection() as HttpURLConnection
        conn.connectTimeout = 5000
        conn.readTimeout = 8000
        val handle = coroutineContext[Job]?.invokeOnCompletion { conn.disconnect() }
        try {
            conn.inputStream.bufferedReader().use { it.readText() }
        } catch (e: Exception) {
            ""
        } finally {
            handle?.dispose()
        }
    }

    /**
     * Импорт гиста без проверки: все серверы кладём в подписку как есть, без замера.
     * Возвращает число серверов в подписке после импорта, -1 если гист не скачался.
     */
    suspend fun importAll(context: Context, cb: Callback): Int = withContext(Dispatchers.IO) {
        cb.onLog("[....] Импорт гиста (резерв, без проверки)...")
        val text = fetch(GIST_URL + "?r=" + System.currentTimeMillis())
        if (text.isBlank()) {
            cb.onLog("[FAIL] Гист пуст или недоступен")
            return@withContext -1
        }
        try {
            AngConfigManager.importBatchConfig(text, SUB_ID, true)
        } catch (e: Throwable) {
            cb.onLog("[FAIL] импорт: ${e.message}")
            return@withContext -1
        }
        val n = MmkvManager.decodeServerList(SUB_ID).size
        cb.onLog("[ OK ] Импортировано в список: $n, пингую")
        n
    }

    /** Пинг одного профиля с таймаутом: зависший конфиг не валит поиск. */
    /**
     * PING_ATTEMPTS замеров подряд. Сервер должен ответить на каждый:
     * если хоть один замер сорвался, сервер сразу мёртвый (-1), дальше не пингуем.
     * Итог — средний пинг по всем замерам.
     */
    suspend fun measureSafe(context: Context, guid: String): Long {
        var sum = 0L
        repeat(PING_ATTEMPTS) {
            val ms = withTimeoutOrNull(MEASURE_TIMEOUT_MS) {
                withContext(Dispatchers.IO) { measure(context, guid) }
            } ?: -1L
            if (ms <= 0) return -1L
            sum += ms
        }
        return sum / PING_ATTEMPTS
    }

    fun measure(context: Context, guid: String): Long = try {
        // сначала бинарник xray, как в sub.py; если его нет в сборке — старый замер через ядро
        val viaBinary = XrayMeasure.measure(context, guid)
        if (viaBinary != -2L) viaBinary else {
            val res = CoreConfigManager.getV2rayConfig4Speedtest(context, guid)
            if (!res.status) -1L else CoreNativeManager.measureOutboundDelay(res.content, TEST_URL)
        }
    } catch (e: Throwable) { -1L }

    private fun addProfile(raw: String, cb: Callback): String? = try {
        val before = MmkvManager.decodeServerList(SUB_ID).toSet()
        AngConfigManager.importBatchConfig(raw, SUB_ID, true)
        MmkvManager.decodeServerList(SUB_ID).firstOrNull { it !in before }
    } catch (e: Throwable) {
        cb.onLog("[WARN] импорт не прошёл: ${e.message}")
        null
    }

    /** Переименовываем профиль в "<остаток> • eyespeak vpn". */
    private fun renameProfile(guid: String): String {
        return try {
            val p = MmkvManager.decodeServerConfig(guid) ?: return SUB_NAME
            val base = p.remarks.substringBefore(" • ").ifBlank { "server" }
            p.remarks = "$base • $SUB_NAME"
            MmkvManager.encodeServerConfig(guid, p)
            p.remarks
        } catch (e: Throwable) { SUB_NAME }
    }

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
        return out.filter { c -> BLACKLIST.none { hostOf(c).contains(it) } && !isFake(c) }
    }

    /** Заглушки-рекламы из подписок: «Channel : @...», ссылки на телеграм-каналы в названии. */
    private fun isFake(c: String): Boolean {
        val remark = c.substringAfter("#", "").lowercase()
        return remark.contains("@") || remark.contains("channel") || remark.contains("t.me") || remark.contains("join")
    }

    private fun hostOf(c: String): String {
        if (c.startsWith("vmess://")) return ""
        val noScheme = c.substringAfter("://").substringBefore("#")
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
}
