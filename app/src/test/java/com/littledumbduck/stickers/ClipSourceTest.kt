package com.littledumbduck.stickers

import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.littledumbduck.stickers.image.ClipSource
import com.littledumbduck.stickers.image.EditImage
import com.littledumbduck.stickers.image.FramesClip
import com.littledumbduck.stickers.image.GifClip
import com.littledumbduck.stickers.image.Mp4
import com.littledumbduck.stickers.image.Mp4FrameDecoder
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class ClipSourceTest {

    private fun solid(c: Int) = Bitmap.createBitmap(20, 10, Bitmap.Config.ARGB_8888).apply { eraseColor(c) }

    private val clip = FramesClip(
        EditImage(listOf(solid(Color.RED), solid(Color.GREEN), solid(Color.BLUE)), listOf(100, 200, 300))
    )

    @Test
    fun framesClipTimeline() {
        assertEquals(600, clip.durationMs)
        assertEquals(2f, clip.aspect)
        assertEquals(0L, clip.snap(99))
        assertEquals(100L, clip.snap(250))
        assertEquals(300L, clip.snap(599))
        assertEquals(Color.GREEN, clip.frameAt(299, 512).getPixel(1, 1))
        assertEquals(Color.BLUE, clip.frameAt(300, 512).getPixel(1, 1))
    }

    @Test
    fun framesClipExtractKeepsOnlyOverlapOfEachFrame() {
        val part = clip.extract(50, 400)
        assertEquals(3, part.frames.size)
        assertEquals(listOf(50, 200, 100), part.durations)
        val single = clip.extract(320, 330)
        assertEquals(1, single.frames.size)
        assertEquals(Color.BLUE, single.first.getPixel(1, 1))
    }

    @Test
    fun gifClipFromFile() {
        val bytes = javaClass.classLoader!!.getResourceAsStream("three_frames.gif").readBytes()
        val gif = GifClip.create(bytes)
        // Robolectric no implementa android.graphics.Movie; en un móvil sí existe.
        assumeTrue("Movie no disponible en este entorno", gif != null)
        gif!!
        assertEquals(300, gif.durationMs)
        assertTrue(Color.green(gif.frameAt(150, 512).getPixel(5, 5)) > 200)
        val part = gif.extract(100, 300)
        assertEquals(200, part.durations.sum())
        assertTrue(Color.green(part.first.getPixel(5, 5)) > 200)
        assertTrue(Color.blue(part.frames.last().getPixel(5, 5)) > 200)
    }

    @Test
    fun openDetectsAnimatedFiles() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val dir = ctx.cacheDir
        fun res(name: String) = File(dir, name).apply {
            writeBytes(this@ClipSourceTest.javaClass.classLoader!!.getResourceAsStream(name).readBytes())
        }
        val webp = ClipSource.open(ctx, Uri.fromFile(res("pillow_anim.webp")))
        assertTrue(webp is FramesClip)
        assertEquals(600, webp!!.durationMs)
        val gif = ClipSource.open(ctx, Uri.fromFile(res("three_frames.gif")))
        assumeTrue("Movie no disponible en este entorno", gif != null)
        assertTrue(gif is GifClip)
    }

    /** Duración leída de la cabecera MP4 (como los "GIF" de X: un fotograma clave y fotogramas B). */
    @Test
    fun readsMp4DurationFromHeader() {
        val ms = javaClass.classLoader!!.getResourceAsStream("bframes_one_keyframe.mp4").use { Mp4.durationMs(it) }
        assertEquals(2240.0, ms!!.toDouble(), 80.0)
        assertEquals(null, Mp4.durationMs("no es un mp4".byteInputStream()))
    }

    /** Quitar la lista de edición deja un MP4 igual de válido y con la misma duración. */
    @Test
    fun stripsEditListsInPlace() {
        val f = File.createTempFile("gif", ".mp4")
        javaClass.classLoader!!.getResourceAsStream("bframes_one_keyframe.mp4").use { i -> f.outputStream().use { i.copyTo(it) } }
        val before = f.readBytes()
        assertTrue(String(before, Charsets.ISO_8859_1).contains("edts"))
        assertEquals(1, Mp4.stripEditLists(f))
        val after = f.readBytes()
        assertEquals(before.size, after.size)
        assertTrue(!String(after, Charsets.ISO_8859_1).contains("edts"))
        assertEquals(0, Mp4.stripEditLists(f))
        assertEquals(2240.0, f.inputStream().use { Mp4.durationMs(it) }!!.toDouble(), 80.0)
        f.delete()
    }

    /** El lector propio de MP4 saca las mismas muestras que ffprobe (tamaños, posiciones y tiempos). */
    @Test
    fun parsesMp4SampleTable() {
        val f = File.createTempFile("gif", ".mp4")
        javaClass.classLoader!!.getResourceAsStream("bframes_one_keyframe.mp4").use { i -> f.outputStream().use { i.copyTo(it) } }
        val t = java.io.RandomAccessFile(f, "r").use { Mp4FrameDecoder.parse(it) }!!
        assertEquals(96, t.width)
        assertEquals(64, t.height)
        assertEquals(12800L, t.timescale)
        assertEquals(28, t.count)
        assertEquals(4162, t.sizes.sum())
        assertEquals(listOf(1749, 111, 12, 12), t.sizes.take(4))
        assertEquals(listOf(48L, 1797L, 1908L, 1920L), t.offsets.take(4).toList())
        assertEquals(listOf(0L, 3072L, 1024L, 2048L), t.pts.take(4).map { it - t.pts[0] })
        assertEquals(listOf(true, false, false), t.sync.take(3).toList())
        assertTrue(t.sps.isNotEmpty() && t.pps.isNotEmpty())
        assertEquals(4, t.nalLengthSize)
        // Las muestras pasan a Annex B (00 00 00 01 delante de cada NAL)
        val raw = ByteArray(t.sizes[0]).also { java.io.RandomAccessFile(f, "r").use { r -> r.seek(t.offsets[0]); r.readFully(it) } }
        val annexB = Mp4FrameDecoder.toAnnexB(raw, t.nalLengthSize)
        assertEquals(listOf<Byte>(0, 0, 0, 1), annexB.take(4))
        f.delete()
    }
}
