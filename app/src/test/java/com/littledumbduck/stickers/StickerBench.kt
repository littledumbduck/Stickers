package com.littledumbduck.stickers

import android.graphics.BitmapFactory
import com.littledumbduck.stickers.data.StickerBuilder
import com.littledumbduck.stickers.image.EditImage
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** Medida: fps que caben en 500 KB con fotogramas reales. Solo con BENCH_DIR=<carpeta con subcarpetas de PNG> (opcional BENCH_MQ=40,25 y BENCH_FRAME_MS=33). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class StickerBench {
    @Test
    fun bench() {
        val root = System.getenv("BENCH_DIR")
        assumeTrue(!root.isNullOrBlank())
        for (dir in File(root!!).listFiles()!!.filter { it.isDirectory }.sortedBy { it.name }) {
            val files = dir.listFiles()!!.filter { it.name.endsWith(".png") }.sorted()
            val frames = files.map { BitmapFactory.decodeFile(it.path).copy(android.graphics.Bitmap.Config.ARGB_8888, true) }
            val dur = (System.getenv("BENCH_FRAME_MS") ?: "33").toInt()
            for (mq in (System.getenv("BENCH_MQ") ?: "40").split(",").map { it.toInt() }) {
                val t0 = System.currentTimeMillis()
                val out = StickerBuilder.build(EditImage(frames, List(frames.size) { dur }), animatedPack = true, borderColor = null, borderWidth = 0, minQuality = mq)
                println("BENCH ${dir.name} mq=$mq: ${out.report?.summary()} bytes=${out.webp.size} ms=${System.currentTimeMillis() - t0}")
                File(System.getenv("BENCH_OUT") ?: "build", "${dir.name}_mq$mq.webp").writeBytes(out.webp)
            }
        }
    }
}
