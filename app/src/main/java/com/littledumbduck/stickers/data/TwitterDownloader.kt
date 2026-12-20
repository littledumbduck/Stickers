package com.littledumbduck.stickers.data

import com.littledumbduck.stickers.image.Mp4
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.URL
import kotlin.math.floor
import kotlin.math.max

/**
 * Descarga vídeos y GIF de posts de X (Twitter).
 *
 * Para saber qué vídeos tiene un post se prueba primero el servicio de los posts incrustados en
 * webs (`cdn.syndication.twimg.com/tweet-result`). Desde diciembre de 2026 X lo responde con 403,
 * así que si falla se pregunta a la API pública de FxTwitter (`api.fxtwitter.com`), que devuelve
 * las mismas direcciones. El vídeo se descarga siempre directamente de `video.twimg.com` (los
 * MP4 originales de X). Los "GIF" de X son en realidad MP4 sin sonido y se tratan igual que un vídeo.
 *
 * Las llamadas son bloqueantes: usar desde Dispatchers.IO.
 */
object TwitterDownloader {

    class TwitterException(message: String) : IOException(message)

    data class Media(
        val gif: Boolean,
        val durationMs: Long?,
        /** Direcciones MP4, la preferida primero y el resto como alternativa. */
        val urls: List<String>,
    )

    data class PostInfo(
        val id: String,
        val author: String?,
        val text: String?,
        /** Vídeos y GIF del post, en orden (las fotos no cuentan). */
        val media: List<Media>,
    )

    data class Result(val file: File, val info: PostInfo, val media: Media)

    private const val HOSTS = """(?:twitter|x|fxtwitter|vxtwitter|fixupx|fixvx|twittpr)\.com"""
    private val LINK = Regex(
        """https?://(?:(?:[\w-]+\.)*$HOSTS/[^\s"'<>]*status(?:es)?/\d+[^\s"'<>]*|t\.co/\w+)""",
        RegexOption.IGNORE_CASE,
    )
    private val STATUS = Regex("""^https?://(?:[\w-]+\.)*$HOSTS/.*?status(?:es)?/(\d+)(?:/(?:video|photo)/(\d))?""", RegexOption.IGNORE_CASE)
    private val SIZE = Regex("""/(\d+)x(\d+)/""")

    /** Primer enlace a un post de X dentro de un texto (también los cortos t.co). */
    fun findLink(text: String?): String? = text?.let { LINK.find(it)?.value?.trimEnd('.', ',', ')') }

    /** Id del post y, si el enlace lo indica (…/video/2), qué vídeo del post (empezando en 1). */
    fun statusOf(link: String): Pair<String, Int?>? =
        STATUS.find(link)?.let { m -> m.groupValues[1] to m.groupValues[2].toIntOrNull() }

    /**
     * Descarga el vídeo o GIF de [link] en [dir]. Si el post tiene varios, se usa el indicado en
     * el enlace (…/video/2) o el primero. [onProgress] recibe 0..1, o null si no se conoce el tamaño.
     */
    fun download(link: String, dir: File, onProgress: (Float?) -> Unit = {}): Result {
        val (id, index) = statusOf(resolveShortLink(link))
            ?: throw TwitterException("El enlace no es de un post de X")
        val info = fetchInfo(id)
        val media = pick(info, index)
        HttpVideo.pruneCache(dir)
        val target = File(dir, "x_${info.id}_${info.media.indexOf(media) + 1}.mp4")
        var lastError: Exception? = null
        for (url in media.urls) {
            try {
                HttpVideo.downloadMp4(url, target, referer = "https://x.com/", onProgress = onProgress)
                // Sin esto, algunos móviles no leen los "GIF" de X (ver Mp4.stripEditLists)
                runCatching { Mp4.stripEditLists(target) }
                return Result(target, info, media)
            } catch (e: Exception) {
                lastError = e
            }
        }
        target.delete()
        throw TwitterException("No se pudo descargar el vídeo (${lastError?.message ?: "sin enlaces"})")
    }

    /** Vídeo número [index] (desde 1) o el primero. */
    fun pick(info: PostInfo, index: Int?): Media =
        info.media.getOrNull((index ?: 1) - 1) ?: info.media.first()

