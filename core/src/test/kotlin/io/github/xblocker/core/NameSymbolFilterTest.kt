package io.github.xblocker.core

import org.json.JSONObject
import org.junit.jupiter.api.Test
import kotlin.test.*

class NameSymbolFilterTest {
    private fun engine(
        enabled: Boolean = true,
        blockNameChars: Boolean = true,
        presets: Set<String> = emptySet(),
        symbols: Set<String> = emptySet(),
        onlyReplies: Boolean = true,
        checkNames: Boolean = true,
        whitelist: Set<String> = emptySet(),
    ) = RuleEngine(
        FilterSettings(
            enabled = enabled,
            cloudEnabled = false,
            onlyReplies = onlyReplies,
            checkNames = checkNames,
            blockNameChars = blockNameChars,
            nameCharPresets = presets,
            nameCharSymbols = symbols,
            whitelist = whitelist,
        ),
        "",
    )

    @Test fun `dictionary categories are non-empty, tokens are unique, and presets are valid`() {
        assertTrue(NameSymbolDictionary.categories.isNotEmpty())
        val allTokens = NameSymbolDictionary.categories.flatMap { cat ->
            assertTrue(cat.items.isNotEmpty(), "Category ${cat.id} should not be empty")
            cat.items.map { it.token }
        }
        assertEquals(allTokens.size, allTokens.toSet().size, "Dictionary tokens must be unique")
        assertEquals(7, NameSymbolDictionary.categories.size)
        assertEquals(7, NameSymbolDictionary.presets.size)
        assertEquals(NameSymbolDictionary.presetIds, NameSymbolDictionary.presets.map { it.id }.toSet())
    }

    @Test fun `matches flags, signs, decorative symbols, and custom strings`() {
        val tokens = listOf("🏳️‍🌈", "🏳️‍⚧️", "🏴‍☠️", "🏴󠁧󠁢󠁥󠁮󠁧󠁿", "🇺🇦", "🍉", "☭", "₿", "𝕏", "꧁", ".eth", "customTag")
        val e = engine(symbols = tokens.toSet())
        for (token in tokens) {
            val hit = e.match(Tweet("1", "clean body", name = "User $token Name", handle = "user1", isReply = false))
            assertNotNull(hit, "Expected match for $token")
            assertEquals("名称字符", hit.category)
            assertEquals("昵称", hit.reason)
            assertEquals(token, hit.rule)
        }
        val handleHit = e.match(Tweet("2", "clean", name = "Plain", handle = "alice.eth", isReply = false))
        assertNotNull(handleHit)
        assertEquals("用户名", handleHit.reason)
        assertEquals(".eth", handleHit.rule)
    }

    @Test fun `variation selector normalization matches with or without FE0F`() {
        val e1 = engine(symbols = setOf("☠️", "🏳️‍🌈"))
        assertNotNull(e1.match(Tweet("1", "hi", name = "Pirate ☠", handle = "a")))
        assertNotNull(e1.match(Tweet("2", "hi", name = "Pride 🏳‍🌈", handle = "b")))

        val e2 = engine(symbols = setOf("☠"))
        assertNotNull(e2.match(Tweet("3", "hi", name = "Pirate ☠️", handle = "c")))
    }

