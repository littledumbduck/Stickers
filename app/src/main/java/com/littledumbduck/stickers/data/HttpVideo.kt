package com.littledumbduck.stickers.data

import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** HTTP común a las descargas de vídeos por enlace (TikTok, X). Llamadas bloqueantes. */
internal object HttpVideo {

    const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/131.0.0.0 Safari/537.36"

    fun open(
        url: String,
        cookies: Map<String, String> = emptyMap(),
        referer: String? = null,
        accept: String = "*/*",
    ): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = false
            connectTimeout = 15_000
            readTimeout = 30_000
            setRequestProperty("User-Agent", UA)
            setRequestProperty("Accept", accept)
            setRequestProperty("Accept-Language", "es-ES,es;q=0.9,en;q=0.8")
            referer?.let { setRequestProperty("Referer", it) }
            if (cookies.isNotEmpty()) setRequestProperty("Cookie", cookies.entries.joinToString("; ") { "${it.key}=${it.value}" })
        }

    fun storeCookies(c: HttpURLConnection, cookies: MutableMap<String, String>) {
        c.headerFields.entries
            .filter { it.key.equals("Set-Cookie", ignoreCase = true) }
            .flatMap { it.value }
            .forEach { header ->
                val pair = header.substringBefore(';')
                val name = pair.substringBefore('=').trim()
                if (name.isNotEmpty()) cookies[name] = pair.substringAfter('=', "").trim()
            }
    }

    /** Deja en [dir] solo las [keep] descargas más recientes. */
    fun pruneCache(dir: File, keep: Int = 3) {
        dir.mkdirs()
        dir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(keep)?.forEach { it.delete() }
    }

    /**
     * Descarga un MP4 en [target] siguiendo redirecciones y comprobando que de verdad es un vídeo.
     * [onProgress] recibe 0..1, o null si no se conoce el tamaño.
     */
    fun downloadMp4(
        url: String,
        target: File,
        referer: String? = null,
        cookies: MutableMap<String, String> = LinkedHashMap(),
        onProgress: (Float?) -> Unit = {},
    ) {
        var current = url
        repeat(5) {
            val c = open(current, cookies, referer, accept = "*/*")
            val code = c.responseCode
            storeCookies(c, cookies)
            if (code in 300..399) {
                current = URL(URL(current), c.getHeaderField("Location") ?: error("Redirección sin destino")).toString()
                c.disconnect()
                return@repeat
            }
            if (code != 200 && code != 206) {
                c.disconnect()
                throw IOException("HTTP $code")
            }
            val total = c.contentLengthLong
            val tmp = File(target.parentFile, target.name + ".part")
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
            c.disconnect()
            // Comprobación mínima de que es un MP4 (caja "ftyp")
            val head = tmp.inputStream().use { s -> ByteArray(12).also { s.read(it) } }
            if (String(head, 4, 4, Charsets.US_ASCII) != "ftyp") {
                tmp.delete()
                throw IOException("La respuesta no es un vídeo")
            }
            target.delete()
            if (!tmp.renameTo(target)) throw IOException("No se pudo guardar el vídeo")
            return
        }
        throw IOException("Demasiadas redirecciones")
    }
}
