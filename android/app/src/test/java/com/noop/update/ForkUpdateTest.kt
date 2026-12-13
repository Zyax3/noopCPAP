package com.noop.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ForkUpdateTest {

    @Test
    fun buildNumberComesFromTheForkTagOnly() {
        assertEquals(57, ForkUpdate.buildOf("cpap-build-57"))
        assertNull(ForkUpdate.buildOf("v12.1.0"))
        assertNull(ForkUpdate.buildOf("cpap-build-"))
    }

    @Test
    fun parsesTheReleasesApi_andPicksTheApkAsset() {
        val json = """
            {"tag_name":"cpap-build-58","name":"noopCPAP Build 58","html_url":"https://github.com/Zyax3/noopCPAP/releases/tag/cpap-build-58",
             "body":"feat: something new\n\nVersion 12.1.0-cpap.58",
             "assets":[{"name":"notes.txt","browser_download_url":"https://x/notes.txt"},
                       {"name":"noopCPAP-build-58.apk","browser_download_url":"https://x/noopCPAP-build-58.apk"}]}
        """.trimIndent()
        val r = ForkUpdate.parse(json)!!
        assertEquals(58, r.build)
        assertEquals("noopCPAP Build 58", r.title)
        assertEquals("https://x/noopCPAP-build-58.apk", r.apkUrl)
        assertEquals("https://github.com/Zyax3/noopCPAP/releases/tag/cpap-build-58", r.pageUrl)
    }

    @Test
    fun upstreamReleaseIsIgnored() {
        assertNull(ForkUpdate.parse("""{"tag_name":"v12.2.0","name":"NOOP 12.2.0","html_url":"u","assets":[]}"""))
    }
}
