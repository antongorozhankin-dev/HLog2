package net.slvrprojects.hlog2.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReleaseCheckerTest {

    @Test
    fun detectsNewerVersions() {
        assertTrue(ReleaseChecker.isNewerVersion("0.7.0", "0.6.3"))
        assertTrue(ReleaseChecker.isNewerVersion("v0.7.0", "0.6.3"))
        assertTrue(ReleaseChecker.isNewerVersion("0.10.0", "0.9.9"))
        assertTrue(ReleaseChecker.isNewerVersion("1.0.0", "0.99.99"))
        assertTrue(ReleaseChecker.isNewerVersion("0.7.1", "0.7.0"))
    }

    @Test
    fun treatsSameAndOlderVersionsAsNotNewer() {
        assertFalse(ReleaseChecker.isNewerVersion("0.6.3", "0.6.3"))
        assertFalse(ReleaseChecker.isNewerVersion("v0.6.3", "0.6.3"))
        assertFalse(ReleaseChecker.isNewerVersion("0.6.2", "0.6.3"))
        assertFalse(ReleaseChecker.isNewerVersion("0.6.0", "0.6"))
    }

    @Test
    fun padsMissingVersionPartsWithZero() {
        assertTrue(ReleaseChecker.isNewerVersion("0.7", "0.6.3"))
        assertFalse(ReleaseChecker.isNewerVersion("0.6", "0.6.0"))
        assertFalse(ReleaseChecker.isNewerVersion("1", "1.0.0"))
    }

    @Test
    fun ignoresPrereleaseAndBuildSuffixes() {
        assertTrue(ReleaseChecker.isNewerVersion("v0.7.0-beta1", "0.6.3"))
        assertFalse(ReleaseChecker.isNewerVersion("0.7.0+5", "0.7.0"))
    }

    @Test
    fun parsesPublishedVersionFile() {
        val release = ReleaseChecker.parseRelease(
            """
            {
              "versionName": "0.8.3",
              "versionCode": 19,
              "tagName": "v0.8.3",
              "title": "Hlog2 0.8.3",
              "url": "https://github.com/antongorozhankin-dev/HLog2/releases/tag/v0.8.3"
            }
            """.trimIndent(),
        )
        assertTrue(release != null)
        release!!
        assertTrue(release.versionName == "0.8.3")
        assertTrue(release.tagName == "v0.8.3")
        assertTrue(release.title == "Hlog2 0.8.3")
        assertTrue(release.url.endsWith("/releases/tag/v0.8.3"))
    }

    @Test
    fun rejectsVersionFileWithoutVersion() {
        assertFalse(ReleaseChecker.parseRelease("{}") != null)
        assertFalse(ReleaseChecker.parseRelease("not json") != null)
    }

    @Test
    fun rejectsMalformedVersions() {
        assertFalse(ReleaseChecker.isNewerVersion("latest", "0.6.3"))
        assertFalse(ReleaseChecker.isNewerVersion("0.7.0", ""))
        assertFalse(ReleaseChecker.isNewerVersion("", "0.6.3"))
        assertFalse(ReleaseChecker.isNewerVersion("0.7.x", "0.6.3"))
    }
}
