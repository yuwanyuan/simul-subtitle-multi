package io.github.korenkrita.simulsub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * [AsrCatalog.init]'s cache read: no file is a clean first start, a good file carries its revision and age (a stamp
 * in the future is clamped so it cannot hold off the hourly refresh), and a file that does not parse throws — which
 * is what keeps `loaded` false so a half-written copy is retried on the next page open.
 */
class AsrCatalogCacheTest {
    @get:Rule val tmp = TemporaryFolder()

    private val manifest = """
        {"schemaVersion":1,"revision":"2026-10-19","models":[
          {"id":"m-1","label":"测试模型","streaming":true,"files":[
            {"local":"encoder.onnx","bytes":1,"sha256":"${"0".repeat(64)}","urls":["https://x/e"]},
            {"local":"decoder.onnx","bytes":1,"sha256":"${"0".repeat(64)}","urls":["https://x/d"]},
            {"local":"joiner.onnx","bytes":1,"sha256":"${"0".repeat(64)}","urls":["https://x/j"]},
            {"local":"tokens.txt","bytes":1,"sha256":"${"0".repeat(64)}","urls":["https://x/t"]}]}]}
    """.trimIndent()

    @Test fun `no cache file is a normal first start`() {
        assertNull(AsrCatalog.readCache(File(tmp.root, "asr-catalog.json")))
    }

    @Test fun `init before the cache path is set does not crash`() {
        // cacheFile is lateinit: a shell that never installed it must get a no-op, not an initialized-property error
        AsrCatalog.init()
        AsrCatalog.init()
    }

    @Test fun `a cached manifest carries its revision and age`() {
        val f = tmp.newFile("asr-catalog.json").apply { writeText(manifest) }
        val c = AsrCatalog.readCache(f)!!
        assertEquals("2026-10-19", c.revision)
        assertEquals("m-1", c.models.single().id)
        assertTrue(c.at <= System.currentTimeMillis())
        assertTrue(c.at > 0L)
    }

    @Test fun `a stamp in the future is clamped to now`() {
        val f = tmp.newFile("asr-catalog.json").apply { writeText(manifest) }
        f.setLastModified(System.currentTimeMillis() + 24 * 60 * 60 * 1000L)
        assertTrue(AsrCatalog.readCache(f)!!.at <= System.currentTimeMillis())
    }

    @Test fun `a half-written cache throws so the next open can retry`() {
        val f = tmp.newFile("asr-catalog.json").apply { writeText("""{"schemaVersion":1,"models":""") }
        assertThrows(IllegalArgumentException::class.java) { AsrCatalog.readCache(f) }
    }
}
