package com.example

import com.example.update.AppUpdater
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AppUpdaterTest {

    @Test
    fun `compares semantic versions accurately`() {
        assertTrue(AppUpdater.isNewerVersion("v1.2.0", "1.1.0"))
        assertTrue(AppUpdater.isNewerVersion("v1.10.0", "1.2.0"))
        assertTrue(AppUpdater.isNewerVersion("2.0.0", "1.9.9"))
        assertFalse(AppUpdater.isNewerVersion("v1.1.0", "1.1.0"))
        assertFalse(AppUpdater.isNewerVersion("v1.0.9", "1.1.0"))
    }

    @Test
    fun `parses GitHub latest release JSON with apk asset and changelog`() {
        val sampleJson =
            """
            {
              "tag_name": "v1.2.0",
              "body": "- Улучшено распознавание\n- Исправлены ошибки",
              "assets": [
                {
                  "name": "VisionClick-v1.2.0.apk",
                  "browser_download_url": "https://github.com/Allen-Walker666/VisionClick/releases/download/v1.2.0/VisionClick-v1.2.0.apk"
                }
              ]
            }
            """.trimIndent()

        val release = AppUpdater.parseReleaseJson(sampleJson)
        assertNotNull(release)
        assertEquals("1.2.0", release!!.versionName)
        assertEquals("v1.2.0", release.tagName)
        assertTrue(release.releaseNotes.contains("Улучшено распознавание"))
        assertEquals(
            "https://github.com/Allen-Walker666/VisionClick/releases/download/v1.2.0/VisionClick-v1.2.0.apk",
            release.downloadUrl,
        )
    }

    @Test
    fun `parses GitHub releases array fallback including pre-releases`() {
        val releasesArrayJson =
            """
            [
              {
                "tag_name": "v1.3.0-beta.1",
                "prerelease": true,
                "body": "Бета-релиз",
                "assets": [
                  {
                    "name": "VisionClick-v1.3.0-beta.1.apk",
                    "browser_download_url": "https://github.com/Allen-Walker666/VisionClick/releases/download/v1.3.0-beta.1/VisionClick-v1.3.0-beta.1.apk"
                  }
                ]
              }
            ]
            """.trimIndent()

        val release = AppUpdater.parseReleasesArrayJson(releasesArrayJson)
        assertNotNull(release)
        assertEquals("1.3.0", release!!.versionName)
        assertEquals("v1.3.0-beta.1", release.tagName)
        assertTrue(AppUpdater.isNewerVersion(release.versionName, "1.2.0"))
    }

    @Test
    fun `returns null for empty releases array and exposes expected Russian not-found message`() {
        assertNull(AppUpdater.parseReleasesArrayJson("[]"))
        assertEquals(
            "Релизы не найдены (проверьте, что репозиторий Public и создан Release)",
            AppUpdater.RELEASES_NOT_FOUND_MESSAGE,
        )
    }
}