    @Test fun `boundary safety prevents false partial matches inside ZWJ, tag, or RI sequences`() {
        assertNull(engine(symbols = setOf("🏳️")).match(Tweet("1", "hi", name = "Alice 🏳️‍🌈", handle = "a")))
        assertNull(engine(symbols = setOf("🏴")).match(Tweet("2", "hi", name = "Bob 🏴‍☠️", handle = "b")))
        assertNull(engine(symbols = setOf("🏴")).match(Tweet("3", "hi", name = "Carol 🏴󠁧󠁢󠁥󠁮󠁧󠁿", handle = "c")))
        assertNull(engine(symbols = setOf("🌈")).match(Tweet("4", "hi", name = "Dave 🏳️‍🌈", handle = "d")))
        assertNull(engine(symbols = setOf("🇸🇺")).match(Tweet("5", "hi", name = "Eve 🇺🇸🇺🇦", handle = "e")))
        // Standalone flags still match when actually standalone
        assertNotNull(engine(symbols = setOf("🏳️")).match(Tweet("6", "hi", name = "Surrender 🏳️", handle = "f")))
        assertNotNull(engine(symbols = setOf("🏴")).match(Tweet("7", "hi", name = "Flag 🏴", handle = "g")))
        // Stray ZWJ or tag characters must not bypass textual dictionary / custom tokens or standalone emojis
        assertNotNull(engine(symbols = setOf(".eth")).match(Tweet("8", "hi", name = "Alice.eth\u200D", handle = "h")))
        assertNotNull(engine(symbols = setOf(".eth")).match(Tweet("9", "hi", name = "Alice.eth\u200D🌈", handle = "i")))
        assertNotNull(engine(symbols = setOf("INFP")).match(Tweet("10", "hi", name = "\u200DINFP", handle = "j")))
        assertNotNull(engine(symbols = setOf("INFP")).match(Tweet("11", "hi", name = "🏳️\u200DINFP", handle = "k")))
        assertNotNull(engine(symbols = setOf("🏳️")).match(Tweet("12", "hi", name = "Alice 🏳️\u200D", handle = "l")))
        assertNotNull(engine(symbols = setOf("🌈")).match(Tweet("13", "hi", name = "Alice\u200D🌈", handle = "m")))
        assertNotNull(engine(symbols = setOf("🍉")).match(Tweet("14", "hi", name = "Alice 🍉\uDB40\uDC61", handle = "n")))
        // Non-emoji symbols and non-ZWJ emoji pairs cannot be bypassed by inserting U+200D between them
        assertNotNull(engine(symbols = setOf("★")).match(Tweet("15", "hi", name = "Alice ★\u200D★", handle = "o")))
        assertNotNull(engine(symbols = setOf("🍉")).match(Tweet("16", "hi", name = "Alice 🍉\u200D🍉", handle = "p")))
        assertNotNull(engine(symbols = setOf("🌈")).match(Tweet("17", "hi", name = "Alice 🌈\u200D🌈", handle = "q")))
        // Unterminated tag characters after black flag do not suppress a standalone black-flag rule
        assertNotNull(engine(symbols = setOf("🏴")).match(Tweet("18", "hi", name = "Alice 🏴\uDB40\uDC61", handle = "r")))
        // Genuine emoji ZWJ and tag sequences remain protected against partial component matches
        assertNull(engine(symbols = setOf("☠️")).match(Tweet("19", "hi", name = "Bob 🏴‍☠️", handle = "s")))
        assertNull(engine(symbols = setOf("⚧️")).match(Tweet("20", "hi", name = "Carol 🏳️‍⚧️", handle = "t")))
        assertNull(engine(symbols = setOf("♀️")).match(Tweet("21", "hi", name = "Runner 🏃‍♀️", handle = "u")))
        assertNull(engine(symbols = setOf("🏴")).match(Tweet("22", "hi", name = "Fan 🏴󠁧󠁢󠁥󠁮󠁧󠁿", handle = "v")))
    }

