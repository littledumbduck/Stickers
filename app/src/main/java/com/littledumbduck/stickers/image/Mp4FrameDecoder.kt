package com.littledumbduck.stickers.image

import android.graphics.Bitmap
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Plan B para vídeos MP4 (H.264) que el lector del sistema no sabe abrir, como los "GIF" de X en
 * algunos móviles ("? fotogramas"): el MP4 se lee aquí mismo (tabla de muestras de la pista de
 * vídeo) y solo se usa el decodificador H.264 del móvil ([MediaCodec]), que es el mismo con el que
 * se ven el resto de vídeos. Pensado para clips cortos: se decodifica entero de una vez.
 * Bloqueante: usar desde Dispatchers.IO.
 */
object Mp4FrameDecoder {

    /** Muestras (fotogramas comprimidos) de la pista H.264 de un MP4. */
    class Track(
        val width: Int,
        val height: Int,
        val timescale: Long,
        val durationTicks: Long,
        /** SPS y PPS (sin prefijo). */
        val sps: List<ByteArray>,
        val pps: List<ByteArray>,
        /** Bytes de la longitud que precede a cada NAL (normalmente 4). */
        val nalLengthSize: Int,
        val offsets: LongArray,
        val sizes: IntArray,
        val dts: LongArray,
        val pts: LongArray,
        val sync: BooleanArray,
    ) {
        val count get() = sizes.size
    }

    /** Como mucho estos fotogramas se guardan en memoria (los de más se agrupan). */
    private const val MAX_FRAMES = 90

    /** Decodifica el vídeo de [file]; null si no es un MP4 H.264 que se pueda leer así. */
    fun decode(file: File, maxDim: Int = ImageLoader.MAX_ANIMATED_DIMENSION): EditImage? {
        val track = RandomAccessFile(file, "r").use { parse(it) } ?: return null
        if (track.count == 0) return null
        val decoded = RandomAccessFile(file, "r").use { decodeFrames(it, track, maxDim) }
        if (decoded.isEmpty()) return null
        return toEditImage(decoded, track)
    }

    // ---------------- Lectura del MP4 ----------------

    private class Box(val type: String, val start: Long, val bodyStart: Long, val end: Long)

    private fun boxes(f: RandomAccessFile, from: Long, to: Long): List<Box> {
        val out = mutableListOf<Box>()
        var o = from
        while (o + 8 <= to) {
            f.seek(o)
            var size = f.readInt().toLong() and 0xffffffffL
            val type = ByteArray(4).also { f.readFully(it) }.toString(Charsets.US_ASCII)
            var header = 8L
            if (size == 1L) { size = f.readLong(); header = 16 }
            if (size == 0L) size = to - o
            if (size < header || o + size > to) break
            out += Box(type, o, o + header, o + size)
            o += size
        }
        return out
    }

    private fun RandomAccessFile.bytes(box: Box): ByteBuffer {
        val len = (box.end - box.bodyStart).toInt()
        require(len in 0..(32 * 1024 * 1024)) { "Caja demasiado grande" }
        seek(box.bodyStart)
        return ByteBuffer.wrap(ByteArray(len).also { readFully(it) })
    }

    private fun List<Box>.find(type: String) = firstOrNull { it.type == type }

    /** Tabla de muestras de la primera pista de vídeo H.264, o null. */
    fun parse(f: RandomAccessFile): Track? {
        val moov = boxes(f, 0, f.length()).find("moov") ?: return null
        for (trak in boxes(f, moov.bodyStart, moov.end).filter { it.type == "trak" }) {
            val mdia = boxes(f, trak.bodyStart, trak.end).find("mdia") ?: continue
            val mdiaBoxes = boxes(f, mdia.bodyStart, mdia.end)
            val hdlr = mdiaBoxes.find("hdlr")?.let { f.bytes(it) } ?: continue
            if (String(hdlr.array(), 8, 4, Charsets.US_ASCII) != "vide") continue
            val mdhd = mdiaBoxes.find("mdhd")?.let { f.bytes(it) } ?: continue
            val (timescale, duration) = if (mdhd.get(0).toInt() == 1) {
                (mdhd.getInt(20).toLong() and 0xffffffffL) to mdhd.getLong(24)
            } else {
                (mdhd.getInt(12).toLong() and 0xffffffffL) to (mdhd.getInt(16).toLong() and 0xffffffffL)
            }
            val minf = mdiaBoxes.find("minf") ?: continue
            val stbl = boxes(f, minf.bodyStart, minf.end).find("stbl") ?: continue
            return parseStbl(f, boxes(f, stbl.bodyStart, stbl.end), max(1, timescale), duration)
        }
        return null
    }

