package com.littledumbduck.stickers

import com.littledumbduck.stickers.data.UpdateChecker
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UpdateCheckerTest {

    private fun release(
        tag: String = "apk-12",
        prerelease: Boolean = false,
        assets: List<String> = listOf("Stickers.apk"),
        body: String = "Buscar actualizaciones en GitHub\n\n---\nDescarga Stickers.apk…",
    ) = JSONObject()
        .put("tag_name", tag)
        .put("name", "Stickers 1.7 (#12)")
        .put("prerelease", prerelease)
        .put("draft", false)
        .put("html_url", "https://github.com/littledumbduck/Stickers/releases/tag/$tag")
        .put("body", body)
        .put(
            "assets",
            JSONArray(assets.map {
                JSONObject().put("name", it).put("browser_download_url", "https://github.com/x/releases/download/$tag/$it")
            }),
        )
        .toString()

    @Test
    fun parsesLatestRelease() {
        val u = UpdateChecker.parseRelease(release())!!
        assertEquals(12, u.build)
        assertEquals("Stickers 1.7 (#12)", u.name)
        assertEquals("Buscar actualizaciones en GitHub", u.notes)
        assertEquals("https://github.com/x/releases/download/apk-12/Stickers.apk", u.apkUrl)
    }

    @Test
    fun ignoresPrereleasesAndReleasesWithoutApk() {
        assertNull(UpdateChecker.parseRelease(release(prerelease = true)))
        assertNull(UpdateChecker.parseRelease(release(assets = listOf("notas.txt"))))
        assertNull(UpdateChecker.parseRelease(release(tag = "v1.7")))
    }

    @Test
    fun buildNumberFromTag() {
        assertEquals(9, UpdateChecker.buildOf("apk-9"))
        assertEquals(123, UpdateChecker.buildOf("apk-123"))
        assertNull(UpdateChecker.buildOf("apk-"))
        assertNull(UpdateChecker.buildOf("1.7"))
    }

    @Test
    fun notesWithWindowsLineEndings() {
        assertEquals("Línea 1\nLínea 2", UpdateChecker.releaseNotes("Línea 1\r\nLínea 2\r\n\r\n---\r\nResto"))
        assertEquals("Sin separador", UpdateChecker.releaseNotes("  Sin separador \n"))
    }
}