    @Test fun `all six presets match target characters and spare normal multilingual names`() {
        val normalNames = listOf("Alice Bob", "张三 李四", "山田太郎", "김철수", "Nguyễn Văn A", "สมชาย", "مرحبا")
        for (preset in NameSymbolDictionary.presetIds) {
            val e = engine(presets = setOf(preset))
            for (normal in normalNames) {
                assertNull(e.match(Tweet("1", "hi", name = normal, handle = "normal")), "$preset should not match $normal")
            }
        }

        // PRESET_ANY_FLAG
        val flagEngine = engine(presets = setOf(NameSymbolDictionary.PRESET_ANY_FLAG))
        assertNotNull(flagEngine.match(Tweet("1", "hi", name = "User 🇺🇸", handle = "a")))
        assertNotNull(flagEngine.match(Tweet("2", "hi", name = "User 🏳️‍🌈", handle = "b")))
        assertNotNull(flagEngine.match(Tweet("3", "hi", name = "User 🚩", handle = "c")))

        // PRESET_FANCY_FONT
        val fancyEngine = engine(presets = setOf(NameSymbolDictionary.PRESET_FANCY_FONT))
        assertNotNull(fancyEngine.match(Tweet("1", "hi", name = "𝐀𝐥𝐢𝐜𝐞", handle = "a")))
        assertNotNull(fancyEngine.match(Tweet("2", "hi", name = "𝕏User", handle = "b")))
        assertNotNull(fancyEngine.match(Tweet("3", "hi", name = "ℯxample", handle = "c")))

        // PRESET_ENCLOSED
        val enclosedEngine = engine(presets = setOf(NameSymbolDictionary.PRESET_ENCLOSED))
        assertNotNull(enclosedEngine.match(Tweet("1", "hi", name = "Ⓐlice", handle = "a")))
        assertNotNull(enclosedEngine.match(Tweet("2", "hi", name = "🅰lice", handle = "b")))
        assertNotNull(enclosedEngine.match(Tweet("3", "hi", name = "㊙️Bot", handle = "c")))

        // PRESET_ZALGO
        val zalgoEngine = engine(presets = setOf(NameSymbolDictionary.PRESET_ZALGO))
        assertNotNull(zalgoEngine.match(Tweet("1", "hi", name = "A\u0338\u0321\u032Alice", handle = "a")))
        // Normal stacked Vietnamese diacritics (2 marks) should not trigger Zalgo threshold (3)
        assertNull(zalgoEngine.match(Tweet("2", "hi", name = "e\u0302\u0301", handle = "b")))

        // PRESET_INVISIBLE
        val invisibleEngine = engine(presets = setOf(NameSymbolDictionary.PRESET_INVISIBLE))
        assertNotNull(invisibleEngine.match(Tweet("1", "hi", name = "Ali\u200Bce", handle = "a")))
        assertNotNull(invisibleEngine.match(Tweet("2", "hi", name = "Ali\u202Ece", handle = "b")))
        assertNotNull(invisibleEngine.match(Tweet("3", "hi", name = "\u3164", handle = "c")))
        // ZWJ flags must not trigger PRESET_INVISIBLE
        assertNull(invisibleEngine.match(Tweet("4", "hi", name = "Alice 🏳️‍🌈", handle = "d")))

        // PRESET_LGBTQ
        val lgbtqEngine = engine(presets = setOf(NameSymbolDictionary.PRESET_LGBTQ))
        for (sample in listOf(
            "User 🏳️‍🌈", "User 🏳️‍⚧️", "⚢User", "⚣User", "⚥User", "⚧️User", "⚲User",
            "🩷💜💙", "💛🤍💜🖤", "❤️🧡🤍🩷💜",
            "🩵🩷🤍🩷🩵", "💚🤍🩵💙", "🟦🩷⬜🩷🟦", "💛💜", "🟡🟣",
        )) {
            assertNotNull(lgbtqEngine.match(Tweet("1", "hi", name = sample, handle = "a")), "Expected PRESET_LGBTQ match for $sample")
        }
        for (spared in listOf("Alice ♀️", "Bob ♂️", "Weather 🌈", "Sweet 🍬", "Ocean 🦈")) {
            assertNull(lgbtqEngine.match(Tweet("2", "hi", name = spared, handle = "b")), "PRESET_LGBTQ should spare standalone $spared")
        }

        // PRESET_DECORATIVE
        val decoEngine = engine(presets = setOf(NameSymbolDictionary.PRESET_DECORATIVE))
        assertNotNull(decoEngine.match(Tweet("1", "hi", name = "★Alice★", handle = "a")))
        assertNotNull(decoEngine.match(Tweet("2", "hi", name = "꧁Alice꧂", handle = "b")))
        assertNotNull(decoEngine.match(Tweet("3", "hi", name = "✞Alice", handle = "c")))
    }

