package com.littledumbduck.stickers.data

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import com.littledumbduck.stickers.BuildConfig
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** Una versión publicada en las releases del repositorio. */
data class AppUpdate(
    /** Número de compilación (el N de la etiqueta `apk-N`). */
    val build: Int,
    val name: String,
    val notes: String,
    val apkUrl: String,
    val pageUrl: String,
)

/**
 * Busca actualizaciones en las releases de GitHub del repositorio de la app.
 *
 * Cada push a `main` publica una release `apk-N` marcada como la última (las de otras ramas salen
 * como *prerelease* y no cuentan). La app guarda su propio N en [BuildConfig.BUILD_NUMBER]; si la
 * última release tiene un N mayor, hay actualización. Llamadas bloqueantes: usar fuera del hilo principal.
 */
object UpdateChecker {

    private const val APK_NAME = "Stickers.apk"
    private val TAG = Regex("""^apk-(\d+)$""")

    /** Compilación instalada; 0 si se compiló a mano (entonces no se buscan actualizaciones). */
    val currentBuild: Int get() = BuildConfig.BUILD_NUMBER

    fun buildOf(tag: String): Int? = TAG.find(tag.trim())?.groupValues?.get(1)?.toIntOrNull()

    /** Interpreta la respuesta de `GET /repos/{repo}/releases/latest`. */
    fun parseRelease(json: String): AppUpdate? {
        val o = JSONObject(json)
        if (o.optBoolean("draft") || o.optBoolean("prerelease")) return null
        val build = buildOf(o.optString("tag_name")) ?: return null
        val assets = o.optJSONArray("assets")
        var apk: String? = null
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                val name = a.optString("name")
                if (name == APK_NAME || (apk == null && name.endsWith(".apk"))) apk = a.optString("browser_download_url")
            }
        }
        if (apk.isNullOrEmpty()) return null
        return AppUpdate(
            build = build,
            name = o.optString("name").ifBlank { "Versión $build" },
            notes = releaseNotes(o.optString("body")),
            apkUrl = apk,
            pageUrl = o.optString("html_url").ifBlank { "https://github.com/${BuildConfig.UPDATE_REPO}/releases/latest" },
        )
    }

    /** Lo que va antes de la línea `---` del cuerpo de la release (el resto son instrucciones genéricas). */
    fun releaseNotes(body: String): String =
        body.replace("\r\n", "\n").substringBefore("\n---").trim()

    /** Última release publicada, o null si no hay ninguna válida. */
    fun latest(): AppUpdate? {
        val c = (URL("https://api.github.com/repos/${BuildConfig.UPDATE_REPO}/releases/latest").openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 20_000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "Stickers-Android")
        }
        try {
            return when (val code = c.responseCode) {
                200 -> parseRelease(c.inputStream.bufferedReader().use { it.readText() })
                404 -> null
                else -> throw IOException("GitHub respondió HTTP $code")
            }
        } finally {
            c.disconnect()
        }
    }

    /** La última release si es más nueva que la instalada. */
    fun available(): AppUpdate? {
        if (currentBuild <= 0) return null
        return latest()?.takeIf { it.build > currentBuild }
    }

    private fun updatesDir(context: Context) = File(context.cacheDir, "updates")

    /** Descarga el APK de [update]. [onProgress] recibe 0..1, o null si no se conoce el tamaño. */
    fun download(context: Context, update: AppUpdate, onProgress: (Float?) -> Unit = {}): File {
        val dir = updatesDir(context).apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val target = File(dir, "Stickers-${update.build}.apk")
        val tmp = File(dir, target.name + ".part")
        // GitHub redirige a otro servidor (https → https), que HttpURLConnection sigue solo
        val c = (URL(update.apkUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 30_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "Stickers-Android")
        }
        try {
            if (c.responseCode != 200) throw IOException("HTTP ${c.responseCode}")
            val total = c.contentLengthLong
            c.inputStream.use { input ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        onProgress(if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else null)
                    }
                }
            }
        } finally {
            c.disconnect()
        }
        // Un APK es un ZIP: empieza por "PK"
        val head = tmp.inputStream().use { s -> ByteArray(2).also { s.read(it) } }
        if (head[0] != 'P'.code.toByte() || head[1] != 'K'.code.toByte()) {
            tmp.delete()
            throw IOException("El archivo descargado no es un APK")
        }
        if (!tmp.renameTo(target)) throw IOException("No se pudo guardar la actualización")
        return target
    }

    /** Abre el instalador del sistema (pide permiso para instalar apps de esta fuente si hace falta). */
    fun install(context: Context, apk: File) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", apk)
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }
}
