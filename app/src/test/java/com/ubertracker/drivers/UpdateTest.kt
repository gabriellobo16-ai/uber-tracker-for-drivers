package com.ubertracker.drivers

import com.ubertracker.drivers.update.Release
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateTest {
    private fun json(assets: String) = """{"tag_name":"v1.0.12","body":null,"assets":[$assets]}"""
    private val apk = """{"name":"app-debug.apk","size":42,"digest":"sha256:AB12","browser_download_url":"https://github.com/o/r/releases/download/v1.0.12/app-debug.apk"}"""

    @Test fun readsARelease() {
        val r = Release.parse(json("""{"name":"notes.txt","browser_download_url":"https://x/notes.txt"},$apk"""))!!
        assertEquals("1.0.12", r.version)
        assertEquals("", r.notes)
        assertEquals(42L, r.apkBytes)
        assertEquals("ab12", r.sha256)
    }

    @Test fun releasesWithoutAnApkAreIgnored() {
        assertNull(Release.parse(json("")))
        assertNull(Release.parse(json(apk.replace("https:", "http:"))))
    }

    @Test fun versionsCompareAsNumbers() {
        val r = Release.parse(json(apk))!!
        assertTrue(r.isNewerThan("1.0.9"))
        assertTrue(r.isNewerThan("1.0"))
        assertFalse(r.isNewerThan("1.0.12"))
        assertFalse(r.isNewerThan("1.1.0"))
    }
}
