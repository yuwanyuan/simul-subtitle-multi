package io.github.korenkrita.simulsub

import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import java.net.URLEncoder
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/**
 * The translator a session uses: the saved OpenAI-compatible profile ([BYOK], the default and the desktop's only
 * channel), or one of the free traditional MT services, or [ROUTER] which tries them in [MtTraditional.ROUTE_ORDER].
 *
 * The traditional ones are unofficial endpoints borrowed from the vendors' own clients (the Microsoft Translator
 * Android app, the Edge browser, the Volcengine Chrome extension and the Youdao desktop dictionary). They need no key
 * but may be rate-limited, changed or retired at any time; that is why they are several, user-picked, and never
 * replace BYOK. A failure is a failed caption, exactly like a BYOK failure.
 */
enum class MtProvider(val label: String) {
    /** The saved LLM API profile (设置 › 翻译 › 配置). Not a traditional channel. */
    BYOK("配置"),
    MICROSOFT_ANDROID("微软（免费）"),
    EDGE("Edge（免费）"),
    VOLCANO("火山（免费）"),
    YOUDAO_DICT("有道（免费）"),
    /** One sentence at a time, in [MtTraditional.ROUTE_ORDER], within one 3 s budget. */
    ROUTER("路由");

    val traditional: Boolean get() = this != BYOK

    companion object {
        /** What the 传统翻译 dropdown offers; [BYOK] is chosen through the profile dropdown instead. */
        val TRADITIONAL: List<MtProvider> = entries.filter { it.traditional }
    }
}

/**
 * One translation request. [prompt] is the BYOK message ([byokUser]: context, the sentence, the one-off notes);
 * the traditional channels send [text] alone and ignore [prompt], [scene] and any context: they translate one
 * sentence without state.
 */
data class MtRequest(
    val text: String,
    val prompt: String,
    /** null = auto: the service detects it */
    val source: Lang?,
    val target: Target,
    /** BYOK only (the prompt already carries it); the traditional channels ignore it */
    val scene: Scene? = null,
)

/** One HTTP request a traditional channel sends. [body] is exactly what goes on the wire. */
internal class MtHttp(
    val url: String,
    val body: String,
    val headers: Map<String, String> = emptyMap(),
    val mediaType: MediaType = JSON_TYPE,
) {
    companion object {
        val FORM_TYPE: MediaType = "application/x-www-form-urlencoded".toMediaType()
    }
}

private val JSON_TYPE: MediaType = "application/json".toMediaType()

/**
 * The free traditional channels: one sentence in, one sentence out, no streaming and no context. [provider] is the
 * chosen channel; [ROUTER] tries [ROUTE_ORDER] one after another, each attempt gets what is left of [deadlineMs], and
 * only a usable translation stops the chain. [cancel] is terminal, like [ByokTranslator.cancel].
 *
 * Nothing is retried within one channel: a caption that fails shows "[翻译失败] 原文" as it does with BYOK.
 */
