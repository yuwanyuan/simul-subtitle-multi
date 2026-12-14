package io.github.korenkrita.simulsub

import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** [AsrWarmCache]: one idle minute of reuse, keyed by the model files, and the start tap's preload. */
class AsrWarmCacheTest {
    private class FakeAsr : Asr {
        override fun recognize(samples: FloatArray) = ""
    }

    private class FakeModels(private val onRelease: () -> Unit = {}) : SpeechModels {
        override val asr: Asr = FakeAsr()
        override fun vadProb(frame: FloatArray) = 0f
        override fun release() = onRelease()
    }

    @Before fun clear() = AsrWarmCache.clear()

    @Test fun `the same key gets the models back and a second take finds nothing`() {
        val m = FakeModels()
        AsrWarmCache.put("a", m)
        assertSame(m, AsrWarmCache.take("a"))
        assertNull(AsrWarmCache.take("a"))
    }

    @Test fun `another key frees the cached model instead of handing it out`() {
        var freed = false
        val m = FakeModels { freed = true }
        AsrWarmCache.put("a", m)
        assertNull(AsrWarmCache.take("b"))
        assertTrue(freed)
    }

    @Test fun `replacing the cached model frees the old one`() {
        var freed = false
        val first = FakeModels { freed = true }
        val second = FakeModels()
        AsrWarmCache.put("a", first)
        AsrWarmCache.put("b", second)
        assertTrue(freed)
        assertSame(second, AsrWarmCache.take("b"))
    }

    @Test fun `clear frees the models`() {
        var freed = false
        AsrWarmCache.put("a", FakeModels { freed = true })
        AsrWarmCache.clear()
        assertTrue(freed)
        assertNull(AsrWarmCache.take("a"))
    }

    @Test fun `a preload is taken by the session instead of being built twice`() {
        val m = FakeModels()
        AsrWarmCache.ensurePreload("a") { m }
        assertSame(m, AsrWarmCache.awaitPreload("a"))
    }

    @Test fun `a failed preload leaves nothing to take`() {
        AsrWarmCache.ensurePreload("a") { throw IllegalStateException("no model") }
        assertNull(AsrWarmCache.awaitPreload("a"))
    }
}