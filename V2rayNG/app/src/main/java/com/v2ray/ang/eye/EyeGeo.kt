package com.v2ray.ang.eye

import android.content.Context
import com.v2ray.ang.util.LogUtil
import com.v2ray.ang.util.Utils
import java.io.File

/**
 * Кладёт geosite.dat и geoip.dat из assets APK в папку, которую читает ядро (Utils.userAssetPath).
 * Без них ядро не строит конфиг с правилами geosite:* и не стартует. Upstream эти файлы качает сам,
 * а в нашем форке этого нет, поэтому копируем из APK.
 */
object EyeGeo {

    private val FILES = listOf("geosite.dat", "geoip.dat", "geoip-only-cn-private.dat")

    fun copyFromAssets(context: Context) {
        val dir = File(Utils.userAssetPath(context))
        dir.mkdirs()
        for (name in FILES) {
            try {
                val target = File(dir, name)
                // уже есть — не трогаем (openFd не годится: сжатые assets не открываются)
                if (target.exists() && target.length() > 0) continue
                context.assets.open(name).use { input ->
                    target.outputStream().use { out -> input.copyTo(out) }
                }
                LogUtil.i(EyeCoreLog.TAG, "geo file copied: $name")
            } catch (e: Exception) {
                LogUtil.e(EyeCoreLog.TAG, "geo copy failed: $name", e)
            }
        }
    }
}