class MtTraditional(
    private val provider: MtProvider,
    private val deadlineMs: Long = DEFAULT_DEADLINE_MS,
) : Mt {
    private val lock = Any()
    @Volatile private var stopped = false
    /** The request in flight (router: the current channel's), so [cancel] can end it. */
    @Volatile private var running: Calls? = null

    /** Not used by the session (it calls the [MtRequest] entry); kept for the [Mt] contract. */
    override fun translate(prompt: String): MtResult? = translate(MtRequest(prompt, prompt, null, Target.ZH))

    override fun translate(request: MtRequest): MtResult? {
        if (!provider.traditional) return failure("not a traditional channel")
        val order = if (provider == MtProvider.ROUTER) ROUTE_ORDER else listOf(provider)
        val start = monoMs()
        var last: MtResult? = null
        for (p in order) {
            if (stopped) return last ?: failure("cancelled")
            val left = deadlineMs - (monoMs() - start)
            if (left <= 0) break
            last = attempt(p, request, left)
            if (last.usable || last.error == "cancelled") return last
        }
        return last ?: failure("deadline ${deadlineMs}ms")
    }

    /** One channel: build its request, send it, parse the answer. */
    private fun attempt(p: MtProvider, request: MtRequest, budgetMs: Long): MtResult {
        val http = try {
            buildRequest(p, request.text, request.source, request.target)
        } catch (e: Exception) {
            return failure(e.javaClass.simpleName)
        } ?: return failure("unsupported target language")
        val calls = Calls(budgetMs)
        synchronized(lock) {
            if (stopped) return failure("cancelled")
            running = calls
        }
        val r = try {
            calls.post(http.url, http.body, http.headers, mediaType = http.mediaType)
        } catch (e: IllegalArgumentException) {
            HttpResult(0, null, 0, "bad url")
        } finally {
            synchronized(lock) { if (running === calls) running = null }
        }
        if (r.error == "cancelled" || stopped) return failure("cancelled")
        val text = if (r.status == 200) parsedText(p, r.body) else null
        return when {
            r.status != 200 -> MtResult("", 'f', null, null, request = http.body, response = r.body, http = r.status,
                error = r.error ?: "HTTP ${r.status}")
            text == null -> MtResult("", 'f', null, null, firstContentMs = r.ms, request = http.body,
                response = r.body, http = r.status, error = "bad response")
            else -> MtResult(text, 'e', null, null, firstContentMs = r.ms, request = http.body, response = r.body, http = r.status)
        }
    }

    override fun cancel() {
        stopped = true
        synchronized(lock) { running?.cancel() }
    }

    companion object {
        /** BYOK allows a slow model 8 s; a traditional service answers in 0.1–0.6 s, so one second-class service must not hold the sentence. */
        const val DEFAULT_DEADLINE_MS = 3_000L
        /** 微软 → Edge (same engine, different endpoint) → 火山 → 有道. */
        val ROUTE_ORDER = listOf(MtProvider.MICROSOFT_ANDROID, MtProvider.EDGE, MtProvider.VOLCANO, MtProvider.YOUDAO_DICT)

        private fun failure(error: String) = MtResult("", 'f', null, null, http = 0, error = error)
    }
}

// ---- the four channels' wire formats -----------------------------------------------------------------------------

/** The request one channel sends for [text], or null when [target] is a typed language none of them can name. */
internal fun buildRequest(provider: MtProvider, text: String, source: Lang?, target: Target,
                          nowMs: Long = System.currentTimeMillis(), guid: String = uuid()): MtHttp? {
    val to = target.lang ?: return null
    return when (provider) {
        MtProvider.MICROSOFT_ANDROID -> {
            // the Android app signs the lowercase path + query: api-version, target, and the source when it is known
            val path = "api.cognitive.microsofttranslator.com/translate?api-version=3.0&to=${microsoftCode(to)}" +
                (source?.let { "&from=${microsoftCode(it)}" } ?: "")
            val date = httpDate(nowMs)
            MtHttp(
                url = "https://$path",
                body = Json.encode(listOf(mapOf("Text" to text))),
                headers = mapOf("X-MT-Signature" to microsoftSignature(path, date, guid)),
            )
        }
        MtProvider.EDGE -> MtHttp(
            // no from = auto-detect; an explicit "auto-detect" is a 400
            url = "https://edge.microsoft.com/translate/translatetext?to=${edgeCode(to)}" +
                (source?.let { "&from=${edgeCode(it)}" } ?: "") + "&isEnterpriseClient=false",
            body = Json.encode(listOf(text)),
        )
        MtProvider.VOLCANO -> MtHttp(
            url = "https://translate.volcengine.com/crx/translate/v1/",
            body = Json.encode(mapOf(
                "text" to text, "target_language" to to.code,
                "enable_user_glossary" to false, "glossary_list" to emptyList<String>(), "category" to "",
            ) + (source?.let { mapOf("source_language" to it.code) } ?: emptyMap())),
            headers = mapOf(
                "origin" to "chrome-extension://klgfhbiooeogdfodpopgppeadghjjemk",
                "accept" to "application/json, text/plain, */*",
            ),
        )
        MtProvider.YOUDAO_DICT -> youdaoRequest(text, source, to, nowMs)
        MtProvider.ROUTER, MtProvider.BYOK -> null
    }
}