    private fun parseStbl(f: RandomAccessFile, stbl: List<Box>, timescale: Long, duration: Long): Track? {
        // stsd → avc1 → avcC
        val stsd = stbl.find("stsd")?.let { f.bytes(it) } ?: return null
        if (stsd.getInt(4) < 1) return null
        val entryType = String(stsd.array(), 12, 4, Charsets.US_ASCII)
        if (entryType != "avc1" && entryType != "avc3") return null
        val entryStart = 8
        val entrySize = stsd.getInt(entryStart)
        val width = stsd.getShort(entryStart + 32).toInt() and 0xffff
        val height = stsd.getShort(entryStart + 34).toInt() and 0xffff
        // Cajas hijas de la entrada visual (tras 78 bytes de cabecera de muestra visual)
        var o = entryStart + 8 + 78
        var avcC: ByteBuffer? = null
        while (o + 8 <= entryStart + entrySize && o + 8 <= stsd.limit()) {
            val size = stsd.getInt(o)
            val type = String(stsd.array(), o + 4, 4, Charsets.US_ASCII)
            if (size < 8) break
            if (type == "avcC") avcC = ByteBuffer.wrap(stsd.array(), o + 8, size - 8).slice()
            o += size
        }
        val c = avcC ?: return null
        val nalLengthSize = (c.get(4).toInt() and 3) + 1
        var p = 5
        val sps = mutableListOf<ByteArray>()
        repeat(c.get(p++).toInt() and 0x1f) {
            val len = c.getShort(p).toInt() and 0xffff; p += 2
            sps += ByteArray(len).also { a -> for (i in 0 until len) a[i] = c.get(p + i) }; p += len
        }
        val pps = mutableListOf<ByteArray>()
        repeat(c.get(p++).toInt() and 0xff) {
            val len = c.getShort(p).toInt() and 0xffff; p += 2
            pps += ByteArray(len).also { a -> for (i in 0 until len) a[i] = c.get(p + i) }; p += len
        }
        if (sps.isEmpty() || pps.isEmpty()) return null

        // Tamaños
        val stsz = stbl.find("stsz")?.let { f.bytes(it) } ?: return null
        val fixed = stsz.getInt(4)
        val count = stsz.getInt(8)
        if (count <= 0) return null
        val sizes = IntArray(count) { if (fixed != 0) fixed else stsz.getInt(12 + it * 4) }

        // Posiciones: stsc + stco/co64
        val chunkOffsets: LongArray = stbl.find("stco")?.let { f.bytes(it) }?.let { b ->
            LongArray(b.getInt(4)) { b.getInt(8 + it * 4).toLong() and 0xffffffffL }
        } ?: stbl.find("co64")?.let { f.bytes(it) }?.let { b ->
            LongArray(b.getInt(4)) { b.getLong(8 + it * 8) }
        } ?: return null
        val stsc = stbl.find("stsc")?.let { f.bytes(it) } ?: return null
        val stscCount = stsc.getInt(4)
        val firstChunk = IntArray(stscCount) { stsc.getInt(8 + it * 12) }
        val perChunk = IntArray(stscCount) { stsc.getInt(12 + it * 12) }
        val offsets = LongArray(count)
        var sample = 0
        for (chunk in chunkOffsets.indices) {
            val chunkNumber = chunk + 1
            var e = 0
            while (e + 1 < stscCount && firstChunk[e + 1] <= chunkNumber) e++
            var off = chunkOffsets[chunk]
            repeat(perChunk[e]) {
                if (sample < count) { offsets[sample] = off; off += sizes[sample]; sample++ }
            }
        }
        if (sample < count) return null

        // Tiempos: stts (decodificación) + ctts (presentación)
        val stts = stbl.find("stts")?.let { f.bytes(it) } ?: return null
        val dts = LongArray(count)
        var t = 0L
        sample = 0
        for (i in 0 until stts.getInt(4)) {
            val n = stts.getInt(8 + i * 8)
            val delta = stts.getInt(12 + i * 8).toLong() and 0xffffffffL
            repeat(n) { if (sample < count) { dts[sample++] = t; t += delta } }
        }
        val pts = dts.copyOf()
        stbl.find("ctts")?.let { f.bytes(it) }?.let { b ->
            sample = 0
            for (i in 0 until b.getInt(4)) {
                val n = b.getInt(8 + i * 8)
                val offset = b.getInt(12 + i * 8).toLong() // con signo en la versión 1
                repeat(n) { if (sample < count) { pts[sample] += offset; sample++ } }
            }
        }
        val sync = BooleanArray(count) { stbl.find("stss") == null }
        stbl.find("stss")?.let { f.bytes(it) }?.let { b ->
            for (i in 0 until b.getInt(4)) (b.getInt(8 + i * 4) - 1).takeIf { it in 0 until count }?.let { sync[it] = true }
        }
        return Track(width, height, timescale, max(duration, t), sps, pps, nalLengthSize, offsets, sizes, dts, pts, sync)
    }

    // ---------------- Decodificación ----------------

    private fun annexB(nals: List<ByteArray>): ByteBuffer {
        val out = ByteArrayOutputStream()
        for (n in nals) { out.write(START); out.write(n) }
        return ByteBuffer.wrap(out.toByteArray())
    }

    private val START = byteArrayOf(0, 0, 0, 1)