    /** Extrae los vídeos/GIF de la respuesta JSON de `tweet-result`. */
    fun parse(json: String, id: String): PostInfo {
        val root = runCatching { JSONObject(json) }.getOrNull()
            ?: throw TwitterException("X no ha devuelto el post. Inténtalo de nuevo en un rato.")
        if (root.optString("__typename") == "TweetTombstone") {
            val reason = root.optJSONObject("tombstone")?.optJSONObject("text")?.optString("text").orEmpty()
            throw TwitterException(
                if (reason.contains("age", true) || reason.contains("edad", true) || reason.contains("sensitive", true))
                    "X solo muestra este post con la sesión iniciada (contenido sensible)"
                else "Este post no está disponible" + reason.takeIf { it.isNotBlank() }?.let { ": $it" }.orEmpty()
            )
        }
        var media = mediaOf(root)
        var post = root
        // Si el post solo cita a otro que tiene el vídeo, se usa el citado
        if (media.isEmpty()) {
            root.optJSONObject("quoted_tweet")?.let { q ->
                media = mediaOf(q)
                if (media.isNotEmpty()) post = q
            }
        }
        if (media.isEmpty()) {
            val photos = (root.optJSONArray("photos")?.length() ?: 0) > 0 ||
                root.optJSONArray("mediaDetails")?.let { arr ->
                    (0 until arr.length()).any { arr.optJSONObject(it)?.optString("type") == "photo" }
                } == true
            throw TwitterException(
                if (photos) "Este post solo tiene fotos. Guarda la foto y añádela desde la galería."
                else "Este post no tiene ningún vídeo ni GIF"
            )
        }
        return PostInfo(
            id = post.optString("id_str").ifEmpty { id },
            author = post.optJSONObject("user")?.optString("screen_name")?.ifEmpty { null },
            text = post.optString("text").ifEmpty { null },
            media = media,
        )
    }

    /** Extrae los vídeos/GIF de la respuesta de `api.fxtwitter.com/status/{id}`. */
    fun parseFx(json: String, id: String): PostInfo {
        val root = runCatching { JSONObject(json) }.getOrNull()
            ?: throw TwitterException("X no ha devuelto el post. Inténtalo de nuevo en un rato.")
        val tweet = root.optJSONObject("tweet")
        if (tweet == null) {
            throw TwitterException(
                when (root.optInt("code")) {
                    404 -> "El post no existe, se ha eliminado o es de una cuenta privada"
                    401 -> "Este post es de una cuenta privada"
                    else -> "X no ha devuelto el post. Inténtalo de nuevo en un rato."
                }
            )
        }
        var post: JSONObject = tweet
        var media = fxMediaOf(tweet)
        // Si el post solo cita a otro que tiene el vídeo, se usa el citado
        if (media.isEmpty()) {
            tweet.optJSONObject("quote")?.let { q ->
                media = fxMediaOf(q)
                if (media.isNotEmpty()) post = q
            }
        }
        if (media.isEmpty()) {
            val photos = (tweet.optJSONObject("media")?.optJSONArray("photos")?.length() ?: 0) > 0
            throw TwitterException(
                if (photos) "Este post solo tiene fotos. Guarda la foto y añádela desde la galería."
                else "Este post no tiene ningún vídeo ni GIF"
            )
        }
        return PostInfo(
            id = post.optString("id").ifEmpty { id },
            author = post.optJSONObject("author")?.optString("screen_name")?.ifEmpty { null },
            text = post.optString("text").ifEmpty { null },
            media = media,
        )
    }

    private fun fxMediaOf(post: JSONObject): List<Media> {
        val all = post.optJSONObject("media")?.optJSONArray("all") ?: return emptyList()
        return (0 until all.length()).mapNotNull { all.optJSONObject(it) }
            .filter { it.optString("type") == "video" || it.optString("type") == "gif" }
            .mapNotNull { m ->
                // "variants" tiene el mismo formato que en tweet-result; si faltara, se usa la url principal
                val variants = m.optJSONArray("variants") ?: JSONArray()
                if (variants.length() == 0 && m.optString("url").isNotEmpty()) {
                    variants.put(JSONObject().put("content_type", "video/mp4").put("url", m.optString("url")))
                }
                val urls = orderVariants(variants)
                if (urls.isEmpty()) return@mapNotNull null
                Media(
                    gif = m.optString("type") == "gif",
                    durationMs = (m.optDouble("duration", 0.0) * 1000).toLong().takeIf { it > 0 },
                    urls = urls,
                )
            }
    }

    private fun mediaOf(post: JSONObject): List<Media> {
        val details = post.optJSONArray("mediaDetails") ?: return emptyList()
        return (0 until details.length()).mapNotNull { details.optJSONObject(it) }
            .filter { it.optString("type") == "video" || it.optString("type") == "animated_gif" }
            .mapNotNull { m ->
                val info = m.optJSONObject("video_info") ?: return@mapNotNull null
                val urls = orderVariants(info.optJSONArray("variants") ?: JSONArray())
                if (urls.isEmpty()) return@mapNotNull null
                Media(
                    gif = m.optString("type") == "animated_gif",
                    durationMs = info.optLong("duration_millis").takeIf { it > 0 },
                    urls = urls,
                )
            }
    }

