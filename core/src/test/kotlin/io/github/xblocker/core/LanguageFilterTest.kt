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

    @Test fun `detects unambiguous non-Latin scripts and fails open on Latin text`() {
        assertEquals("ja", LanguageCatalog.detectScriptLanguage("今日はいい天気ですね"))
        assertEquals("ko", LanguageCatalog.detectScriptLanguage("안녕하세요 오늘도 화이팅"))
        assertEquals("zh", LanguageCatalog.detectScriptLanguage("今天天气真不错"))
        assertEquals("ar", LanguageCatalog.detectScriptLanguage("مرحبا بكم في هذا الحساب"))
        assertEquals("fa", LanguageCatalog.detectScriptLanguage("سلام دوستان عزیز، چطورید؟"))
        assertEquals("ur", LanguageCatalog.detectScriptLanguage("آپ کیسے ہیں؟ اردو ٹویٹ"))
        assertEquals("hi", LanguageCatalog.detectScriptLanguage("नमस्ते सभी को"))
        assertEquals("ru", LanguageCatalog.detectScriptLanguage("Привет всем на платформе"))
        assertEquals("uk", LanguageCatalog.detectScriptLanguage("Привіт усім! Слава Україні"))
        assertEquals("th", LanguageCatalog.detectScriptLanguage("สวัสดีครับทุกคน"))
        assertEquals("he", LanguageCatalog.detectScriptLanguage("שלום לכולם"))
        assertEquals("el", LanguageCatalog.detectScriptLanguage("Καλημέρα σε όλους"))
        assertEquals("", LanguageCatalog.detectScriptLanguage("https://t.co/abc @user #tag Hello world!"))
        assertEquals("", LanguageCatalog.detectScriptLanguage("Hola amigos"))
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
        val arFallback = tweetObj("5", "مرحبا", lang = null)
        val mediaOnly = tweetObj("6", "https://t.co/xyz 🔥", lang = "und")
        val emptyUnd = tweetObj("7", "", lang = "qme")

        val out = f.filter(envelope(entry(zhPost), entry(enPost), entry(jaPost), entry(esPost), entry(arFallback), entry(mediaOnly), entry(emptyUnd)))
        assertEquals(setOf("author3", "author4", "author5"), out.events.map { it.handle }.toSet())
        assertTrue(out.json.contains("\"tweet-1\""))
        assertTrue(out.json.contains("\"tweet-2\""))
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
