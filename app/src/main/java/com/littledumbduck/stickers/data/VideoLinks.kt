package com.littledumbduck.stickers.data

import java.io.File

/** Enlaces de vídeo admitidos (TikTok y X/Twitter): reconocerlos y descargarlos. */
object VideoLinks {

    enum class Source(val label: String) { TIKTOK("TikTok"), X("X") }

    data class Link(val url: String, val source: Source)

    data class Download(
        val file: File,
        val source: Source,
        /** Solo TikTok: no había versión sin marca de agua. */
        val watermarked: Boolean = false,
        /** Solo X: el post tiene más de un vídeo/GIF y se ha usado [mediaNumber]. */
        val mediaCount: Int = 1,
        val mediaNumber: Int = 1,
    )

    /** Primer enlace de TikTok o de X dentro de un texto (p. ej. lo que se comparte desde esas apps). */
    fun find(text: String?): Link? {
        if (text.isNullOrBlank()) return null
        val candidates = listOfNotNull(
            TikTokDownloader.findLink(text)?.let { Link(it, Source.TIKTOK) },
            TwitterDownloader.findLink(text)?.let { Link(it, Source.X) },
        )
        // Si hubiera los dos, el que aparece antes
        return candidates.minByOrNull { text.indexOf(it.url) }
    }

    /** Descarga en una subcarpeta de [cacheDir]. Bloqueante: usar desde Dispatchers.IO. */
    fun download(link: Link, cacheDir: File, onProgress: (Float?) -> Unit = {}): Download = when (link.source) {
        Source.TIKTOK -> TikTokDownloader.download(link.url, File(cacheDir, "tiktok"), onProgress)
            .let { Download(it.file, Source.TIKTOK, watermarked = it.watermarked) }
        Source.X -> TwitterDownloader.download(link.url, File(cacheDir, "x"), onProgress)
            .let { Download(it.file, Source.X, mediaCount = it.info.media.size, mediaNumber = it.info.media.indexOf(it.media) + 1) }
    }
}
