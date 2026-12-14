package io.github.korenkrita.simulsub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/**
 * [AsrModels.import]'s staging: the copy and the smoke build happen in `.custom-import`, and the live `custom` directory
 * is replaced (with the meta and the selection) only after both passed — a failure leaves the previous import as it
 * was instead of wiping a model the user already had.
 */
class AsrImportTest {
    @get:Rule val tmp = TemporaryFolder()

    private class FakePrefs : AsrModels.AsrPrefs {
        override var selected: String = AsrModels.BUILTIN
        override var custom: String? = null
    }

    private fun waitImport() {
        val end = System.currentTimeMillis() + 10_000
        while (AsrModels.importing && System.currentTimeMillis() < end) Thread.sleep(10)
        assertFalse("导入没有结束", AsrModels.importing)
    }

    private fun source(name: String) = AsrModels.Source(name) { "bytes".byteInputStream() }

    private fun installWithEngine() {
        AsrModels.install(tmp.newFolder("data"), FakePrefs(), { it() }, { _, _ -> }, "test")
        AsrModels.engineFactory = { _, _, _ ->
            object : ReleasableAsr {
                override fun recognize(samples: FloatArray) = ""
                override fun release() {}
            }
        }
    }

    private fun seedCustom() {
        val dir = AsrModels.dir(AsrModels.CUSTOM).apply { mkdirs() }
        listOf("encoder.onnx", "decoder.onnx", "joiner.onnx", "tokens.txt").forEach { File(dir, it).writeText("old") }
        AsrModels.saveCustom(AsrModels.CustomModel(AsrModels.KIND_STREAMING, linkedMapOf(
            "encoder" to "encoder.onnx", "decoder" to "decoder.onnx",
            "joiner" to "joiner.onnx", "tokens" to "tokens.txt")))
        AsrModels.select(AsrModels.CUSTOM)
    }

    private fun cleanup() {
        AsrModels.engineFactory = null
        AsrModels.saveCustom(null)
        AsrModels.select(AsrModels.BUILTIN)
    }

    @Test fun `a failed copy keeps the previous custom model, its meta and the selection`() {
        installWithEngine()
        try {
            seedCustom()
            val items = listOf(
                AsrModels.Source("encoder.onnx") { throw IOException("读不出来") },
                source("decoder.onnx"), source("joiner.onnx"), source("tokens.txt"))
            assertNull(AsrModels.import(items, streaming = true, after = {}))
            waitImport()
            assertEquals(AsrModels.CUSTOM, AsrModels.selected())
            assertEquals("encoder.onnx", AsrModels.custom()?.files?.get("encoder"))
            assertTrue(AsrModels.customReady())
            assertEquals("old", File(AsrModels.dir(AsrModels.CUSTOM), "encoder.onnx").readText())
            assertFalse(File(AsrModels.root, ".${AsrModels.CUSTOM}-import").exists())
            assertTrue(AsrModels.lastError!!, AsrModels.lastError!!.startsWith("导入失败"))
        } finally {
            cleanup()
        }
    }

    @Test fun `a successful import replaces the files, the meta and the selection`() {
        installWithEngine()
        try {
            seedCustom()
            val items = listOf(source("encoder-2.onnx"), source("decoder.onnx"),
                source("joiner.onnx"), source("tokens.txt"))
            assertNull(AsrModels.import(items, streaming = false, after = {}))
            waitImport()
            assertEquals(AsrModels.CUSTOM, AsrModels.selected())
            assertEquals("encoder-2.onnx", AsrModels.custom()?.files?.get("encoder"))
            assertEquals(AsrModels.KIND_OFFLINE, AsrModels.custom()?.kind)
            // the live directory is the staged copy now: the old file is gone, the staged one is in place
            assertFalse(File(AsrModels.dir(AsrModels.CUSTOM), "encoder.onnx").exists())
            assertTrue(File(AsrModels.dir(AsrModels.CUSTOM), "encoder-2.onnx").isFile)
            assertTrue(AsrModels.customReady())
            assertFalse(File(AsrModels.root, ".${AsrModels.CUSTOM}-import").exists())
        } finally {
            cleanup()
        }
    }
}
