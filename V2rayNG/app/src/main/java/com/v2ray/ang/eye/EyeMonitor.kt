package com.v2ray.ang.eye

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.v2ray.ang.R
import com.v2ray.ang.dto.UrlContentRequest
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.util.HttpUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Фоновая проверка связи через туннель, пока впн включён.
 * Живёт в процессе приложения, поэтому работает и когда экран свёрнут.
 * Если туннель не отвечает FAILS_TO_ALERT раз подряд, шлёт уведомление один раз.
 */
object EyeMonitor {

    private const val CHANNEL_ID = "eyespeak_alert"
    private const val NOTIF_ID = 4242
    private const val INTERVAL_MS = 30_000L
    private const val TIMEOUT_MS = 4000
    private const val FAILS_TO_ALERT = 2
    private const val TEST = "https://www.gstatic.com/generate_204"

    private var job: Job? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun start(context: Context) {
        if (job?.isActive == true) return
        val app = context.applicationContext
        ensureChannel(app)
        job = scope.launch {
            var seenAlive = false
            var fails = 0
            var alerted = false
            while (isActive) {
                delay(INTERVAL_MS)
                val ok = try {
                    HttpUtil.getUrlContent(UrlContentRequest(TEST, TIMEOUT_MS, SettingsManager.getHttpPort())) != null
                } catch (e: Exception) { false }
                if (ok) {
                    seenAlive = true
                    fails = 0
                    alerted = false
                } else if (seenAlive) {
                    fails++
                    if (fails >= FAILS_TO_ALERT && !alerted) {
                        alerted = true
                        notifyDead(app)
                    }
                }
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    private fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val ch = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.eye_alert_channel),
            NotificationManager.IMPORTANCE_HIGH
        )
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
    }

    private fun notifyDead(context: Context) {
        // Android 13+: без разрешения уведомление молча не покажется, это ограничение системы
        if (Build.VERSION.SDK_INT >= 33 &&
            ActivityCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        val n = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_eyespeak)
            .setContentTitle(context.getString(R.string.eye_dead_title))
            .setContentText(context.getString(R.string.eye_dead_text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .build()
        NotificationManagerCompat.from(context).notify(NOTIF_ID, n)
    }
}
