package com.littledumbduck.stickers.image

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Movie
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import java.io.Closeable
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Fuente animada (vídeo, GIF o WebP animado) de la que se puede ver cualquier instante y extraer
 * un tramo [inicio, fin) como fotogramas editables. Las llamadas son bloqueantes y seguras entre
 * hilos: úsalas desde Dispatchers.IO.
 */
abstract class ClipSource : Closeable {
    /** Duración total en ms. */
    abstract val durationMs: Long

    /** Separación mínima entre dos fotogramas distintos (ms). */
    abstract val frameStepMs: Long

    /** Proporción ancho/alto de los fotogramas. */
    abstract val aspect: Float

    /** Instante "canónico" del fotograma que se ve en [t] (sirve como clave de caché y para ajustar). */
    open fun snap(t: Long): Long {
        val c = t.coerceIn(0, max(0, durationMs - 1))
        return (c / frameStepMs) * frameStepMs
    }

    /** Fotograma visible en el instante [timeMs], con el lado mayor como mucho [maxDim]. */
    abstract fun frameAt(timeMs: Long, maxDim: Int): Bitmap

    /** Fotogramas del tramo [startMs, endMs) a tamaño de edición. */
    abstract fun extract(startMs: Long, endMs: Long): EditImage

    /** Si la fuente es un vídeo, su URI para reproducirlo entero con el reproductor del sistema. */
    open val videoUri: Uri? get() = null

    /** Tramo inicial propuesto al abrir el clip. */
    open fun defaultRange(): Pair<Long, Long> = 0L to min(durationMs, MAX_CLIP_MS)

    override fun close() {}

    companion object {
        /** WhatsApp no admite stickers animados de más de 10 s. */
        const val MAX_CLIP_MS = 10_000L
        const val MIN_CLIP_MS = 200L

        /** Devuelve una fuente animada si [uri] es un vídeo, un GIF animado o un WebP animado. */
        fun open(context: Context, uri: Uri): ClipSource? {
            val resolver = context.contentResolver
            if (isVideo(context, uri)) {
                val video = runCatching { VideoClip(context, uri) }.getOrNull()?.takeIf { it.durationMs > 0 }
                if (video != null && runCatching { video.frameAt(0, 64) }.isSuccess) return video
                // El lector del sistema no ve la imagen (p. ej. "GIF" de X en algunos móviles):
                // se lee el MP4 aquí y solo se usa el decodificador H.264
                val decoded = runCatching { decodeOwn(context, uri) }.getOrNull()
                if (decoded != null) {
                    video?.close()
                    return FramesClip(decoded)
                }
                return video
            }
            val header = resolver.openInputStream(uri)?.use { s -> ByteArray(16).also { s.read(it) } } ?: return null
            val tag = String(header, 0, 4, Charsets.US_ASCII)
            val isWebp = tag == "RIFF" && String(header, 8, 4, Charsets.US_ASCII) == "WEBP"
            val isGif = tag == "GIF8"
            if (!isWebp && !isGif) return null
            val bytes = resolver.openInputStream(uri)?.use { it.readBytes() } ?: return null
            return if (isWebp) {
                WebpCodec.decodeAnimated(bytes, ImageLoader.MAX_ANIMATED_DIMENSION, ImageLoader.MAX_ANIMATED_FRAMES)
                    ?.takeIf { it.isAnimated }?.let { FramesClip(it) }
            } else {
                GifClip.create(bytes)
            }
        }

        private fun decodeOwn(context: Context, uri: Uri): EditImage? {
            if (uri.scheme == "file") return uri.path?.let { Mp4FrameDecoder.decode(java.io.File(it)) }
            val tmp = java.io.File.createTempFile("video", ".mp4", context.cacheDir)
            try {
                context.contentResolver.openInputStream(uri)?.use { i -> tmp.outputStream().use { i.copyTo(it) } } ?: return null
                return Mp4FrameDecoder.decode(tmp)
            } finally {
                tmp.delete()
            }
        }

        /**
         * ¿Es un vídeo? Por tipo MIME o, si no lo hay (archivos propios como las descargas de
         * TikTok o X), por la cabecera: caja "ftyp" de MP4/MOV o la firma de WebM/MKV.
         */
        fun isVideo(context: Context, uri: Uri): Boolean {
            val mime = context.contentResolver.getType(uri).orEmpty()
            if (mime.startsWith("video/")) return true
            if (mime.isNotEmpty()) return false
            val h = runCatching {
                context.contentResolver.openInputStream(uri)?.use { s -> ByteArray(12).also { s.read(it) } }
            }.getOrNull() ?: return false
            return String(h, 4, 4, Charsets.US_ASCII) == "ftyp" ||
                (h[0] == 0x1A.toByte() && h[1] == 0x45.toByte() && h[2] == 0xDF.toByte() && h[3] == 0xA3.toByte())
        }

        /** Paso entre fotogramas al extraer un tramo: denso en clips cortos, sin pasar del máximo. */
        internal fun extractStep(lengthMs: Long, minStepMs: Long) =
            max(minStepMs, (lengthMs + ImageLoader.MAX_ANIMATED_FRAMES - 1) / ImageLoader.MAX_ANIMATED_FRAMES)
    }
}

