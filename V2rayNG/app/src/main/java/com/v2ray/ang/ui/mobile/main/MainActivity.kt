package com.v2ray.ang

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import com.v2ray.ang.dto.SubscriptionItem
import com.v2ray.ang.service.ServiceNotification
import com.v2ray.ang.util.*
import org.json.JSONArray
import org.json.JSONObject

/**
 * MainActivity для eyespeak vpn.
 * WebView грузит assets/index.html — весь UI там.
 * JS-мост "Android" даёт JS доступ к нативным функциям.
 *
 * ⚠️  Kotlin не компилировался в sandbox — возможны мелкие опечатки.
 */
class MainActivity : ComponentActivity() {

    private lateinit var webView: WebView
    private var searchJob: kotlinx.coroutines.Job? = null

    // VPN permission launcher
    private val vpnLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            startVpn()
        } else {
            js("onVpnDenied()")
        }
    }

    // ─── BroadcastReceiver от v2rayNG ──────────────────────────────────
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            when (intent.getIntExtra(MessageUtil.MSG_ID, 0)) {
                MessageUtil.MSG_STATE_START_SUCCESS -> js("onVpnState(true)")
                MessageUtil.MSG_STATE_STOP_SUCCESS  -> js("onVpnState(false)")
                MessageUtil.MSG_STATE_START_FAILURE -> js("onVpnDenied()")
                MessageUtil.MSG_MEASURE_CONFIG_SUCCESS -> {
                    val delay = intent.getLongExtra("DELAY", -1)
                    js("onPing($delay)")
                }
                MessageUtil.MSG_MEASURE_CONFIG_FAILURE -> js("onPing(-1)")
            }
        }
    }

    // ─── onCreate ─────────────────────────────────────────────────────
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // регистрируем ресивер
        val filter = IntentFilter(MessageUtil.BROADCAST_ACTION_ACTIVITY)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
            registerReceiver(receiver, filter, RECEIVER_NOT_EXPORTED)
        else
            registerReceiver(receiver, filter)

        // настраиваем подписку "eyespeak vpn" если её ещё нет
        ensureSubscription()

        // WebView
        webView = WebView(this).also {
            it.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                allowFileAccess = true
            }
            it.webViewClient = WebViewClient()
            it.addJavascriptInterface(AndroidBridge(), "Android")
            it.loadUrl("file:///android_asset/index.html")
        }
        setContentView(webView)
    }

    override fun onDestroy() {
        unregisterReceiver(receiver)
        searchJob?.cancel()
        super.onDestroy()
    }

    // ─── вспомогательное ──────────────────────────────────────────────
    private fun js(code: String) {
        webView.post { webView.evaluateJavascript(code, null) }
    }

    private fun ensureSubscription() {
        val subId = ""   // пустая строка = "системная" подписка eyespeak
        if (MmkvManager.decodeSubscription(subId) == null) {
            MmkvManager.encodeSubscription(subId, SubscriptionItem(
                remarks = "eyespeak vpn",
                url     = "https://gist.githubusercontent.com/shlakoblock-dev/e16553d5c5c959f256cc9423d603e837/raw/sub.txt"
            ))
        }
    }

    private fun startVpn() {
        LauncherManager.startService(this)
        // живой пинг начнётся автоматически через JS
    }

    // ─── JS-мост ──────────────────────────────────────────────────────
    inner class AndroidBridge {

        /** Запуск VPN. Запрашиваем разрешение при необходимости. */
        @JavascriptInterface
        fun connect() {
            val intent = VpnService.prepare(this@MainActivity)
            if (intent == null) startVpn()
            else vpnLauncher.launch(intent)
        }

        /** Остановка VPN. */
        @JavascriptInterface
        fun disconnect() {
            LauncherManager.stopService(this@MainActivity)
        }

        /** Один замер пинга через HTTP-прокси v2rayNG. */
        @JavascriptInterface
        fun ping() {
            kotlinx.coroutines.GlobalScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                try {
                    val port = SettingsManager.getHttpPort()
                    val start = System.currentTimeMillis()
                    HttpUtil.getUrlContent(
                        "https://www.gstatic.com/generate_204",
                        port, 3000
                    )
                    js("onPing(${System.currentTimeMillis() - start})")
                } catch (e: Exception) {
                    js("onPing(-1)")
                }
            }
        }

        /** Список серверов → JSON. */
        @JavascriptInterface
        fun getServers(): String {
            val selected = MmkvManager.getSelectServer() ?: ""
            val arr = JSONArray()
            MmkvManager.decodeAllServerList().forEach { guid ->
                val cfg = MmkvManager.decodeServerConfig(guid) ?: return@forEach
                val ping = MmkvManager.decodeServerAffiliationInfo(guid)?.testDelayMillis ?: 0
                val obj = JSONObject().apply {
                    put("id", guid)
                    put("name", cfg.remarks)
                    put("ping", ping)
                    put("selected", guid == selected)
                }
                arr.put(obj)
            }
            return arr.toString()
        }

        /** Выбрать сервер по guid. */
        @JavascriptInterface
        fun select(guid: String) {
            MmkvManager.setSelectServer(guid)
        }

        /**
         * ГЛАВНАЯ ФУНКЦИЯ: нативный поиск серверов (порт speed.py).
         * Результаты приходят через JS-коллбэки в index.html:
         *   onSearchLog(line)       — строка консоли
         *   onSearchProgress(phase, found, total)
         *   onSearchServerFound(id, name, ping)   — сервер появился в списке
         *   onSearchDone(ok)        — поиск завершён
         */
        @JavascriptInterface
        fun searchServers() {
            searchJob?.cancel()
            searchJob = null

            val cb = object : EyeSearch.Callback {
                override fun onLog(line: String) {
                    js("onSearchLog(${json(line)})")
                }
                override fun onProgress(phase: String, found: Int, total: Int) {
                    js("onSearchProgress(${json(phase)}, $found, $total)")
                }
                override fun onServerFound(id: String, name: String, pingMs: Int) {
                    js("onSearchServerFound(${json(id)}, ${json(name)}, $pingMs)")
                    // обновляем полный список в реальном времени
                    js("reloadServers()")
                }
                override fun onDone(servers: List<EyeSearch.FoundServer>) {
                    js("reloadServers()")
                    js("onSearchDone(${servers.isNotEmpty()})")
                }
            }

            EyeSearch.search(this@MainActivity, cb)
        }

        /** Замерить пинг всем серверам через TestService. */
        @JavascriptInterface
        fun pingAll() {
            MessageUtil.sendMsg2TestService(this@MainActivity, MessageUtil.MSG_MEASURE_CONFIG_START)
        }

        /** Удалить серверы с плохим пингом. */
        @JavascriptInterface
        fun removeDead() {
            MmkvManager.removeInvalidServer("")
            js("onRemoved(0)")
        }

        /** Открыть стандартный UI v2rayNG. */
        @JavascriptInterface
        fun openApp() {
            val intent = packageManager.getLaunchIntentForPackage(packageName)?.apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
                component = null   // не открываем себя снова
            }
            // открываем HomeActivity v2rayNG (если есть)
            try {
                startActivity(Intent(this@MainActivity, Class.forName("com.v2ray.ang.ui.MainActivity")))
            } catch (_: Exception) {}
        }
    }

    // JSON-строку безопасно экранируем
    private fun json(s: String) = "\"${s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")}\""
}
