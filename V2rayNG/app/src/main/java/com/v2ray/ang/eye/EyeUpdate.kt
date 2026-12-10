package com.v2ray.ang.eye

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import com.v2ray.ang.BuildConfig
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** Проверка и установка обновлений eyespeak с GitHub Releases. Версия сборки = 1.<номер запуска CI>. */
object EyeUpdate {

    private const val API = "https://api.github.com/repos/shlakoblock-dev/eyespeak-vpn/releases/latest"
    private const val APK_NAME = "eyespeak-update.apk"
    // A.B.C; старый тег 1.N даёт A=1, B=N, C=0 (как и задумано)
    private val NUM = Regex("""(\d+)\.(\d+)(?:\.(\d+))?""")

    /** 1.A.B.C → число для сравнения; старые теги вида 1.N считаются как 1.N.0. */
    fun code(s: String?): Int? {
        val m = NUM.find(s ?: return null) ?: return null
        val a = m.groupValues[1].toIntOrNull() ?: return null
        val b = m.groupValues[2].toIntOrNull() ?: 0
        val c = m.groupValues[3].toIntOrNull() ?: 0
        return a * 1000000 + b * 1000 + c
    }

    data class Info(val latest: Int, val url: String, val notes: String)

    fun currentNum(): Int = code(BuildConfig.VERSION_NAME) ?: 0

    /** Последний релиз или null, если не получилось (нет сети, нет apk). */
    fun latest(): Info? = try {
        val c = (URL(API).openConnection() as HttpURLConnection).apply {
            setRequestProperty("User-Agent", "eyespeak-vpn")
            setRequestProperty("Accept", "application/vnd.github+json")
            connectTimeout = 8000; readTimeout = 8000
        }
        val json = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
        val num = code(json.optString("tag_name")) ?: return null
        val assets = json.optJSONArray("assets") ?: return null
        val apks = (0 until assets.length()).map { assets.getJSONObject(it) }
            .filter { it.optString("name").endsWith(".apk") }
        // только универсальная сборка Google Play: работает на всех архитектурах, без F-Droid
        val pick = apks.firstOrNull {
            val n = it.optString("name")
            n.startsWith("eyespeak-app") && n.endsWith(".apk")
        } ?: return null
        Info(num, pick.getString("browser_download_url"), json.optString("body"))
    } catch (e: Exception) { null }

    /** Скачивает apk в кеш; onProgress получает процент 0..100. Возвращает файл или null. */
    fun download(context: Context, url: String, onProgress: (Int) -> Unit): File? = try {
        val file = File(context.cacheDir, APK_NAME)
        val c = (URL(url).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 10000; readTimeout = 15000
        }
        val total = c.contentLengthLong
        var done = 0L
        c.inputStream.use { input ->
            file.outputStream().use { out ->
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    done += n
                    if (total > 0) onProgress((done * 100 / total).toInt())
                }
            }
        }
        // проверка: размер совпал, и это zip (apk начинается с "PK"), иначе установщик выдаст «ошибка разбора»
        val ok = file.length() > 0 &&
            (total <= 0 || file.length() == total) &&
            file.inputStream().use { s -> s.read() == 'P'.code && s.read() == 'K'.code }
        if (ok) file else { file.delete(); null }
    } catch (e: Exception) { null }

    /** Открывает системный установщик. */
    fun install(context: Context, file: File) {
        val uri: Uri = FileProvider.getUriForFile(context, "${context.packageName}.eyeupdate", file)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            // на части прошивок без clipData установщик не получает доступ к файлу и пишет «не открывается»
            clipData = android.content.ClipData.newRawUri("eyespeak-update", uri)
        }
        context.startActivity(intent)
    }

    /** После перезапуска (уже обновлённые) удаляем скачанный apk. */
    fun cleanup(context: Context) {
        try { File(context.cacheDir, APK_NAME).delete() } catch (_: Exception) { }
    }

    fun apkFile(context: Context): File = File(context.cacheDir, APK_NAME)
}
