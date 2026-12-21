package io.github.xblocker.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Test
import kotlin.test.*

class LanguageFilterTest {
    private fun tweetObj(
        id: String,
        text: String,
        lang: String? = null,
        handle: String = "author$id",
        reply: Boolean = false,
        useDetails: Boolean = false,
    ): JSONObject {
        val body = JSONObject().put("full_text", text)
        if (lang != null) body.put("lang", lang)
        if (reply) body.put("in_reply_to_status_id_str", "999")
        val result = JSONObject().put("__typename", "Tweet").put("rest_id", id)
            .put("core", JSONObject().put("user_results", JSONObject().put("result",
                JSONObject().put("core", JSONObject().put("screen_name", handle).put("name", handle)))))
        if (useDetails) {
            result.put("details", body).put("legacy", JSONObject())
        } else {
            result.put("legacy", body)
        }
        return result
    }

    private fun entry(tweet: JSONObject): JSONObject =
        JSONObject().put("entryId", "tweet-${tweet.optString("rest_id")}")
            .put("content", JSONObject().put("itemContent", JSONObject().put("tweet_results", JSONObject().put("result", tweet))))

    private fun envelope(vararg entries: JSONObject): String =
        JSONObject().put("data", JSONObject().put("home", JSONObject().put("timeline",
            JSONObject().put("instructions", JSONArray().put(JSONObject().put("entries", JSONArray(entries.toList()))))))).toString()

    @Test fun `catalog codes are unique and labels non-empty`() {
        assertEquals(49, LanguageCatalog.languages.size)
        assertEquals(LanguageCatalog.languages.size, LanguageCatalog.allCodes.size)
        for (lang in LanguageCatalog.languages) {
            assertTrue(lang.code.isNotBlank())
            assertTrue(lang.nameZhHans.isNotBlank())
            assertTrue(lang.nameZhHant.isNotBlank())
            assertTrue(lang.nameEn.isNotBlank())
            assertTrue(lang.nativeName.isNotBlank())
        }
    }

    @Test fun `normalizes legacy codes, regional tags, and X sentinel codes`() {
        assertEquals("zh", LanguageCatalog.normalizeCode("zh-CN"))
        assertEquals("zh", LanguageCatalog.normalizeCode("zh_Hant"))
        assertEquals("id", LanguageCatalog.normalizeCode("in"))
        assertEquals("he", LanguageCatalog.normalizeCode("iw"))
        assertEquals("tl", LanguageCatalog.normalizeCode("fil"))
        assertEquals("no", LanguageCatalog.normalizeCode("nb"))
        assertEquals("no", LanguageCatalog.normalizeCode("nn"))
        for (sentinel in listOf("", "  ", "und", "zxx", "qme", "qht", "qam", "qct", "qst", "art")) {
            assertEquals("", LanguageCatalog.normalizeCode(sentinel), sentinel)
        }
    }

