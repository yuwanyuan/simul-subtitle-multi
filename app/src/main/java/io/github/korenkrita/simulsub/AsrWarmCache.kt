package io.github.korenkrita.simulsub

import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Keeps the loaded speech models (Silero VAD + the ASR engine) in memory for one idle minute, so stopping and
 * starting the captions again does not pay [AsrModels.createAsr]'s native load (measured 2 s for the 77 MB model,
 * 4–6 s for the 339 MB one) a second time. `CaptionSession` still calls [SpeechModels.release] when a session ends;
 * [WarmSpeechModels] hands the models here instead of freeing them, and the release runs [IDLE_RELEASE_MS] after
 * the last use (or at once when another model replaces them / [clear] is called under memory pressure).
 *
 * [ensurePreload] starts building the next session's models while the user is still choosing the screen-capture
 * share (the MediaProjection consent dialog), so that wait overlaps the load; [awaitPreload] lets the session take
 * that same build instead of starting a second one. A preload that is never used is released by the same timer.
 *
 * The key (see [asrEngineKey]) is the model files that a session would read, with their size and mtime: any
 * re-download, import, deletion or selection change makes the cached models fail the key check and be released.
 */
internal object AsrWarmCache {
    /** how long the models stay loaded after the last session took them; the user asked for one minute */
    const val IDLE_RELEASE_MS = 60_000L

    private val timer = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "jpsub-asr-warm").apply { isDaemon = true }
    }

    private class Entry(val key: String, val models: SpeechModels)

    /** a preload in flight: its key, the token that says it is still the current one, and the build's future */
    private class Preload(val key: String, val token: Any, val future: CompletableFuture<SpeechModels?>)

    /** the models kept loaded, and the timer that will free them */
    private var entry: Entry? = null
    private var idle: ScheduledFuture<*>? = null
    /** the preload in flight, if any (one at a time) */
    private var preload: Preload? = null

    // -- the session's side ---------------------------------------------------------------------------------------

    /** The models cached under exactly [key] (removes them, cancels their release), else null. */
    fun take(key: String): SpeechModels? = synchronized(this) {
        val e = entry ?: return null
        entry = null
        idle?.cancel(false); idle = null
        if (e.key == key) e.models else { free(e.models); null }
    }

    /** Hands the session's models back: they stay loaded for [IDLE_RELEASE_MS] (a different cached model is freed now). */
    fun put(key: String, models: SpeechModels) = synchronized(this) {
        // a preload of another model would land on top of these later: it belongs to a selection that is gone
        if (preload?.key != null && preload?.key != key) { preload?.future?.complete(null); preload = null }
        keepLocked(key, models)
    }

    /**
     * Waits (bounded) for the preload of [key] and returns its models; null when none is running or it failed. The
     * session calls this off the UI thread; a preload already finished is in [entry] and [take] finds it.
     */
    fun awaitPreload(key: String, timeoutMs: Long = IDLE_RELEASE_MS): SpeechModels? {
        val p = synchronized(this) { preload?.takeIf { it.key == key } ?: return null }
        if (runCatching { p.future.get(timeoutMs, TimeUnit.MILLISECONDS) }.isFailure) {
            // the build is too slow (or gone): forget it, the session builds its own and the build frees its result
            synchronized(this) { if (preload?.token === p.token) preload = null }
        }
        return take(key)
    }

    // -- the start tap's side -------------------------------------------------------------------------------------

    /**
     * Starts building the models for [key] in the background unless they are cached, already being built, or [load]
     * fails; a build of another model is abandoned (its result, if it still lands, is freed). [load] runs off the
     * UI thread.
     */
    fun ensurePreload(key: String, load: () -> SpeechModels) {
        val token = Any()
        synchronized(this) {
            if (entry?.key == key) return
            if (preload?.key == key) return
            preload?.future?.cancel(true)
            preload = null
            val done = CompletableFuture<SpeechModels?>()
            preload = Preload(key, token, done)
            timer.execute {
                val m = runCatching { load() }.getOrNull()
                synchronized(this) {
                    // only the newest preload may park its result; an overtaken one is freed
                    if (preload?.token !== token) { if (m != null) free(m) }
                    else { preload = null; if (m != null) keepLocked(key, m) }
                }
                done.complete(m)
            }
        }
    }

    /** Frees whatever is cached and stops a preload in flight (memory pressure, tests). */
    fun clear() = synchronized(this) {
        preload?.future?.complete(null) // a session waiting on it builds its own now
        preload = null // its token is no longer current: the build frees its own result when it lands
        entry?.let { free(it.models) }
        entry = null
        idle?.cancel(false); idle = null
    }

    // caller holds the lock
    private fun keepLocked(key: String, models: SpeechModels) {
        entry?.let { free(it.models) }
        idle?.cancel(false)
        val e = Entry(key, models)
        entry = e
        idle = timer.schedule({
            synchronized(this) {
                // only this entry's own timer may free it: a task already queued behind another one must not
                // release the newer models that replaced it (cancel does not stop a task already running)
                if (entry === e) {
                    free(e.models)
                    entry = null
                    idle = null
                }
            }
        }, IDLE_RELEASE_MS, TimeUnit.MILLISECONDS)
    }

    private fun free(models: SpeechModels) = runCatching { models.release() }
}

/**
 * The [SpeechModels] a session really uses: [release] hands them to [AsrWarmCache] instead of freeing the native
 * objects, so the next start reuses them ([AsrWarmCache.IDLE_RELEASE_MS] later at the latest). [key] is what the
 * cache checks before handing them out again.
 */
internal class WarmSpeechModels(private val inner: SpeechModels, private val key: String) : SpeechModels {
    override val asr: Asr get() = inner.asr
    override fun vadProb(frame: FloatArray): Float = inner.vadProb(frame)
    override fun release() = AsrWarmCache.put(key, inner)
}