    /**
     * Ordena las variantes MP4 (las m3u8 se descartan). Un sticker mide 512 px, así que primero
     * va la más ligera cuyo lado corto llega a 480 px; después el resto de mejor a peor calidad.
     */
    internal fun orderVariants(variants: JSONArray): List<String> {
        data class V(val url: String, val bitrate: Long, val shortSide: Int?)
        val mp4 = (0 until variants.length()).mapNotNull { variants.optJSONObject(it) }
            .filter { it.optString("content_type") == "video/mp4" && it.optString("url").startsWith("http") }
            .map { v ->
                val url = v.optString("url")
                val size = SIZE.find(URL(url).path)?.groupValues
                V(url, v.optLong("bitrate"), size?.let { minOf(it[1].toInt(), it[2].toInt()) })
            }
            .sortedByDescending { it.bitrate }
        val preferred = mp4.filter { (it.shortSide ?: 0) >= 480 }.minByOrNull { it.bitrate }
        return (listOfNotNull(preferred) + mp4).map { it.url }.distinct()
    }

    /**
     * Valor `token` que pide `tweet-result`: `(id / 1e15 * π)` en base 36 sin ceros ni punto,
     * igual que `Number.prototype.toString(36)` de JavaScript (lo calcula así la web de X).
     */
    internal fun token(id: String): String =
        jsToString36(id.toDouble() / 1e15 * Math.PI).replace(Regex("(0+|\\.)"), "")

    /** `Number.prototype.toString(36)` de V8 para números positivos. */
    internal fun jsToString36(value: Double): String {
        val radix = 36
        val digits = "0123456789abcdefghijklmnopqrstuvwxyz"
        var integer = floor(value)
        var fraction = value - integer
        var delta = max(0.5 * (Math.nextUp(value) - value), Math.nextUp(0.0))
        val frac = StringBuilder()
        if (fraction >= delta) {
            while (true) {
                fraction *= radix
                delta *= radix
                val digit = fraction.toInt()
                frac.append(digits[digit])
                fraction -= digit
                if (fraction > 0.5 || (fraction == 0.5 && (digit and 1) == 1)) {
                    if (fraction + delta > 1) {
                        // Redondeo hacia arriba propagando el acarreo
                        var i = frac.length - 1
                        while (true) {
                            if (i < 0) { integer += 1; break }
                            val d = digits.indexOf(frac[i])
                            if (d + 1 < radix) { frac.setCharAt(i, digits[d + 1]); frac.setLength(i + 1); break }
                            i--
                        }
                        break
                    }
                }
                if (fraction < delta) break
            }
        }
        val sb = StringBuilder()
        var n = integer
        if (n == 0.0) sb.append('0')
        while (n >= 1) {
            val d = (n % radix).toInt()
            sb.append(digits[d])
            n = floor(n / radix)
        }
        sb.reverse()
        if (frac.isNotEmpty()) sb.append('.').append(frac)
        return sb.toString()
    }

    // ---------------- HTTP ----------------

    /** Sigue un enlace corto (t.co) hasta el post. Los demás enlaces se devuelven tal cual. */
    private fun resolveShortLink(link: String): String {
        if (statusOf(link) != null) return link
        var url = link
        repeat(5) {
            val c = HttpVideo.open(url, accept = "text/html")
            val code = c.responseCode
            val next = c.getHeaderField("Location")
            c.disconnect()
            if (code !in 300..399 || next == null) return url
            url = URL(URL(url), next).toString()
            if (statusOf(url) != null) return url
        }
        return url
    }

    /** Vídeos del post: primero el servicio de X; si X lo rechaza, FxTwitter. */
    private fun fetchInfo(id: String): PostInfo {
        val syndication = runCatching { fetchSyndication(id) }.getOrNull()
        if (syndication != null) {
            runCatching { parse(syndication, id) }.onSuccess { return it }
        }
        return parseFx(fetchFx(id), id)
    }

    /** `tweet-result` de X, o null si no responde bien (desde dic. 2026 suele dar 403). */
    private fun fetchSyndication(id: String): String? {
        val url = "https://cdn.syndication.twimg.com/tweet-result?id=$id&token=${token(id)}&lang=es"
        val c = HttpVideo.open(url, accept = "application/json")
        try {
            if (c.responseCode != 200) return null
            return c.inputStream.bufferedReader().use { it.readText() }
        } finally {
            c.disconnect()
        }
    }

    private fun fetchFx(id: String): String {
        val c = HttpVideo.open("https://api.fxtwitter.com/status/$id", accept = "application/json")
        try {
            val code = c.responseCode
            // En los errores (404 no existe, 401 privada…) el cuerpo también es JSON con "code"
            val stream = if (code in 200..299) c.inputStream else c.errorStream
                ?: throw TwitterException("No se pudo obtener el post ($code)")
            val body = stream.bufferedReader().use { it.readText() }
            if (code !in 200..299 && !body.trimStart().startsWith("{")) {
                throw TwitterException("No se pudo obtener el post ($code)")
            }
            return body
        } finally {
            c.disconnect()
        }
    }
}