/** Vídeo leído con [MediaMetadataRetriever]. */
class VideoClip(context: Context, private val uri: Uri) : ClipSource() {
    private val retriever = MediaMetadataRetriever().apply { setDataSource(context, uri) }

    override val videoUri: Uri get() = uri

    // Algunos móviles no dan la duración de ciertos MP4 (p. ej. los "GIF" de X): se lee de la caja mvhd
    override val durationMs: Long =
        retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.takeIf { it > 0 }
            ?: runCatching { context.contentResolver.openInputStream(uri)?.use { Mp4.durationMs(it) } }.getOrNull()
            ?: 0L

    override val frameStepMs: Long = run {
        val count = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)?.toLongOrNull()
        } else null
        if (count != null && count > 0) (durationMs / count).coerceIn(10, 200) else 33L
    }

    override val aspect: Float = run {
        val w = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toFloatOrNull() ?: 1f
        val h = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toFloatOrNull() ?: 1f
        val rot = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
        if (rot % 180 != 0) h / w else w / h
    }

    /** Los vídeos suelen ser largos: se propone empezar con 5 s. */
    override fun defaultRange() = 0L to min(durationMs, 5_000L)

    private val frameCount: Int? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)?.toIntOrNull()?.takeIf { it > 0 }
        } else null

    /** Último fotograma leído, por si un instante concreto no se puede decodificar. */
    private var lastGood: Bitmap? = null

    /**
     * Algunos móviles no devuelven nada con OPTION_CLOSEST en vídeos con fotogramas B y un solo
     * fotograma clave (p. ej. los "GIF" de X). Se prueba por tiempo exacto, luego por índice de
     * fotograma (decodifica en orden, más fiable), luego el fotograma clave más cercano y, en último
     * caso, se repite el último fotograma leído.
     */
    @Synchronized
    override fun frameAt(timeMs: Long, maxDim: Int): Bitmap {
        val t = timeMs.coerceIn(0, max(0, durationMs - 1))
        val us = t * 1000
        var failure: Throwable? = null
        val bmp = sequenceOf(
            { byTime(us, MediaMetadataRetriever.OPTION_CLOSEST, maxDim) },
            { byIndex(t, maxDim) },
            { byTime(us, MediaMetadataRetriever.OPTION_PREVIOUS_SYNC, maxDim) },
            { byTime(us, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, maxDim) },
        ).firstNotNullOfOrNull { attempt ->
            runCatching { attempt() }.onFailure { failure = it }.getOrNull()
        }
            ?.let { argb(it) }
            ?.also { lastGood = it }
            ?: lastGood?.let { scaleDown(it, maxDim).copy(Bitmap.Config.ARGB_8888, true) }
            ?: error(
                "No se pudo leer el vídeo (${t} ms de ${durationMs} ms, ${frameCount ?: "?"} fotogramas" +
                    (failure?.let { ": ${it.javaClass.simpleName} ${it.message.orEmpty()}" } ?: ", sin imagen") + ")"
            )
        return bmp
    }

    private fun byTime(us: Long, option: Int, maxDim: Int): Bitmap? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            retriever.getScaledFrameAtTime(us, option, maxDim, maxDim)
        } else {
            retriever.getFrameAtTime(us, option)?.let { scaleDown(it, maxDim) }
        }

    private fun byIndex(timeMs: Long, maxDim: Int): Bitmap? {
        val count = frameCount ?: return null
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P || durationMs <= 0) return null
        val index = (timeMs * count / durationMs).toInt().coerceIn(0, count - 1)
        return retriever.getFrameAtIndex(index)?.let { scaleDown(it, maxDim) }
    }

    override fun extract(startMs: Long, endMs: Long): EditImage {
        val len = max(1, endMs - startMs)
        val step = extractStep(len, 100)
        val frames = mutableListOf<Bitmap>()
        val durations = mutableListOf<Int>()
        var t = startMs
        while (t < endMs) {
            frames += frameAt(t, ImageLoader.MAX_ANIMATED_DIMENSION)
            durations += min(step, endMs - t).toInt()
            t += step
        }
        return EditImage(frames, durations)
    }

    override fun close() = retriever.release()
}

