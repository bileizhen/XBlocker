package io.github.xblocker.ui

import io.github.xblocker.core.FilterSettings
import io.github.xblocker.core.LanguageCatalog
import io.github.xblocker.core.NameSymbolDictionary
import io.github.xblocker.core.RuleEngine
import io.github.xblocker.i18n.LocalizedText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PreviewRuleTest {
    @Test
    fun previewUsesExplicitLanguageMetadataForLatinRules() {
        val engine = RuleEngine(
            FilterSettings(
                cloudEnabled = false,
                blockLanguages = true,
                languageFilterAllowlist = false,
                blockedLanguages = setOf("en"),
            ),
            "",
        )

        // Without explicit lang, Latin text stays undetermined and is kept
        assertNull(evaluatePreviewTweet(engine = engine, text = "Hello world", lang = ""))

        // With explicit lang="en", preview matches the same language rule as real timelines
        val hit = evaluatePreviewTweet(engine = engine, text = "Hello world", lang = "en")
        assertNotNull(hit)
        assertEquals("语言", hit!!.reason)
        assertEquals("lang:en", hit.rule)
        assertEquals("语言过滤", hit.category)
    }

    @Test
    fun previewSupportsAllowlistLanguageAndAutoScriptDetection() {
        val engine = RuleEngine(
            FilterSettings(
                cloudEnabled = false,
                blockLanguages = true,
                languageFilterAllowlist = true,
                allowedLanguages = setOf("zh"),
            ),
            "",
        )

        assertNull(evaluatePreviewTweet(engine = engine, text = "Hello world", lang = ""))
        assertNotNull(evaluatePreviewTweet(engine = engine, text = "Hello world", lang = "en"))
        assertNull(evaluatePreviewTweet(engine = engine, text = "你好世界", lang = ""))
        assertNotNull(evaluatePreviewTweet(engine = engine, text = "こんにちは", lang = ""))
    }

    @Test
    fun previewLanguageCodesStartWithAutoAndIncludeCatalogAndCustomCodes() {
        val codes = previewLanguageCodes(
            FilterSettings(
                blockedLanguages = setOf("en", "eu", "zh-CN"),
                allowedLanguages = setOf("gl", "und"),
            ),
        )

        assertEquals("", codes.first())
        assertTrue(codes.containsAll(LanguageCatalog.languages.map { it.code }))
        assertTrue(codes.contains("eu"))
        assertTrue(codes.contains("gl"))
        assertEquals(codes.size, codes.distinct().size)
    }

    @Test
    fun matchedRuleLocalizationOnlyAppliesToGeneratedDescriptors() {
        assertTrue(LocalizedText.isLocalizedRuleDescriptor("语言过滤", "lang:ja"))
        assertTrue(LocalizedText.isLocalizedRuleDescriptor("语言黑名单", "lang:en"))
        assertTrue(LocalizedText.isLocalizedRuleDescriptor("名称字符", NameSymbolDictionary.PRESET_ANY_FLAG))

        // Ordinary keyword / cloud / literal name-symbol rules must remain verbatim even when colliding with keys
        assertFalse(LocalizedText.isLocalizedRuleDescriptor("自定义", "lang:ja"))
        assertFalse(LocalizedText.isLocalizedRuleDescriptor("常规屏蔽词", "lang:ja"))
        assertFalse(LocalizedText.isLocalizedRuleDescriptor("自定义", NameSymbolDictionary.PRESET_ANY_FLAG))
        assertFalse(LocalizedText.isLocalizedRuleDescriptor("自定义", "正文"))
        assertFalse(LocalizedText.isLocalizedRuleDescriptor("名称字符", "lang:ja"))
        assertFalse(LocalizedText.isLocalizedRuleDescriptor("名称字符", "正文"))
        assertFalse(LocalizedText.isLocalizedRuleDescriptor("语言过滤", "ja"))
    }
}