    /** Muestra AVCC (NAL con longitud delante) → Annex B (NAL con 00 00 00 01 delante). */
    internal fun toAnnexB(sample: ByteArray, lengthSize: Int): ByteArray {
        val out = ByteArrayOutputStream(sample.size + 16)
        var p = 0
        while (p + lengthSize <= sample.size) {
            var len = 0
            for (i in 0 until lengthSize) len = (len shl 8) or (sample[p + i].toInt() and 0xff)
            p += lengthSize
            if (len <= 0 || p + len > sample.size) break
            out.write(START)
            out.write(sample, p, len)
            p += len
        }
        return out.toByteArray()
    }

    private fun decodeFrames(f: RandomAccessFile, track: Track, maxDim: Int): List<Pair<Long, Bitmap>> {
        val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        val frames = mutableListOf<Pair<Long, Bitmap>>()
        try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, max(16, track.width), max(16, track.height)).apply {
                setByteBuffer("csd-0", annexB(track.sps))
                setByteBuffer("csd-1", annexB(track.pps))
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, (track.sizes.maxOrNull() ?: 0) * 2 + 1024)
            }
            codec.configure(format, null, null, 0)
            codec.start()
            val info = MediaCodec.BufferInfo()
            var next = 0
            var inputDone = false
            val deadline = System.currentTimeMillis() + 30_000
            while (System.currentTimeMillis() < deadline) {
                if (!inputDone) {
                    val idx = codec.dequeueInputBuffer(5_000)
                    if (idx >= 0) {
                        val buf = codec.getInputBuffer(idx)!!
                        buf.clear()
                        if (next >= track.count) {
                            codec.queueInputBuffer(idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            val raw = ByteArray(track.sizes[next])
                            f.seek(track.offsets[next]); f.readFully(raw)
                            val data = toAnnexB(raw, track.nalLengthSize)
                            buf.put(data)
                            val us = track.pts[next] * 1_000_000 / track.timescale
                            codec.queueInputBuffer(idx, 0, data.size, us, if (track.sync[next]) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                            next++
                        }
                    }
                }
                val out = codec.dequeueOutputBuffer(info, 5_000)
                if (out >= 0) {
                    if (info.size > 0) {
                        codec.getOutputImage(out)?.use { img -> frames += info.presentationTimeUs to toBitmap(img, maxDim) }
                    }
                    codec.releaseOutputBuffer(out, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
            }
        } finally {
            runCatching { codec.stop() }
            codec.release()
        }
        return frames.sortedBy { it.first }
    }

    /** YUV 4:2:0 (BT.601, rango limitado) → ARGB, reduciendo a [maxDim] por el lado mayor. */
    private fun toBitmap(img: Image, maxDim: Int): Bitmap {
        val crop = img.cropRect
        val w = crop.width()
        val h = crop.height()
        val s = min(1f, maxDim.toFloat() / max(w, h))
        val tw = max(1, (w * s).roundToInt())
        val th = max(1, (h * s).roundToInt())
        val (yp, up, vp) = img.planes
        val yBuf = yp.buffer; val uBuf = up.buffer; val vBuf = vp.buffer
        val px = IntArray(tw * th)
        for (ty in 0 until th) {
            val sy = crop.top + ty * h / th
            val yRow = sy * yp.rowStride
            val cRow = (sy / 2)
            for (tx in 0 until tw) {
                val sx = crop.left + tx * w / tw
                val yv = (yBuf.get(yRow + sx * yp.pixelStride).toInt() and 0xff) - 16
                val cx = sx / 2
                val u = (uBuf.get(cRow * up.rowStride + cx * up.pixelStride).toInt() and 0xff) - 128
                val v = (vBuf.get(cRow * vp.rowStride + cx * vp.pixelStride).toInt() and 0xff) - 128
                val c = 298 * max(0, yv)
                val r = ((c + 409 * v + 128) shr 8).coerceIn(0, 255)
                val g = ((c - 100 * u - 208 * v + 128) shr 8).coerceIn(0, 255)
                val b = ((c + 516 * u + 128) shr 8).coerceIn(0, 255)
                px[ty * tw + tx] = (0xff shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return Bitmap.createBitmap(px, tw, th, Bitmap.Config.ARGB_8888).copy(Bitmap.Config.ARGB_8888, true)
    }

    /** Fotogramas ordenados → [EditImage] con la duración de cada uno (agrupando si hay demasiados). */
    private fun toEditImage(frames: List<Pair<Long, Bitmap>>, track: Track): EditImage {
        val endUs = track.durationTicks * 1_000_000 / track.timescale
        val starts = frames.map { it.first }
        val durs = starts.indices.map { i ->
            val end = if (i + 1 < starts.size) starts[i + 1] else max(endUs, starts[i] + 40_000)
            max(10, ((end - starts[i]) / 1000).toInt())
        }
        if (frames.size <= MAX_FRAMES) return EditImage(frames.map { it.second }, durs)
        // Demasiados: se queda uno de cada grupo, sumando las duraciones
        val group = (frames.size + MAX_FRAMES - 1) / MAX_FRAMES
        val keptFrames = mutableListOf<Bitmap>()
        val keptDurs = mutableListOf<Int>()
        for (g in frames.indices step group) {
            keptFrames += frames[g].second
            keptDurs += (g until min(frames.size, g + group)).sumOf { durs[it] }
        }
        return EditImage(keptFrames, keptDurs)
    }
}