/** GIF animado mediante [Movie] (la única API del sistema que permite elegir el instante). */
@Suppress("DEPRECATION")
class GifClip private constructor(private val movie: Movie) : ClipSource() {
    override val durationMs = movie.duration().toLong()
    override val frameStepMs = 20L
    override val aspect = movie.width().toFloat() / movie.height()

    @Synchronized
    override fun frameAt(timeMs: Long, maxDim: Int): Bitmap {
        val scale = min(1f, maxDim.toFloat() / max(movie.width(), movie.height()))
        val w = max(1, (movie.width() * scale).roundToInt())
        val h = max(1, (movie.height() * scale).roundToInt())
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.scale(w.toFloat() / movie.width(), h.toFloat() / movie.height())
        movie.setTime(timeMs.coerceIn(0, max(0, durationMs - 1)).toInt())
        movie.draw(c, 0f, 0f)
        return bmp
    }

    override fun extract(startMs: Long, endMs: Long): EditImage {
        val len = max(1, endMs - startMs)
        val step = extractStep(len, 60)
        val frames = mutableListOf<Bitmap>()
        val durations = mutableListOf<Int>()
        var t = startMs
        while (t < endMs) {
            frames += frameAt(t, ImageLoader.MAX_ANIMATED_DIMENSION)
            durations += min(step, endMs - t).toInt()
            t += step
        }
        return EditImage(frames, durations)
    }

    companion object {
        fun create(bytes: ByteArray): GifClip? {
            val movie = Movie.decodeByteArray(bytes, 0, bytes.size) ?: return null
            if (movie.duration() <= 0 || movie.width() <= 0 || movie.height() <= 0) return null
            return GifClip(movie)
        }
    }
}

/** Animación ya decodificada (WebP animado o un sticker guardado). Ajusta a sus fotogramas reales. */
class FramesClip(private val image: EditImage) : ClipSource() {
    private val starts: LongArray = LongArray(image.frames.size).also { arr ->
        var acc = 0L
        image.durations.forEachIndexed { i, d -> arr[i] = acc; acc += max(1, d) }
    }
    override val durationMs = image.durations.sumOf { max(1, it).toLong() }
    override val frameStepMs = max(1L, image.durations.minOf { max(1, it) }.toLong())
    override val aspect = image.width.toFloat() / image.height

    private fun indexAt(t: Long): Int {
        var i = starts.binarySearch(t.coerceIn(0, max(0, durationMs - 1)))
        if (i < 0) i = -i - 2
        return i.coerceIn(0, starts.lastIndex)
    }

    override fun snap(t: Long) = starts[indexAt(t)]

    override fun frameAt(timeMs: Long, maxDim: Int): Bitmap = scaleDown(image.frames[indexAt(timeMs)], maxDim)

    override fun extract(startMs: Long, endMs: Long): EditImage {
        val frames = mutableListOf<Bitmap>()
        val durations = mutableListOf<Int>()
        for (i in image.frames.indices) {
            val s = starts[i]
            val e = s + max(1, image.durations[i])
            val overlap = min(e, endMs) - max(s, startMs)
            if (overlap > 0) {
                frames += image.frames[i]
                durations += overlap.toInt()
            }
        }
        if (frames.isEmpty()) {
            frames += image.frames[indexAt(startMs)]
            durations += max(1, (endMs - startMs).toInt())
        }
        return EditImage(frames, durations)
    }
}

private fun scaleDown(bmp: Bitmap, maxDim: Int): Bitmap {
    val s = min(1f, maxDim.toFloat() / max(bmp.width, bmp.height))
    return if (s < 1f) Bitmap.createScaledBitmap(bmp, max(1, (bmp.width * s).roundToInt()), max(1, (bmp.height * s).roundToInt()), true)
    else bmp
}

