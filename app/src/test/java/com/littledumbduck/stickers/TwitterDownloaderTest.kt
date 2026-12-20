package com.littledumbduck.stickers

import com.littledumbduck.stickers.data.TwitterDownloader
import com.littledumbduck.stickers.data.VideoLinks
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TwitterDownloaderTest {

    private fun variant(url: String, bitrate: Int? = null, type: String = "video/mp4") = JSONObject()
        .put("content_type", type)
        .put("url", url)
        .apply { bitrate?.let { put("bitrate", it) } }

    private fun video(vararg variants: JSONObject, type: String = "video", durationMs: Long = 9301) = JSONObject()
        .put("type", type)
        .put("video_info", JSONObject().put("duration_millis", durationMs).put("variants", JSONArray(variants.toList())))

    /** Respuesta con la misma estructura que `tweet-result` (datos inventados). */
    private fun post(vararg media: JSONObject, extra: JSONObject.() -> Unit = {}) = JSONObject()
        .put("__typename", "Tweet")
        .put("id_str", "1585341984679469056")
        .put("text", "prueba https://t.co/abc")
        .put("user", JSONObject().put("screen_name", "alguien"))
        .put("mediaDetails", JSONArray(media.toList()))
        .apply(extra)

    private val sampleVideo = video(
        variant("https://video.twimg.com/ext_tw_video/1/pu/pl/abc.m3u8?tag=14", type = "application/x-mpegURL"),
        variant("https://video.twimg.com/ext_tw_video/1/pu/vid/480x270/a.mp4?tag=14", 256000),
        variant("https://video.twimg.com/ext_tw_video/1/pu/vid/640x360/b.mp4?tag=14", 832000),
        variant("https://video.twimg.com/ext_tw_video/1/pu/vid/1280x720/c.mp4?tag=14", 2176000),
        variant("https://video.twimg.com/ext_tw_video/1/pu/vid/1920x1080/d.mp4?tag=14", 10368000),
    )

    private val sampleGif = video(
        variant("https://video.twimg.com/tweet_video/GIFGIF.mp4", 0),
        type = "animated_gif",
        durationMs = 0,
    )

    @Test
    fun prefersLightestVariantThatIsBigEnoughForASticker() {
        val info = TwitterDownloader.parse(post(sampleVideo).toString(), "1")
        assertEquals("1585341984679469056", info.id)
        assertEquals("alguien", info.author)
        val m = info.media.single()
        assertFalse(m.gif)
        assertEquals(9301L, m.durationMs)
        assertEquals(
            listOf(
                "https://video.twimg.com/ext_tw_video/1/pu/vid/1280x720/c.mp4?tag=14",
                "https://video.twimg.com/ext_tw_video/1/pu/vid/1920x1080/d.mp4?tag=14",
                "https://video.twimg.com/ext_tw_video/1/pu/vid/640x360/b.mp4?tag=14",
                "https://video.twimg.com/ext_tw_video/1/pu/vid/480x270/a.mp4?tag=14",
            ),
            m.urls,
        )
    }

    @Test
    fun gifsAndSeveralVideos() {
        val info = TwitterDownloader.parse(post(sampleVideo, JSONObject().put("type", "photo"), sampleGif).toString(), "1")
        assertEquals(2, info.media.size)
        val gif = TwitterDownloader.pick(info, 2)
        assertTrue(gif.gif)
        assertNull(gif.durationMs)
        assertEquals(listOf("https://video.twimg.com/tweet_video/GIFGIF.mp4"), gif.urls)
        // Sin índice o fuera de rango: el primero
        assertFalse(TwitterDownloader.pick(info, null).gif)
        assertFalse(TwitterDownloader.pick(info, 7).gif)
    }

    @Test
    fun usesQuotedPostWhenTheOuterOneHasNoVideo() {
        val quoted = post(sampleGif).put("id_str", "99").put("user", JSONObject().put("screen_name", "otro"))
        val info = TwitterDownloader.parse(post { put("quoted_tweet", quoted) }.toString(), "1")
        assertEquals("99", info.id)
        assertEquals("otro", info.author)
        assertTrue(info.media.single().gif)
    }

    @Test
    fun explainsErrors() {
        fun message(json: String) = runCatching { TwitterDownloader.parse(json, "1") }.exceptionOrNull()?.message
        assertTrue(message(post(JSONObject().put("type", "photo")).toString())!!.contains("solo tiene fotos"))
        assertEquals("Este post no tiene ningún vídeo ni GIF", message(post().toString()))
        assertTrue(
            message(
                JSONObject().put("__typename", "TweetTombstone")
                    .put("tombstone", JSONObject().put("text", JSONObject().put("text", "Age-restricted adult content.")))
                    .toString()
            )!!.contains("sesión")
        )
        assertTrue(message("<!DOCTYPE html>")!!.contains("Inténtalo de nuevo"))
    }

    /** Respuesta con la estructura de `api.fxtwitter.com/status/{id}` (datos inventados). */
    private fun fxPost(vararg media: JSONObject, extra: JSONObject.() -> Unit = {}) = JSONObject()
        .put("code", 200)
        .put("message", "OK")
        .put(
            "tweet",
            JSONObject()
                .put("id", "1585341984679469056")
                .put("text", "prueba")
                .put("author", JSONObject().put("screen_name", "alguien"))
                .put("media", JSONObject().put("all", JSONArray(media.toList())))
                .apply(extra),
        )

    private fun fxMedia(type: String, durationS: Double, vararg variants: JSONObject) = JSONObject()
        .put("type", type)
        .put("duration", durationS)
        .put("url", variants.lastOrNull()?.optString("url"))
        .put("variants", JSONArray(variants.toList()))

    @Test
    fun fxTwitterVideosAndGifs() {
        val video = fxMedia(
            "video", 9.301,
            variant("https://video.twimg.com/ext_tw_video/1/pu/pl/abc.m3u8?tag=14", type = "application/x-mpegURL"),
            variant("https://video.twimg.com/ext_tw_video/1/pu/vid/480x270/a.mp4?tag=14", 256000),
            variant("https://video.twimg.com/ext_tw_video/1/pu/vid/1280x720/c.mp4?tag=14", 2176000),
        )
        val gif = fxMedia("gif", 0.0, variant("https://video.twimg.com/tweet_video/GIFGIF.mp4", 0))
        val photo = JSONObject().put("type", "photo").put("url", "https://pbs.twimg.com/media/x.jpg")
        val info = TwitterDownloader.parseFx(fxPost(video, photo, gif).toString(), "1")
        assertEquals("1585341984679469056", info.id)
        assertEquals("alguien", info.author)
        assertEquals(2, info.media.size)
        val v = info.media[0]
        assertFalse(v.gif)
        assertEquals(9301L, v.durationMs)
        assertEquals(
            listOf(
                "https://video.twimg.com/ext_tw_video/1/pu/vid/1280x720/c.mp4?tag=14",
                "https://video.twimg.com/ext_tw_video/1/pu/vid/480x270/a.mp4?tag=14",
            ),
            v.urls,
        )
        val g = TwitterDownloader.pick(info, 2)
        assertTrue(g.gif)
        assertNull(g.durationMs)
        assertEquals(listOf("https://video.twimg.com/tweet_video/GIFGIF.mp4"), g.urls)
    }

    @Test
    fun fxTwitterQuotedPostAndErrors() {
        val quoted = fxPost(fxMedia("gif", 0.0, variant("https://video.twimg.com/tweet_video/Q.mp4", 0)))
            .getJSONObject("tweet").put("id", "99").put("author", JSONObject().put("screen_name", "otro"))
        val info = TwitterDownloader.parseFx(fxPost { put("quote", quoted) }.toString(), "1")
        assertEquals("99", info.id)
        assertEquals("otro", info.author)
        assertTrue(info.media.single().gif)

        fun message(json: String) = runCatching { TwitterDownloader.parseFx(json, "1") }.exceptionOrNull()?.message
        assertEquals("Este post no tiene ningún vídeo ni GIF", message(fxPost().toString()))
        assertTrue(
            message(
                fxPost { put("media", JSONObject().put("photos", JSONArray().put(JSONObject()))) }.toString()
            )!!.contains("solo tiene fotos")
        )
        assertTrue(message("""{"code":404,"message":"NOT_FOUND","tweet":null}""")!!.contains("no existe"))
        assertTrue(message("""{"code":401,"message":"PRIVATE_TWEET","tweet":null}""")!!.contains("privada"))
        assertTrue(message("<!DOCTYPE html>")!!.contains("Inténtalo de nuevo"))
    }

    @Test
    fun findsLinksAndStatusIds() {
        assertEquals(
            "https://x.com/alguien/status/1585341984679469056?s=46&t=abc",
            TwitterDownloader.findLink("Mira https://x.com/alguien/status/1585341984679469056?s=46&t=abc."),
        )
        assertEquals("https://t.co/D68z4K2wq7", TwitterDownloader.findLink("vídeo https://t.co/D68z4K2wq7"))
        assertNull(TwitterDownloader.findLink("https://x.com/alguien"))
        assertNull(TwitterDownloader.findLink("https://youtube.com/watch?v=x"))

        assertEquals("123456" to null, TwitterDownloader.statusOf("https://twitter.com/a/status/123456"))
        assertEquals("123456" to 2, TwitterDownloader.statusOf("https://mobile.twitter.com/a/status/123456/video/2"))
        assertEquals("123456" to null, TwitterDownloader.statusOf("https://x.com/i/web/status/123456"))
        assertEquals("123456" to 1, TwitterDownloader.statusOf("https://fxtwitter.com/a/status/123456/photo/1"))
        assertNull(TwitterDownloader.statusOf("https://t.co/abc"))
    }

    @Test
    fun recognisesBothSources() {
        assertEquals(VideoLinks.Source.X, VideoLinks.find("https://x.com/a/status/1")?.source)
        assertEquals(VideoLinks.Source.TIKTOK, VideoLinks.find("https://vm.tiktok.com/ZMabc/")?.source)
        assertEquals(
            VideoLinks.Source.TIKTOK,
            VideoLinks.find("primero https://vm.tiktok.com/ZMabc/ luego https://x.com/a/status/1")?.source,
        )
        assertNull(VideoLinks.find("hola"))
    }

    /** El mismo valor que calcula la web de X con JavaScript. */
    @Test
    fun tokenMatchesJavaScript() {
        assertEquals("3uchycv2wqc", TwitterDownloader.token("1585341984679469056"))
        assertEquals("0.4", TwitterDownloader.jsToString36(0.1111111111111111))
        assertEquals("10", TwitterDownloader.jsToString36(36.0))
        assertEquals("3f.gez4w97ry", TwitterDownloader.jsToString36(123.456))
        assertEquals("0.0000c3ctzc0gbn5", TwitterDownloader.jsToString36(2e-7))
    }

    /** Descarga real: solo con X_LIVE_URL definido (no se ejecuta en una compilación normal). */
    @Test
    fun liveDownload() {
        val url = System.getProperty("xLiveUrl")
        assumeTrue("Sin X_LIVE_URL", !url.isNullOrBlank())
        val dir = File(System.getProperty("snapshotDir") ?: "build", "x-live")
        val progress = mutableListOf<Float?>()
        val r = TwitterDownloader.download(url!!, dir) { progress += it }
        println("X id=${r.info.id} autor=${r.info.author} gif=${r.media.gif} vídeos=${r.info.media.size} bytes=${r.file.length()} archivo=${r.file}")
        assertTrue(r.file.length() > 10_000)
        assertTrue(progress.isNotEmpty())
    }
}