    @Test fun `detects unambiguous non-Latin scripts and fails open on shared scripts or Latin text`() {
        assertEquals("ja", LanguageCatalog.detectScriptLanguage("今日はいい天気ですね"))
        assertEquals("ko", LanguageCatalog.detectScriptLanguage("안녕하세요 오늘도 화이팅"))
        assertEquals("zh", LanguageCatalog.detectScriptLanguage("今天天气真不错"))
        assertEquals("th", LanguageCatalog.detectScriptLanguage("สวัสดีครับทุกคน"))
        assertEquals("he", LanguageCatalog.detectScriptLanguage("שלום לכולם"))
        assertEquals("el", LanguageCatalog.detectScriptLanguage("Καλημέρα σε όλους"))
        // Shared scripts must stay indeterminate when X omits lang or sends "und"
        assertEquals("", LanguageCatalog.detectScriptLanguage("Привет всем на платформе"))
        assertEquals("", LanguageCatalog.detectScriptLanguage("Благодаря ви"))
        assertEquals("", LanguageCatalog.detectScriptLanguage("Добро вече"))
        assertEquals("", LanguageCatalog.detectScriptLanguage("مرحبا بكم في هذا الحساب"))
        assertEquals("", LanguageCatalog.detectScriptLanguage("سلام دوستان عزیز، چطورید؟"))
        assertEquals("", LanguageCatalog.detectScriptLanguage("آپ کیسے ہیں؟ اردو ٹویٹ"))
        assertEquals("", LanguageCatalog.detectScriptLanguage("नमस्ते सभी को"))
        assertEquals("", LanguageCatalog.detectScriptLanguage("https://t.co/abc @user #tag Hello world!"))
        assertEquals("", LanguageCatalog.detectScriptLanguage("Hola amigos"))
        // Punctuation, symbols, modifier marks, and invisible fillers inside script blocks are not language evidence
        assertEquals("", LanguageCatalog.detectScriptLanguage("https://t.co/xyz ・"))
        assertEquals("", LanguageCatalog.detectScriptLanguage("https://t.co/xyz ゠ ー ･ ｰ"))
        assertEquals("", LanguageCatalog.detectScriptLanguage("100฿ 100Ω \u3164 \u0387"))
        assertEquals("zh", LanguageCatalog.detectScriptLanguage("中文・测试"))
        // Explicit lang fields remain authoritative
        assertEquals("ru", LanguageCatalog.resolveLanguage("ru", "Привет всем"))
        assertEquals("bg", LanguageCatalog.resolveLanguage("bg", "Благодаря ви"))
        assertEquals("sr", LanguageCatalog.resolveLanguage("sr", "Добро вече"))
        assertEquals("ar", LanguageCatalog.resolveLanguage("ar", "مرحبا"))
        assertEquals("fa", LanguageCatalog.resolveLanguage("fa", "سلام"))
        assertEquals("ur", LanguageCatalog.resolveLanguage("ur", "اردو"))
        assertEquals("hi", LanguageCatalog.resolveLanguage("hi", "नमस्ते"))
    }

    @Test fun `blocking ru preserves undetermined Bulgarian and Serbian posts`() {
        val f = TimelineFilter(RuleEngine(FilterSettings(
            cloudEnabled = false,
            blockLanguages = true,
            languageFilterAllowlist = false,
            blockedLanguages = setOf("ru"),
        ), ""))
        val ruExplicit = tweetObj("1", "Привет всем", lang = "ru", handle = "ru_user")
        val bgUnd = tweetObj("2", "Благодаря ви", lang = "und", handle = "bg_user")
        val srMissing = tweetObj("3", "Добро вече", lang = null, handle = "sr_user")
        val out = f.filter(envelope(entry(ruExplicit), entry(bgUnd), entry(srMissing)))
        assertEquals(listOf("ru_user"), out.events.map { it.handle })
        assertTrue(out.json.contains("\"tweet-2\""))
        assertTrue(out.json.contains("\"tweet-3\""))
    }

