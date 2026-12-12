package com.v2ray.ang.eye

import android.annotation.SuppressLint
import android.content.Intent
import android.net.VpnService
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import com.v2ray.ang.AppConfig
import com.v2ray.ang.core.CoreNativeManager
import com.v2ray.ang.core.LauncherManager
import com.v2ray.ang.util.LogUtil
import com.v2ray.ang.dto.UrlContentRequest
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.util.HttpUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Экран eyespeak: WebView с index.html из assets. Стоковый MainActivity не трогаем. */
class EyeActivity : ComponentActivity() {

    private lateinit var web: WebView
    private var pingJob: kotlinx.coroutines.Job? = null
    private var searchJob: kotlinx.coroutines.Job? = null
    @Volatile private var searching = false

    private val vpnLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { r ->
        if (r.resultCode == RESULT_OK) startTunnel() else js("onVpnDenied()")
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        EyeUpdate.cleanup(this) // скачанный apk после перезапуска уже не нужен
        // geo-файлы из APK в папку ядра, без них ядро не стартует; копирование в фоне, это ~27 МБ
        Thread { EyeGeo.copyFromAssets(applicationContext) }.start()
        // порт в настройках сохраняется при первом запуске и потом не обновляется от константы: переписываем старый 10808
        if (com.v2ray.ang.handler.MmkvManager.decodeSettingsString(com.v2ray.ang.AppConfig.PREF_SOCKS_PORT) == "10808") {
            com.v2ray.ang.handler.MmkvManager.encodeSettings(com.v2ray.ang.AppConfig.PREF_SOCKS_PORT, com.v2ray.ang.AppConfig.PORT_SOCKS)
        }
        // падение пишем в файл, чтобы при следующем открытии оно показалось в логе приложения
        val prevHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                val sw = java.io.StringWriter()
                e.printStackTrace(java.io.PrintWriter(sw))
                java.io.File(filesDir, CRASH_FILE).writeText(sw.toString().take(3000))
            } catch (_: Throwable) { }
            prevHandler?.uncaughtException(t, e)
        }
        web = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            webViewClient = WebViewClient()
            addJavascriptInterface(Bridge(), "Android")
            loadUrl("file:///android_asset/index.html")
        }
        setContentView(web)
        handleDownIntent(intent)
    }

    private fun js(code: String) = runOnUiThread { web.evaluateJavascript(code, null) }

    private val EXTRA_DISCONNECT = "eye_disconnect"

    /** Тап по уведомлению «впн не робит»: гасим туннель и сообщаем интерфейсу. */
    private fun handleDownIntent(i: Intent?) {
        if (i?.getBooleanExtra(EXTRA_DISCONNECT, false) != true) return
        i.removeExtra(EXTRA_DISCONNECT)
        EyeMonitor.stop()
        LauncherManager.stopService(this)
        (getSystemService(NOTIFICATION_SERVICE) as android.app.NotificationManager).cancel(41)
        js("onDownAccepted()")
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleDownIntent(intent)
    }

    private fun q(s: String) = JSONObject.quote(s)

    /** Ядро Xray без инициализации не работает. Стоковый MainActivity делает это при старте, мы — сами. */
    private fun ensureCore() {
        try {
            CoreNativeManager.initCoreEnv(this)
        } catch (e: Throwable) {
            LogUtil.e(AppConfig.TAG, "eye: initCoreEnv failed", e)
        }
    }

    /** После обновления подписки выбранный сервер мог быть удалён: берём самый быстрый из списка. */
    private fun ensureSelected() {
        val list = MmkvManager.decodeServerList(EyeSearch.SUB_ID)
        val cur = MmkvManager.getSelectServer()
        if (cur != null && cur in list) return
        val best = list.minByOrNull { g ->
            MmkvManager.decodeServerAffiliationInfo(g)?.testDelayMillis?.takeIf { it > 0 } ?: Long.MAX_VALUE
        }
        if (best != null) MmkvManager.setSelectServer(best)
    }

    override fun onBackPressed() {
        // во время поиска «назад» уводит в фон, поиск продолжается; иначе JS решает (закрыть оверлей или спросить про выход)
        if (searching) { moveTaskToBack(true); return }
        js("onBack()")
    }

    override fun onDestroy() {
        searchJob?.cancel()
        pingJob?.cancel()
        super.onDestroy()
    }

    private fun startTunnel() {
        ensureCore()
        ensureSelected()
        val guid = MmkvManager.getSelectServer()
        LauncherManager.startService(this, guid)
        EyeMonitor.start(this)
    }

    inner class Bridge {

        @JavascriptInterface
        fun connect() {
            // включение впн важнее фоновых задач: останавливаем пинг и поиск
            stopSearch()
            stopPing()
            val intent = VpnService.prepare(this@EyeActivity)
            if (intent == null) startTunnel()
            else runOnUiThread { vpnLauncher.launch(intent) }
        }

        /** Туннель поднят, если отвечает локальный HTTP-порт Xray. Вызывается из фонового потока WebView. */
        @JavascriptInterface
        fun isRunning(): Boolean = try {
            // свой сервис, а не порт: чужой впн на том же порту больше не считается нашим
            com.v2ray.ang.core.CoreServiceManager.isRunning()
        } catch (e: Exception) { false }

        /** Версия сборки (versionName: у релиза это номер запуска CI). */
        @JavascriptInterface
        fun version(): String = try {
            com.v2ray.ang.BuildConfig.VERSION_NAME
        } catch (e: Throwable) { "1.0" }

        /** Последние 100 строк логкэта нашего процесса (свои логи читаются без разрешений). */
        @JavascriptInterface
        fun getLog(): String = try {
            // служба впн в отдельном процессе, поэтому читаем весь логкэт без --pid
            val p = Runtime.getRuntime().exec(arrayOf("logcat", "-d"))
            val txt = p.inputStream.bufferedReader().use { it.readText() }
            p.waitFor()
            // системный шум GPU выкидываем, оставляем последние 100 строк приложения
            // трассировки стека (окhttp и т.п.) выкидываем, иначе они вытесняют строки запуска туннеля
            // только наше приложение и строки ядра (тег EyeCore)
            val vpnKeys = listOf("StartCore", "CoreCallback", "eye ", "ECONNREFUSED", "Failed", "tunnel", "Tun", "hev", "VPN", "vpn", "EyeCore")
            txt.lines().filter {
                it.isNotBlank() && (it.contains("com.v2ray.ang") || it.contains("EyeCore")) &&
                    vpnKeys.any { k -> it.contains(k) } &&
                    !it.contains("GPUAUX") && !it.startsWith("--------- beginning") &&
                    !it.contains("\tat ") && !it.contains("... ")
            }.joinToString("\n").ifBlank { "(лог пуст)" }
        } catch (e: Exception) { "[FAIL] logcat: ${e.message}" }

        /** Копирует текст в буфер обмена телефона. */
        @JavascriptInterface
        fun copy(text: String) {
            val cm = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("eyespeak log", text))
        }

        /** Проверка обновлений. manual=true — ответ покажем даже если версия актуальна. */
        @JavascriptInterface
        fun checkUpdate(manual: Boolean) {
            lifecycleScope.launch(Dispatchers.IO) {
                val cur = EyeUpdate.currentNum()
                val info = EyeUpdate.latest()
                if (info == null) js("onUpdateInfo(-1, $cur, ${q("")}, $manual)")
                else js("onUpdateInfo(${info.latest}, $cur, ${q(info.url)}, $manual, ${q(info.notes)})")
            }
        }

        /** Скачивает apk с прогрессом и открывает системный установщик. */
        @JavascriptInterface
        fun downloadUpdate(url: String) {
            lifecycleScope.launch(Dispatchers.IO) {
                js("onUpdLog(${q("[....] качаю обновление")})")
                val f = EyeUpdate.download(this@EyeActivity, url) { pct -> js("onUpdProgress($pct)") }
                if (f == null) {
                    js("onUpdError(${q("не получилось скачать, проверь интернет")})")
                    return@launch
                }
                js("onUpdLog(${q("[ OK ] скачано, открываю установщик")})")
                js("onUpdReady()")
                runOnUiThread {
                    try {
                        EyeUpdate.install(this@EyeActivity, f)
                    } catch (e: Exception) {
                        EyeCoreLog.add(-6, "install failed: $e")
                        js("onUpdError(${q("установщик не открылся: " + (e.message ?: e.javaClass.simpleName) + ". Открываю ссылку в браузере")})")
                        try { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url))) } catch (_: Exception) { }
                    }
                }
            }
        }

        /** Закрывает приложение целиком (поиск останавливается через onDestroy). */
        @JavascriptInterface
        fun exitApp() {
            runOnUiThread { finishAffinity() }
        }

        /** Текст последнего падения (и удаляем файл, чтобы показать один раз). */
        @JavascriptInterface
        fun lastCrash(): String = try {
            val f = java.io.File(filesDir, CRASH_FILE)
            if (f.exists()) f.readText().also { f.delete() } else ""
        } catch (e: Exception) { "" }

        @JavascriptInterface
        fun disconnect() {
            EyeMonitor.stop()
            LauncherManager.stopService(this@EyeActivity)
        }

        /** Убирает уведомление «впн не робит», когда связь вернулась или туннель уже отключён. */
        @JavascriptInterface
        fun cancelDown() {
            runOnUiThread {
                try { (getSystemService(NOTIFICATION_SERVICE) as android.app.NotificationManager).cancel(41) } catch (_: Exception) { }
            }
        }

        /** Трассировка из интерфейса: пишет в лог, из какой JS-функции пришла команда отключения. */
        @JavascriptInterface
        fun trace(msg: String) {
            EyeCoreLog.add(-2, msg)
        }

        /** Уведомление, когда туннель отключился сам (не по кнопке). */
        @JavascriptInterface
        fun notifyDown() {
            runOnUiThread {
                try {
                    val nm = getSystemService(NOTIFICATION_SERVICE) as android.app.NotificationManager
                    val channel = "eye_vpn_down"
                    if (android.os.Build.VERSION.SDK_INT >= 26) {
                        nm.createNotificationChannel(android.app.NotificationChannel(channel, "eyespeak", android.app.NotificationManager.IMPORTANCE_DEFAULT))
                    }
                    val piFlags = android.app.PendingIntent.FLAG_UPDATE_CURRENT or
                        (if (android.os.Build.VERSION.SDK_INT >= 23) android.app.PendingIntent.FLAG_IMMUTABLE else 0)
                    val flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    // тап по телу уведомления открывает приложение; две кнопки: открыть и отключить впн
                    val openPi = android.app.PendingIntent.getActivity(this@EyeActivity, 42,
                        Intent(this@EyeActivity, EyeActivity::class.java).apply { addFlags(flags) }, piFlags)
                    val disconnectPi = android.app.PendingIntent.getActivity(this@EyeActivity, 41,
                        Intent(this@EyeActivity, EyeActivity::class.java).apply { addFlags(flags); putExtra(EXTRA_DISCONNECT, true) }, piFlags)
                    val n = androidx.core.app.NotificationCompat.Builder(this@EyeActivity, channel)
                        .setSmallIcon(android.R.drawable.stat_sys_warning)
                        .setContentTitle("eyespeak: туннель не отвечает")
                        .setContentText("Сервер не отвечает на пинг")
                        .setContentIntent(openPi)
                        .addAction(0, "Открыть приложение", openPi)
                        .addAction(0, "Отключить впн", disconnectPi)
                        .setAutoCancel(true)
                        .build()
                    nm.notify(41, n)
                } catch (e: Exception) {
                    com.v2ray.ang.util.LogUtil.e(EyeCoreLog.TAG, "notifyDown failed", e)
                }
            }
        }

        /** Пинг через локальный HTTP-прокси Xray (туннель должен быть поднят). */
        @JavascriptInterface
        fun ping() {
            lifecycleScope.launch(Dispatchers.IO) {
                val port = SettingsManager.getHttpPort()
                val t0 = System.currentTimeMillis()
                val ok = try {
                    HttpUtil.getUrlContent(UrlContentRequest(TEST, 3000, port)) != null
                } catch (e: Exception) { false }
                js("onPing(${if (ok) System.currentTimeMillis() - t0 else -1})")
            }
        }

        @JavascriptInterface
        fun getServers(): String {
            val selected = MmkvManager.getSelectServer()
            val arr = JSONArray()
            MmkvManager.decodeServerList(EyeSearch.SUB_ID).forEach { guid ->
                val cfg = MmkvManager.decodeServerConfig(guid) ?: return@forEach
                val ping = MmkvManager.decodeServerAffiliationInfo(guid)?.testDelayMillis ?: 0L
                arr.put(JSONObject().apply {
                    put("id", guid)
                    put("name", cfg.remarks)
                    put("ping", ping)
                    put("selected", guid == selected)
                })
            }
            return arr.toString()
        }

        /** Установленные приложения для выборочного впн: [{pkg, name, sel}], без себя и без системных без иконки. */
        @JavascriptInterface
        fun getApps(): String = try {
            val pm = packageManager
            val sel = MmkvManager.decodeSettingsStringSet(AppConfig.PREF_PER_APP_PROXY_SET) ?: mutableSetOf()
            val arr = JSONArray()
            pm.getInstalledPackages(0)
                .filter { it.packageName != packageName && pm.getLaunchIntentForPackage(it.packageName) != null }
                .map { it.packageName to (it.applicationInfo?.loadLabel(pm)?.toString() ?: it.packageName) }
                .sortedBy { it.second.lowercase() }
                .forEach { (pkg, name) -> arr.put(JSONObject().put("pkg", pkg).put("name", name).put("sel", sel.contains(pkg))) }
            arr.toString()
        } catch (e: Exception) { "[]" }

        /** Текущий режим: enabled — включён ли выборочный впн, bypass — режим «кроме выбранных». */
        @JavascriptInterface
        fun getAppMode(): String = JSONObject()
            .put("enabled", MmkvManager.decodeSettingsBool(AppConfig.PREF_PER_APP_PROXY))
            .put("bypass", MmkvManager.decodeSettingsBool(AppConfig.PREF_BYPASS_APPS))
            .toString()

        /** mode: off — все приложения через впн; only — только выбранные; except — все, кроме выбранных. */
        @JavascriptInterface
        fun setAppMode(mode: String, packagesJson: String) {
            MmkvManager.encodeSettings(AppConfig.PREF_PER_APP_PROXY, mode != "off")
            MmkvManager.encodeSettings(AppConfig.PREF_BYPASS_APPS, mode == "except")
            val arr = try { JSONArray(packagesJson) } catch (_: Exception) { JSONArray() }
            val set = mutableSetOf<String>()
            for (i in 0 until arr.length()) set.add(arr.getString(i))
            MmkvManager.encodeSettings(AppConfig.PREF_PER_APP_PROXY_SET, set)
        }

        /** Живой пинг выбранного сервера: сохраняем, чтобы он остался в списке после перезапуска. */
        @JavascriptInterface
        fun setPing(guid: String, ms: Long) {
            try { MmkvManager.encodeServerTestDelayMillis(guid, ms) } catch (_: Throwable) { }
        }

        /** Статистика сессий: JSON-массив, хранится в файле приложения (переживает перезапуск). */
        @JavascriptInterface
        fun loadStats(): String = try {
            EyeStats.read(filesDir)
        } catch (e: Exception) { "[]" }

        @JavascriptInterface
        fun saveStats(json: String) {
            try { java.io.File(filesDir, "eye_stats.json").writeText(json) } catch (_: Exception) { }
        }

        @JavascriptInterface
        fun select(guid: String) {
            MmkvManager.setSelectServer(guid)
        }

        /** Поиск: логи и прогресс уходят в JS, сервер появляется в списке сразу. */
        @JavascriptInterface
        fun searchServers() {
            if (searching) return
            searching = true
            searchJob = lifecycleScope.launch(Dispatchers.IO) {
                var found = 0
                try {
                    found = EyeSearch.run(this@EyeActivity, object : EyeSearch.Callback {
                        override fun onLog(line: String) = js("onSearchLog(${q(line)})")
                        override fun onProgress(phase: String, found: Int, total: Int) =
                            js("onSearchProgress(${q(phase)}, $found, $total)")
                        override fun onFound(guid: String, name: String, pingMs: Long) {
                            js("onSearchServerFound(${q(guid)}, ${q(name)}, $pingMs)")
                        }
                    })
                } catch (e: kotlinx.coroutines.CancellationException) {
                    js("onSearchLog(${q("[WARN] поиск остановлен")})")
                    found = MmkvManager.decodeServerList(EyeSearch.SUB_ID).size
                } catch (e: Throwable) {
                    js("onSearchLog(${q("[FAIL] " + (e.message ?: e.javaClass.simpleName))})")
                } finally {
                    searching = false
                    searchJob = null
                    ensureSelected()
                    js("reloadServers()")
                    js("onSearchDone(${found > 0})")
                }
            }
        }

        /** Останавливает поиск серверов; уже найденные остаются в списке. */
        @JavascriptInterface
        fun stopSearch() {
            searchJob?.cancel()
        }

        @JavascriptInterface
        fun pingAll() {
            pingJob?.cancel()
            pingJob = lifecycleScope.launch(Dispatchers.IO) {
                try {
                    ensureCore()
                    // сбрасываем старые пинги: в списке останутся только те, что проверены в этом прогоне
                    val all = MmkvManager.decodeServerList(EyeSearch.SUB_ID)
                    all.forEach { guid -> MmkvManager.encodeServerTestDelayMillis(guid, 0L) }
                    js("reloadServers()")
                    // несколько серверов сразу (раньше шли по одному и тянулись минутами)
                    val sem = Semaphore(EyeSearch.PING_PARALLEL)
                    all.map { guid ->
                        async {
                            sem.withPermit {
                                val ms = EyeSearch.measureSafe(this@EyeActivity, guid)
                                MmkvManager.encodeServerTestDelayMillis(guid, ms)
                                js("reloadServers()")
                            }
                        }
                    }.awaitAll()
                    js("onTestDone(true)")
                } catch (e: Throwable) {
                    js("onTestDone(false)")
                }
            }
        }

        /** Резерв: импорт всех серверов гиста без проверки, дальше JS сам запускает пинг. */
        @JavascriptInterface
        fun importGist() {
            lifecycleScope.launch(Dispatchers.IO) {
                val n = EyeSearch.importAll(this@EyeActivity, object : EyeSearch.Callback {
                    override fun onLog(line: String) = js("onImportLog(${q(line)})")
                    override fun onProgress(phase: String, found: Int, total: Int) {}
                    override fun onFound(guid: String, name: String, pingMs: Long) {}
                })
                js("reloadServers()")
                js("onImportDone($n)")
            }
        }

        /** Останавливает проверку пинга; оставшиеся серверы не трогаем. */
        @JavascriptInterface
        fun stopPing() {
            pingJob?.cancel()
            pingJob = null
            js("onTestDone(false)")
        }

        @JavascriptInterface
        fun removeDead() {
            lifecycleScope.launch(Dispatchers.IO) {
                var n = 0
                MmkvManager.decodeServerList(EyeSearch.SUB_ID).forEach { guid ->
                    val ping = MmkvManager.decodeServerAffiliationInfo(guid)?.testDelayMillis ?: 0L
                    if (ping <= 0L) { MmkvManager.removeServer(guid); n++ }
                }
                js("onRemoved($n)")
            }
        }

        @JavascriptInterface
        fun openApp() {
            startActivity(Intent(this@EyeActivity,
                com.v2ray.ang.ui.mobile.main.MainActivity::class.java))
        }

        /** Поддержка автора: открывает только зашитую ссылку на бота, произвольный URL из JS не принимаем. */
        @JavascriptInterface
        fun openSupport() {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(SUPPORT_URL)))
            } catch (_: Exception) { }
        }
    }

    companion object {
        private const val TEST = "https://www.gstatic.com/generate_204"
        private const val CRASH_FILE = "eye_crash.txt"
        private const val SUPPORT_URL = "https://t.me/eyespeak_payment_bot?start=donate"
    }
}