    @Test fun `lgbtq and community identity dictionary tokens match case-insensitively`() {
        val e = engine(symbols = setOf("ΘΔ", "♈", "they/them", "DNI", "INFP", "🏳️‍⚧️", "💛🤍💜🖤"))
        assertNotNull(e.match(Tweet("1", "hi", name = "Wolf ΘΔ", handle = "a")))
        assertNotNull(e.match(Tweet("2", "hi", name = "Aries ♈", handle = "b")))
        assertNotNull(e.match(Tweet("3", "hi", name = "Alex (They/Them)", handle = "c")))
        assertNotNull(e.match(Tweet("4", "hi", name = "User · dni", handle = "d")))
        assertNotNull(e.match(Tweet("5", "hi", name = "infp | art", handle = "e")))
        assertNotNull(e.match(Tweet("6", "hi", name = "Trans 🏳️‍⚧️", handle = "f")))
        assertNotNull(e.match(Tweet("7", "hi", name = "NB 💛🤍💜🖤", handle = "g")))
    }

    @Test fun `chinese mtf markers, hard-to-type symbols, and all 16 mbti tags work without duplicates`() {
        val mtfEngine = engine(symbols = setOf("🍬", "🦈", "MtF", "HRT", "药娘", "吃糖", "🩵🩷🤍🩷🩵", "𐙚", "♰", "⛧", "Ⓐ", "☥"))
        for (sample in listOf("糖糖🍬", "Blahaj🦈", "Alice | mtf", "hrt日记", "小药娘", "今天吃糖了", "🩵🩷🤍🩷🩵", "bow𐙚", "goth♰", "star⛧", "Ⓐarch", "☥ankh")) {
            assertNotNull(mtfEngine.match(Tweet("1", "hi", name = sample, handle = "u")), "Expected match for $sample")
        }
        val mbti = listOf("INFP", "INTJ", "ENFP", "ENTP", "INFJ", "INTP", "ISFP", "ISTP", "ENFJ", "ENTJ", "ISFJ", "ISTJ", "ESFP", "ESTP", "ESFJ", "ESTJ")
        assertTrue(NameSymbolDictionary.allTokens.containsAll(mbti))
    }

    @Test fun `independent of onlyReplies and checkNames, ignores tweet body, checks repost author, respects whitelist`() {
        val e = engine(symbols = setOf("★"), onlyReplies = true, checkNames = false, whitelist = setOf("goodguy"))
        // Matches top-level tweet even when onlyReplies=true and checkNames=false
        assertNotNull(e.match(Tweet("1", "clean", name = "★Spammer", handle = "spammer", isReply = false)))
        // Does NOT match tweet body text
        assertNull(e.match(Tweet("2", "★ in body", name = "Plain", handle = "plain", isReply = true)))
        // Respects whitelist
        assertNull(e.match(Tweet("3", "clean", name = "★Good", handle = "GoodGuy", isReply = false)))
        // Checks reposted original author's name and reports original handle
        val repost = Tweet(
            id = "4",
            text = "clean",
            name = "Friend",
            handle = "friend",
            hasRepostedTweet = true,
            repostedAuthorName = "★Origin",
            repostedAuthorHandle = "origin_bad",
        )
        val repostHit = e.match(repost)
        assertNotNull(repostHit)
        assertEquals("origin_bad", repostHit.targetHandle)

        // Disabled states
        assertNull(engine(enabled = false, blockNameChars = true, symbols = setOf("★")).match(Tweet("5", "hi", name = "★", handle = "a")))
        assertNull(engine(enabled = true, blockNameChars = false, symbols = setOf("★")).match(Tweet("6", "hi", name = "★", handle = "a")))
    }

    @Test fun `config defaults off and roundtrips presets and invisible characters`() {
        val defaults = FilterSettings()
        assertFalse(defaults.blockNameChars)
        assertTrue(defaults.nameCharPresets.isEmpty())
        assertTrue(defaults.nameCharSymbols.isEmpty())
        assertFalse(ConfigCodec.decode(JSONObject("""{"enabled":true}""")).blockNameChars)

        val settings = FilterSettings(
            blockNameChars = true,
            nameCharPresets = setOf(NameSymbolDictionary.PRESET_ANY_FLAG, NameSymbolDictionary.PRESET_ZALGO),
            nameCharSymbols = setOf("🏳️‍🌈", "\u3164", "\u200B", "★"),
        )
        val roundtrip = ConfigCodec.decode(ConfigCodec.encode(settings))
        assertEquals(settings, roundtrip)
    }
}