    @Test fun `blocking ja and allowlist mode preserve punctuation-only kana-block posts`() {
        val blockJa = TimelineFilter(RuleEngine(FilterSettings(
            cloudEnabled = false,
            blockLanguages = true,
            languageFilterAllowlist = false,
            blockedLanguages = setOf("ja"),
        ), ""))
        val allowZh = TimelineFilter(RuleEngine(FilterSettings(
            cloudEnabled = false,
            blockLanguages = true,
            languageFilterAllowlist = true,
            allowedLanguages = setOf("zh"),
        ), ""))
        val dotOnlyUnd = tweetObj("1", "https://t.co/xyz ・", lang = "und", handle = "dot_user")
        val dotOnlyNull = tweetObj("2", "・ ー ゠", lang = null, handle = "punct_user")
        val zhWithDot = tweetObj("3", "中文・测试", lang = "und", handle = "zh_user")
        val realJa = tweetObj("4", "こんにちは・世界", lang = "und", handle = "ja_user")

        val outBlockJa = blockJa.filter(envelope(entry(dotOnlyUnd), entry(dotOnlyNull), entry(zhWithDot), entry(realJa)))
        assertEquals(listOf("ja_user"), outBlockJa.events.map { it.handle })
        assertTrue(outBlockJa.json.contains("\"tweet-1\""))
        assertTrue(outBlockJa.json.contains("\"tweet-2\""))
        assertTrue(outBlockJa.json.contains("\"tweet-3\""))

        val outAllowZh = allowZh.filter(envelope(entry(dotOnlyUnd), entry(dotOnlyNull), entry(zhWithDot), entry(realJa)))
        assertEquals(listOf("ja_user"), outAllowZh.events.map { it.handle })
        assertTrue(outAllowZh.json.contains("\"tweet-1\""))
        assertTrue(outAllowZh.json.contains("\"tweet-2\""))
        assertTrue(outAllowZh.json.contains("\"tweet-3\""))
    }

    @Test fun `sentinel details lang falls through to usable legacy lang`() {
        val tweet = JSONObject().put("__typename", "Tweet").put("rest_id", "88")
            .put("details", JSONObject().put("full_text", "Hello world").put("lang", "und"))
            .put("legacy", JSONObject().put("full_text", "Hello world").put("lang", "en"))
            .put("core", JSONObject().put("user_results", JSONObject().put("result",
                JSONObject().put("core", JSONObject().put("screen_name", "en_details_und").put("name", "EnUser")))))

        val blockEn = TimelineFilter(RuleEngine(FilterSettings(
            cloudEnabled = false,
            blockLanguages = true,
            languageFilterAllowlist = false,
            blockedLanguages = setOf("en"),
        ), ""))
        val outBlock = blockEn.filter(envelope(entry(tweet)))
        assertEquals(listOf("en_details_und"), outBlock.events.map { it.handle })
        assertEquals("lang:en", outBlock.events.single().rule)

        val allowZh = TimelineFilter(RuleEngine(FilterSettings(
            cloudEnabled = false,
            blockLanguages = true,
            languageFilterAllowlist = true,
            allowedLanguages = setOf("zh"),
        ), ""))
        val outAllow = allowZh.filter(envelope(entry(tweet)))
        assertEquals(listOf("en_details_und"), outAllow.events.map { it.handle })
    }

    @Test fun `blocklist mode blocks selected languages across legacy, details, reposts, and script fallback`() {
        val f = TimelineFilter(RuleEngine(FilterSettings(
            cloudEnabled = false,
            onlyReplies = true,
            blockLanguages = true,
            languageFilterAllowlist = false,
            blockedLanguages = setOf("ar", "hi", "ja"),
        ), ""))

        val arTop = tweetObj("1", "some text", lang = "ar")
        val hiDetails = tweetObj("2", "नमस्ते", lang = "hi", useDetails = true, reply = true)
        val jaFallback = tweetObj("3", "こんにちは世界", lang = "und")
        val enKeep = tweetObj("4", "Hello world", lang = "en")
        val zhKeep = tweetObj("5", "中文内容", lang = "zh-CN")
        val rtAr = tweetObj("6", "RT", lang = "und")
        rtAr.getJSONObject("legacy").put("retweeted_status_result", JSONObject().put("result",
            tweetObj("60", "مرحبا", lang = "ar", handle = "orig_ar")))
        val rtJaFallback = tweetObj("7", "", lang = "und")
        rtJaFallback.getJSONObject("legacy").put("retweeted_status_result", JSONObject().put("result",
            tweetObj("70", "おはようございます", lang = "und", handle = "orig_ja")))

        val out = f.filter(envelope(entry(arTop), entry(hiDetails), entry(jaFallback), entry(enKeep), entry(zhKeep), entry(rtAr), entry(rtJaFallback)))
        assertEquals(setOf("author1", "author2", "author3", "orig_ar", "orig_ja"), out.events.map { it.handle }.toSet())
        assertTrue(out.events.all { it.category == "语言过滤" && it.reason == "语言" })
        assertTrue(out.json.contains("\"tweet-4\""))
        assertTrue(out.json.contains("\"tweet-5\""))
        assertFalse(out.json.contains("\"tweet-1\""))
    }

