package io.github.korenkrita.simulsub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The four traditional channels' wire formats: fixed signature vectors and response parsing (no network). */
class MtTraditionalTest {
    private val guid = "0123456789abcdef0123456789abcdef"
    private val date = "Sat, 13 Dec 2026 06:00:00 GMT"

    @Test
    fun theMicrosoftSignatureMatchesTheReferenceImplementation() {
        // The vector comes from the Python reference with the same key, URL, date and guid.
        val url = "api.cognitive.microsofttranslator.com/translate?api-version=3.0&to=zh-CN&from=ja"
        assertEquals(
            "MSTranslatorAndroidApp::pMI7VA39Yyu84uB1C8YF7tTmIQAS4v/yX0wHUA0NYD0=::$date::$guid",
            microsoftSignature(url, date, guid),
        )
    }

    @Test
    fun microsoftSignsThePathAndSendsAnArrayOfTextObjects() {
        val r = buildRequest(MtProvider.MICROSOFT_ANDROID, "おはよう", Lang.JA, Target.ZH, 1765600800000, guid)!!
        assertEquals("https://api.cognitive.microsofttranslator.com/translate?api-version=3.0&to=zh-CN&from=ja", r.url)
        assertEquals("""[{"Text":"おはよう"}]""", r.body)
        assertTrue(r.headers.getValue("X-MT-Signature").startsWith("MSTranslatorAndroidApp::"))
        // auto: the signature covers a URL without from, and the request has none either
        val auto = buildRequest(MtProvider.MICROSOFT_ANDROID, "x", null, Target.ZH, 1765600800000, guid)!!
        assertEquals("https://api.cognitive.microsofttranslator.com/translate?api-version=3.0&to=zh-CN", auto.url)
    }

    @Test
    fun edgePostsABareArrayAndOmitsFromWhenAuto() {
        val r = buildRequest(MtProvider.EDGE, "おはよう", null, Target.ZH)!!
        assertEquals("https://edge.microsoft.com/translate/translatetext?to=zh-Hans&isEnterpriseClient=false", r.url)
        assertEquals("""["おはよう"]""", r.body)
        val en = buildRequest(MtProvider.EDGE, "x", Lang.JA, Target.of(Lang.EN))!!
        assertTrue(en.url, en.url.contains("to=en&from=ja&"))
    }

    @Test
    fun volcanoSendsItsExtensionOriginAndTheDetectedLanguageSwitch() {
        val r = buildRequest(MtProvider.VOLCANO, "おはよう", null, Target.ZH)!!
        assertEquals("https://translate.volcengine.com/crx/translate/v1/", r.url)
        assertTrue(r.headers.getValue("origin").startsWith("chrome-extension://"))
        // auto: no source_language at all
        assertTrue(r.body, !r.body.contains("source_language"))
        val ja = buildRequest(MtProvider.VOLCANO, "x", Lang.JA, Target.of(Lang.KO))!!
        assertTrue(ja.body, ja.body.contains("\"source_language\":\"ja\"") && ja.body.contains("\"target_language\":\"ko\""))
    }

    @Test
    fun youdaoSignsTheDesktopClientsFieldsAndPostsAForm() {
        val r = buildRequest(MtProvider.YOUDAO_DICT, "おはよう", Lang.JA, Target.ZH, 1765596000000)!!
        assertTrue(r.url, r.url.startsWith("https://dict.youdao.com/dicttranslate?"))
        assertTrue(r.url, r.url.contains("mysticTime=1765596000000"))
        assertTrue(r.url, r.url.contains("sign=618d527041c1d3954935fbfe390c8a8a"))
        assertTrue(r.url, r.url.contains("to=zh-CHS") && r.url.contains("from=ja"))
        assertEquals("i=%E3%81%8A%E3%81%AF%E3%82%88%E3%81%86", r.body)
        assertEquals(MtHttp.FORM_TYPE, r.mediaType)
        assertEquals("Youdao Desktop Dict (Windows NT 10.0)", r.headers.getValue("User-Agent"))
        // auto detection is an explicit from=auto for this channel
        val auto = buildRequest(MtProvider.YOUDAO_DICT, "x", null, Target.ZH, 1765596000000)!!
        assertTrue(auto.url, auto.url.contains("from=auto"))
    }

    @Test
    fun eachChannelsResponseIsParsed() {
        val ms = """[{"translations":[{"text":"你好","to":"zh-Hans"}]}]"""
        assertEquals("你好", parse(MtProvider.MICROSOFT_ANDROID, ms))
        assertEquals("你好", parse(MtProvider.EDGE, ms))
        assertEquals("你好，世界", parse(MtProvider.YOUDAO_DICT, """{"translateResult":[[{"tgt":"你好"}],[{"tgt":"，世界"}]]}"""))
        assertEquals("你好", parse(MtProvider.VOLCANO, """{"translation":"你好","detected_language":"ja"}"""))
        // not the channel's shape: a failure, not a wrong caption
        assertNull(parse(MtProvider.EDGE, """{"translation":"你好"}"""))
        assertNull(parse(MtProvider.VOLCANO, ms))
        assertNull(parse(MtProvider.YOUDAO_DICT, """{"errorCode":50}"""))
        assertNull(parse(MtProvider.MICROSOFT_ANDROID, "not json"))
    }

    @Test
    fun aBlank200AnswerIsAFailureNotABlankCaption() {
        // a channel that answers 200 with nothing to show: an empty text, or one of only blanks/newlines, is bad response
        assertNull(parsedText(MtProvider.EDGE, """[{"translations":[{"text":""}]}]"""))
        assertNull(parsedText(MtProvider.MICROSOFT_ANDROID, """[{"translations":[{"text":" \n "}]}]"""))
        assertNull(parsedText(MtProvider.VOLCANO, """{"translation":"   "}"""))
        assertNull(parsedText(MtProvider.YOUDAO_DICT, """{"translateResult":[[{"tgt":"  "}]]}"""))
        // a body that is not the channel's shape was already null and stays so
        assertNull(parsedText(MtProvider.VOLCANO, """[{"translations":[{"text":"你好"}]}]"""))
        // a real answer goes through unchanged
        assertEquals("你好", parsedText(MtProvider.EDGE, """[{"translations":[{"text":"你好"}]}]"""))
    }

    @Test
    fun aTypedTargetCannotUseTheTraditionalChannels() {
        for (p in MtProvider.TRADITIONAL) {
            assertNull(p.label, buildRequest(p, "x", null, Target.custom("粤语")!!))
        }
    }

    @Test
    fun theRouteTriesMicrosoftThenEdgeThenVolcanoThenYoudao() {
        assertEquals(
            listOf(MtProvider.MICROSOFT_ANDROID, MtProvider.EDGE, MtProvider.VOLCANO, MtProvider.YOUDAO_DICT),
            MtTraditional.ROUTE_ORDER,
        )
        // the dropdown keeps the route as a choice of its own
        assertEquals(MtProvider.ROUTER, MtProvider.TRADITIONAL.last())
    }
}