private fun argb(bmp: Bitmap): Bitmap =
    if (bmp.config == Bitmap.Config.ARGB_8888 && bmp.isMutable) bmp else bmp.copy(Bitmap.Config.ARGB_8888, true)

/** Lectura mínima de la cabecera MP4 (por si el sistema no da la duración). */
object Mp4 {
    private val CONTAINERS = setOf("moov", "trak", "mdia")

    /**
     * Convierte las listas de edición (cajas `edts` de cada pista) en relleno (`free`), en el
     * propio archivo. Los "GIF" de X llevan una que, junto a los fotogramas B, hace que el lector de
     * vídeo de algunos Android ignore la pista de imagen ("No se pudo leer el vídeo"). Sin ella el
     * vídeo es el mismo, solo que empieza unas décimas antes. Devuelve cuántas se han quitado.
     */
    fun stripEditLists(file: java.io.File): Int = java.io.RandomAccessFile(file, "rw").use { f ->
        var count = 0
        fun walk(from: Long, to: Long, inside: Boolean) {
            var o = from
            while (o + 8 <= to) {
                f.seek(o)
                var size = f.readInt().toLong() and 0xffffffffL
                val typeBytes = ByteArray(4).also { f.readFully(it) }
                val type = typeBytes.toString(Charsets.US_ASCII)
                var header = 8L
                if (size == 1L) { size = f.readLong(); header = 16 }
                if (size == 0L) size = to - o
                if (size < header || o + size > to) return
                when {
                    inside && type == "edts" -> { f.seek(o + 4); f.write("free".toByteArray(Charsets.US_ASCII)); count++ }
                    type == "moov" || type == "trak" -> walk(o + header, o + size, inside = type == "trak")
                }
                o += size
            }
        }
        walk(0, f.length(), inside = false)
        count
    }

    /** Duración en ms según la caja mvhd (o la mdhd de la primera pista), o null. */
    fun durationMs(input: java.io.InputStream): Long? {
        val data = java.io.DataInputStream(java.io.BufferedInputStream(input))
        // Cajas de primer nivel: se salta todo hasta moov
        while (true) {
            val (type, size) = header(data) ?: return null
            if (type == "moov") {
                if (size > 16L * 1024 * 1024) return null
                val moov = ByteArray(size.toInt()).also { data.readFully(it) }
                return find(moov, 0, moov.size)
            }
            skipFully(data, size)
        }
    }

    /** Tipo y tamaño del contenido (sin la cabecera) de la siguiente caja. */
    private fun header(d: java.io.DataInputStream): Pair<String, Long>? {
        val size32 = try { d.readInt().toLong() and 0xffffffffL } catch (e: java.io.EOFException) { return null }
        val type = ByteArray(4).also { d.readFully(it) }.toString(Charsets.US_ASCII)
        val total = when (size32) {
            1L -> d.readLong()
            0L -> return type to Long.MAX_VALUE / 2
            else -> size32
        }
        val headerLen = if (size32 == 1L) 16 else 8
        if (total < headerLen) return null
        return type to (total - headerLen)
    }

    private fun skipFully(d: java.io.DataInputStream, n: Long) {
        var left = n
        while (left > 0) {
            val k = d.skip(left)
            if (k <= 0) { if (d.read() < 0) return; left-- } else left -= k
        }
    }

    private fun find(b: ByteArray, from: Int, to: Int): Long? {
        var o = from
        while (o + 8 <= to) {
            val size = java.nio.ByteBuffer.wrap(b, o, 4).int.toLong() and 0xffffffffL
            val type = String(b, o + 4, 4, Charsets.US_ASCII)
            if (size < 8 || o + size > to) return null
            val body = o + 8
            if (type == "mvhd" || type == "mdhd") {
                val buf = java.nio.ByteBuffer.wrap(b, body, (size - 8).toInt())
                val version = buf.get().toInt()
                buf.position(buf.position() + 3)
                val (scale, dur) = if (version == 1) {
                    buf.position(buf.position() + 16); buf.int.toLong() and 0xffffffffL to buf.long
                } else {
                    buf.position(buf.position() + 8); (buf.int.toLong() and 0xffffffffL) to (buf.int.toLong() and 0xffffffffL)
                }
                if (scale > 0 && dur > 0) return dur * 1000 / scale
            }
            if (type in CONTAINERS) find(b, body, (o + size).toInt())?.let { return it }
            o += size.toInt()
        }
        return null
    }
}