    @Test fun `allowlist mode keeps only allowed languages plus indeterminate media posts`() {
        val settings = FilterSettings(
            cloudEnabled = false,
            blockLanguages = true,
            languageFilterAllowlist = true,
            allowedLanguages = setOf("zh", "en"),
            blockedLanguages = setOf("en"), // switching modes keeps both sets independent
        )
        val f = TimelineFilter(RuleEngine(settings, ""))

        val zhPost = tweetObj("1", "中文推文", lang = "zh-CN")
        val enPost = tweetObj("2", "English post", lang = "en")
        val jaPost = tweetObj("3", "日本語テスト", lang = "ja")
        val esPost = tweetObj("4", "Hola mundo", lang = "es")
        val thFallback = tweetObj("5", "สวัสดีครับ", lang = null)
        val bgUnd = tweetObj("5b", "Благодаря ви", lang = "und")
        val mediaOnly = tweetObj("6", "https://t.co/xyz 🔥", lang = "und")
        val emptyUnd = tweetObj("7", "", lang = "qme")

        val out = f.filter(envelope(entry(zhPost), entry(enPost), entry(jaPost), entry(esPost), entry(thFallback), entry(bgUnd), entry(mediaOnly), entry(emptyUnd)))
        assertEquals(setOf("author3", "author4", "author5"), out.events.map { it.handle }.toSet())
        assertTrue(out.json.contains("\"tweet-1\""))
        assertTrue(out.json.contains("\"tweet-2\""))
        assertTrue(out.json.contains("\"tweet-5b\""))
        assertTrue(out.json.contains("\"tweet-6\""))
        assertTrue(out.json.contains("\"tweet-7\""))

        // Empty allowlist does not block everything
        val emptyAllow = TimelineFilter(RuleEngine(settings.copy(allowedLanguages = emptySet()), ""))
        assertTrue(emptyAllow.filter(envelope(entry(jaPost), entry(esPost))).events.isEmpty())
    }

    @Test fun `respects whitelist, disabled switches, and ConfigCodec roundtrip`() {
        val settings = FilterSettings(
            cloudEnabled = false,
            blockLanguages = true,
            languageFilterAllowlist = true,
            blockedLanguages = setOf("ja", "ko"),
            allowedLanguages = setOf("zh"),
            whitelist = setOf("@allowedUser"),
        )
        val engine = RuleEngine(settings, "")
        assertNull(engine.match(Tweet("1", "こんにちは", handle = "AllowedUser", lang = "ja")))
        assertNotNull(engine.match(Tweet("2", "こんにちは", handle = "other", lang = "ja")))
        assertNull(RuleEngine(settings.copy(enabled = false), "").match(Tweet("3", "hi", handle = "other", lang = "ja")))
        assertNull(RuleEngine(settings.copy(blockLanguages = false), "").match(Tweet("4", "hi", handle = "other", lang = "ja")))

        val defaults = FilterSettings()
        assertFalse(defaults.blockLanguages)
        assertFalse(defaults.languageFilterAllowlist)
        assertTrue(defaults.blockedLanguages.isEmpty())
        assertTrue(defaults.allowedLanguages.isEmpty())
        val decodedOld = ConfigCodec.decode(JSONObject("""{"enabled":true}"""))
        assertFalse(decodedOld.blockLanguages)
        assertFalse(decodedOld.languageFilterAllowlist)
        assertEquals(settings, ConfigCodec.decode(ConfigCodec.encode(settings)))
    }
}