/** The answer's translated text, or null when [body] is not the shape the channel returns. */
internal fun parse(provider: MtProvider, body: String?): String? = runCatching {
    when (provider) {
        MtProvider.MICROSOFT_ANDROID -> firstTranslation(body)
        MtProvider.EDGE -> firstTranslation(body)
        MtProvider.VOLCANO -> (Json.parse(body ?: return null) as? Map<*, *>)?.get("translation") as? String
        MtProvider.YOUDAO_DICT -> (Json.parse(body ?: return null) as? Map<*, *>)?.let { root ->
            val rows = root["translateResult"] as? List<*> ?: return null
            rows.joinToString("") { segment ->
                (segment as? List<*>)?.joinToString("") { item -> (item as? Map<*, *>)?.get("tgt") as? String ?: "" }.orEmpty()
            }.ifEmpty { null }
        }
        MtProvider.ROUTER, MtProvider.BYOK -> null
    }
}.getOrNull()

/**
 * The caption text a 200 answer gives: [parse]'s translation when there is something to show. A body of only blanks
 * (or one [parse] does not recognize) is null, so a channel that answers with nothing is a failed caption and the
 * router goes on, rather than a blank line on screen.
 */
internal fun parsedText(provider: MtProvider, body: String?): String? =
    parse(provider, body)?.takeIf { it.isNotBlank() }

/** `[{"translations":[{"text":"…"}]}]`: what the Microsoft and Edge endpoints return. */
private fun firstTranslation(body: String?): String? {
    val list = Json.parse(body ?: return null) as? List<*> ?: return null
    val item = list.firstOrNull() as? Map<*, *> ?: return null
    val translations = item["translations"] as? List<*> ?: return null
    return (translations.firstOrNull() as? Map<*, *>)?.get("text") as? String
}

/** Microsoft's `to`: the Android app's own names; our presets use the generic codes. */
private fun microsoftCode(l: Lang) = if (l == Lang.ZH) "zh-CN" else l.code
/** Edge's `to`: the same engine wants zh-Hans. */
private fun edgeCode(l: Lang) = if (l == Lang.ZH) "zh-Hans" else l.code

/**
 * Microsoft's `X-MT-Signature: MSTranslatorAndroidApp::<sig>::<date>::<guid>`: HMAC-SHA256 over the lowercased
 * "MSTranslatorAndroidApp" + percent-encoded path+query + date + guid, Base64. [urlPath] is the path and query only
 * (what the app signs), [date] an IMF-fixdate in GMT. Exposed for the fixed-vector test.
 */
internal fun microsoftSignature(urlPath: String, date: String, guid: String,
                                key: ByteArray = MICROSOFT_KEY): String {
    val sign = ("MSTranslatorAndroidApp" + percentEncode(urlPath) + date + guid).lowercase()
    val mac = javax.crypto.Mac.getInstance("HmacSHA256")
    mac.init(javax.crypto.spec.SecretKeySpec(key, "HmacSHA256"))
    val sig = Base64.getEncoder().encodeToString(mac.doFinal(sign.toByteArray(Charsets.UTF_8)))
    return "MSTranslatorAndroidApp::$sig::$date::$guid"
}

/** RFC 3986 percent-encoding as Python's `quote(s, safe="")`, then lowercased by [microsoftSignature]. */
private fun percentEncode(s: String): String = buildString {
    for (b in s.toByteArray(Charsets.UTF_8)) {
        val v = b.toInt() and 0xFF
        val c = v.toChar()
        if (c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c in "-._~") append(c)
        else append('%').append("0123456789abcdef"[v shr 4]).append("0123456789abcdef"[v and 15])
    }
}

