package io.github.korenkrita.simulsub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * The download's decision points, kept as pure functions so they can be checked without a network: the mirror
 * fallback ([AsrModels.firstSuccessful]), where a resume starts ([AsrModels.resumeOffset]), what a server's answer
 * means for the file ([AsrModels.writeFrom]) and how much room a download wants ([AsrModels.spaceNeeded]).
 */
class AsrDownloadTest {
    @Test fun `a failing mirror is skipped for the next one`() {
        val tried = mutableListOf<String>()
        val got = AsrModels.firstSuccessful(listOf("https://a", "https://b", "https://c")) { u ->
            tried += u
            if (u != "https://b") throw IOException("$u 不通")
            u
        }
        assertEquals("https://b", got)
        assertEquals(listOf("https://a", "https://b"), tried) // the third is never asked once one answers
    }

    @Test fun `all mirrors failing reports the last reason`() {
        val e = assertThrows(IOException::class.java) {
            AsrModels.firstSuccessful(listOf("https://a", "https://b")) { u -> throw IOException("$u 不通") }
        }
        assertTrue(e.message!!, e.message!!.contains("https://b 不通"))
    }

    @Test fun `a cancel stops instead of trying the next mirror`() {
        var calls = 0
        val e = assertThrows(IOException::class.java) {
            AsrModels.firstSuccessful(listOf("https://a", "https://b")) {
                calls++
                throw AsrModels.CancelledDownload()
            }
        }
        assertEquals(1, calls)
        assertEquals("已取消", e.message)
    }

    @Test fun `a part shorter than the file resumes where it stopped`() {
        assertEquals(120L, AsrModels.resumeOffset(120L, 1000L))
        assertEquals(0L, AsrModels.resumeOffset(0L, 1000L))
        assertEquals(0L, AsrModels.resumeOffset(1000L, 1000L)) // not short: start over rather than trust it
        assertEquals(0L, AsrModels.resumeOffset(2000L, 1000L))
    }

    @Test fun `a 206 appends after the prefix, a 200 starts the file over`() {
        assertEquals(120L, AsrModels.writeFrom(206, 120L))
        assertEquals(0L, AsrModels.writeFrom(200, 120L))
    }

    @Test fun `a download wants its missing bytes plus 64 MB slack`() {
        val big = 300L * 1024 * 1024
        val small = 10L * 1024 * 1024
        assertEquals(big + small + 64L * 1024 * 1024, AsrModels.spaceNeeded(listOf(big, small)))
        assertEquals(64L * 1024 * 1024, AsrModels.spaceNeeded(emptyList()))
    }
}