/** `%a, %d %b %Y %H:%M:%S GMT` in UTC, English names (the header and the signed string must agree). */
internal fun httpDate(nowMs: Long): String = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).apply {
    timeZone = TimeZone.getTimeZone("UTC")
}.format(Date(nowMs))

private fun uuid(): String = UUID.randomUUID().toString().replace("-", "")

/**
 * The Android app's embedded HMAC key (64 bytes). Like every credential borrowed from a client, it is not ours and
 * can be rotated by Microsoft; a rotation only breaks this one channel, and the route falls through to Edge.
 */
private val MICROSOFT_KEY: ByteArray =
    "a2293a3dd0dd3273977a64dbc2f327f5d7bf87d9459df05a0966c630c66aaa849a41aa943aa8d51a6e4daac9a3701235c7eb12f6e823079e471095918855d817"
        .chunked(2).map { it.toInt(16).toByte() }.toByteArray()

/**
 * 有道桌面词典: a form POST whose sign is MD5 over a fixed order of client/product/mysticTime/key. All the other
 * query fields are the desktop client's own disguise and are sent as the reference client sends them.
 */
private fun youdaoRequest(text: String, source: Lang?, target: Lang, nowMs: Long): MtHttp {
    val tm = nowMs.toString()
    val sign = md5("client=deskdict&mysticTime=$tm&product=deskdict&key=$YOUDAO_KEY")
    val idBytes = ByteArray(8).also { java.security.SecureRandom().nextBytes(it) }
    val idBody = idBytes.joinToString("") { "%02x".format(it) }
    val id = idBody + "0123456789abcdef"[(idBody.toByteArray().sumOf { it.toInt() and 0xFF }) % 16]
    val params = linkedMapOf(
        "keyfrom" to "deskdict.main", "client" to "deskdict",
        "from" to (source?.let { youdaoCode(it) } ?: "auto"), "to" to youdaoCode(target),
        "keyid" to "deskdict", "mysticTime" to tm, "pointParam" to "client,product,mysticTime", "sign" to sign,
        "domain" to "0", "useTerm" to "false", "noCheckPrivate" to "false", "recTerms" to "[]", "id" to id,
        "vendor" to "fanyiweb_navigation", "in" to "YoudaoDict_fanyiweb_navigation", "appVer" to "11.2.0.0",
        "appZengqiang" to "0", "abTest" to "0", "model" to "LENOVO", "screen" to "1920*1080",
        "OsVersion" to "10.0.19045", "network" to "none", "mid" to "windows10.0.19045",
        "appVersion" to "11.2.0.0", "product" to "deskdict", "source" to "mine_transtab_realtime",
    )
    val query = params.entries.joinToString("&") { (k, v) -> "$k=${urlEncode(v)}" }
    return MtHttp(
        url = "https://dict.youdao.com/dicttranslate?$query",
        body = "i=${urlEncode(text)}",
        headers = mapOf(
            "Connection" to "Keep-Alive", "Accept" to "*/*",
            "User-Agent" to "Youdao Desktop Dict (Windows NT 10.0)", "Cookie" to "DESKDICT_VENDOR=unknown",
        ),
        mediaType = MtHttp.FORM_TYPE,
    )
}

private fun youdaoCode(l: Lang) = if (l == Lang.ZH) "zh-CHS" else l.code
private fun urlEncode(s: String): String = URLEncoder.encode(s, "UTF-8")
private fun md5(s: String): String = MessageDigest.getInstance("MD5").digest(s.toByteArray(Charsets.UTF_8))
    .joinToString("") { "%02x".format(it) }

/** 有道桌面词典's embedded signing key, borrowed from the desktop client like the rest of its disguise. */
private const val YOUDAO_KEY = "cybibtzhdwayqjmrncst"
