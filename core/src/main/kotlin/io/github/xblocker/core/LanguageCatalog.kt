package io.github.xblocker.core

import java.util.Locale

data class LanguageEntry(
    val code: String,
    val nameZhHans: String,
    val nameZhHant: String,
    val nameEn: String,
    val nativeName: String,
    val keywords: String = "",
)

/** Curated catalog of tweet languages with X code normalization and Unicode script detection. */
object LanguageCatalog {
    val languages: List<LanguageEntry> = listOf(
        LanguageEntry("ar", "阿拉伯语", "阿拉伯語", "Arabic", "العربية", "arabic saudi arabia"),
        LanguageEntry("hi", "印地语", "印地語", "Hindi", "हिन्दी", "hindi india"),
        LanguageEntry("ja", "日语", "日語", "Japanese", "日本語", "japanese nihongo"),
        LanguageEntry("ko", "韩语", "韓語", "Korean", "한국어", "korean hangul"),
        LanguageEntry("en", "英语", "英語", "English", "English", "english us uk"),
        LanguageEntry("zh", "中文", "中文", "Chinese", "中文", "chinese mandarin cantonese"),
        LanguageEntry("es", "西班牙语", "西班牙語", "Spanish", "Español", "spanish espanol"),
        LanguageEntry("pt", "葡萄牙语", "葡萄牙語", "Portuguese", "Português", "portuguese brazil"),
        LanguageEntry("fr", "法语", "法語", "French", "Français", "french francais"),
        LanguageEntry("de", "德语", "德語", "German", "Deutsch", "german deutsch"),
        LanguageEntry("ru", "俄语", "俄語", "Russian", "Русский", "russian cyrillic"),
        LanguageEntry("tr", "土耳其语", "土耳其語", "Turkish", "Türkçe", "turkish turkiye"),
        LanguageEntry("id", "印度尼西亚语", "印尼語", "Indonesian", "Bahasa Indonesia", "indonesian indo"),
        LanguageEntry("th", "泰语", "泰語", "Thai", "ไทย", "thai"),
        LanguageEntry("vi", "越南语", "越南語", "Vietnamese", "Tiếng Việt", "vietnamese"),
        LanguageEntry("fa", "波斯语", "波斯語", "Persian", "فارسی", "persian farsi iran"),
        LanguageEntry("ur", "乌尔都语", "烏爾都語", "Urdu", "اردو", "urdu pakistan"),
        LanguageEntry("he", "希伯来语", "希伯來語", "Hebrew", "עברית", "hebrew israel"),
        LanguageEntry("uk", "乌克兰语", "烏克蘭語", "Ukrainian", "Українська", "ukrainian ukraine"),
        LanguageEntry("it", "意大利语", "義大利語", "Italian", "Italiano", "italian"),
        LanguageEntry("nl", "荷兰语", "荷蘭語", "Dutch", "Nederlands", "dutch"),
        LanguageEntry("pl", "波兰语", "波蘭語", "Polish", "Polski", "polish"),
        LanguageEntry("tl", "他加禄语 / 菲律宾语", "他加祿語 / 菲律賓語", "Tagalog / Filipino", "Tagalog", "tagalog filipino"),
        LanguageEntry("ms", "马来语", "馬來語", "Malay", "Bahasa Melayu", "malay"),
        LanguageEntry("bn", "孟加拉语", "孟加拉語", "Bengali", "বাংলা", "bengali bangla"),
        LanguageEntry("ta", "泰米尔语", "泰米爾語", "Tamil", "தமிழ்", "tamil"),
        LanguageEntry("te", "泰卢固语", "泰盧固語", "Telugu", "తెలుగు", "telugu"),
        LanguageEntry("mr", "马拉地语", "馬拉地語", "Marathi", "मराठी", "marathi"),
        LanguageEntry("gu", "古吉拉特语", "古吉拉特語", "Gujarati", "ગુજરાતી", "gujarati"),
        LanguageEntry("pa", "旁遮普语", "旁遮普語", "Punjabi", "ਪੰਜਾਬੀ", "punjabi"),
        LanguageEntry("kn", "卡纳达语", "卡納達語", "Kannada", "ಕನ್ನಡ", "kannada"),
        LanguageEntry("ml", "马拉雅拉姆语", "馬拉雅拉姆語", "Malayalam", "മലയാളം", "malayalam"),
        LanguageEntry("my", "缅甸语", "緬甸語", "Burmese", "မြန်မာဘာသာ", "burmese myanmar"),
        LanguageEntry("km", "高棉语", "高棉語", "Khmer", "ភាសាខ្មែរ", "khmer cambodian"),
        LanguageEntry("lo", "老挝语", "寮語", "Lao", "ລາວ", "lao"),
        LanguageEntry("el", "希腊语", "希臘語", "Greek", "Ελληνικά", "greek"),
        LanguageEntry("sv", "瑞典语", "瑞典語", "Swedish", "Svenska", "swedish"),
        LanguageEntry("no", "挪威语", "挪威語", "Norwegian", "Norsk", "norwegian"),
        LanguageEntry("da", "丹麦语", "丹麥語", "Danish", "Dansk", "danish"),
        LanguageEntry("fi", "芬兰语", "芬蘭語", "Finnish", "Suomi", "finnish"),
        LanguageEntry("cs", "捷克语", "捷克語", "Czech", "Čeština", "czech"),
        LanguageEntry("ro", "罗马尼亚语", "羅馬尼亞語", "Romanian", "Română", "romanian"),
        LanguageEntry("hu", "匈牙利语", "匈牙利語", "Hungarian", "Magyar", "hungarian"),
        LanguageEntry("bg", "保加利亚语", "保加利亞語", "Bulgarian", "Български", "bulgarian"),
        LanguageEntry("sr", "塞尔维亚语", "塞爾維亞語", "Serbian", "Српски", "serbian"),
        LanguageEntry("hr", "克罗地亚语", "克羅埃西亞語", "Croatian", "Hrvatski", "croatian"),
        LanguageEntry("ka", "格鲁吉亚语", "喬治亞語", "Georgian", "ქართული", "georgian"),
        LanguageEntry("hy", "亚美尼亚语", "亞美尼亞語", "Armenian", "Հայերեն", "armenian"),
        LanguageEntry("ca", "加泰罗尼亚语", "加泰隆尼亞語", "Catalan", "Català", "catalan"),
    )

    private val byCodeMap: Map<String, LanguageEntry> = languages.associateBy { it.code }
    val allCodes: Set<String> = byCodeMap.keys

    private val sentinelCodes = setOf("und", "zxx", "qme", "qht", "qam", "qct", "qst", "art")
    private val nonLinguisticTokens = Regex("https?://\\S+|@[A-Za-z0-9_]+|#\\S+")

    fun byCode(code: String): LanguageEntry? = byCodeMap[normalizeCode(code)]

    fun normalizeCode(raw: String): String {
        val cleaned = raw.trim().lowercase(Locale.ROOT)
        if (cleaned.isEmpty()) return ""
        val base = cleaned.substringBefore('-').substringBefore('_')
        if (base in sentinelCodes) return ""
        return when (base) {
            "in" -> "id"
            "iw" -> "he"
            "fil" -> "tl"
            "nb", "nn" -> "no"
            else -> base
        }
    }

    private fun isBaseLetter(cp: Int): Boolean = when (Character.getType(cp)) {
        Character.UPPERCASE_LETTER.toInt(),
        Character.LOWERCASE_LETTER.toInt(),
        Character.TITLECASE_LETTER.toInt(),
        Character.OTHER_LETTER.toInt(),
        -> true
        else -> false
    }

    /** Detects unambiguous single-language scripts when X omits or marks lang="und"; shared scripts stay indeterminate. */
    fun detectScriptLanguage(text: String): String {
        if (text.isBlank()) return ""
        val cleaned = nonLinguisticTokens.replace(text, " ")
        var kana = 0
        var hangul = 0
        var han = 0
        var thai = 0
        var bengali = 0
        var tamil = 0
        var telugu = 0
        var gujarati = 0
        var gurmukhi = 0
        var kannada = 0
        var malayalam = 0
        var hebrew = 0
        var greek = 0
        var myanmar = 0
        var khmer = 0
        var lao = 0
        var georgian = 0
        var armenian = 0

        var offset = 0
        while (offset < cleaned.length) {
            val cp = cleaned.codePointAt(offset)
            offset += Character.charCount(cp)
            // Ignore punctuation, symbols, combining marks, modifier letters, and invisible Hangul fillers.
            if (!isBaseLetter(cp) || cp == 0x115F || cp == 0x1160 || cp == 0x3164 || cp == 0xFFA0) continue
            when (Character.UnicodeScript.of(cp)) {
                Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA -> kana++
                Character.UnicodeScript.HANGUL -> hangul++
                Character.UnicodeScript.HAN -> han++
                Character.UnicodeScript.THAI -> thai++
                Character.UnicodeScript.BENGALI -> bengali++
                Character.UnicodeScript.TAMIL -> tamil++
                Character.UnicodeScript.TELUGU -> telugu++
                Character.UnicodeScript.GUJARATI -> gujarati++
                Character.UnicodeScript.GURMUKHI -> gurmukhi++
                Character.UnicodeScript.KANNADA -> kannada++
                Character.UnicodeScript.MALAYALAM -> malayalam++
                Character.UnicodeScript.HEBREW -> hebrew++
                Character.UnicodeScript.GREEK -> if (cp in 0x0370..0x03FF || cp in 0x1F00..0x1FFF) greek++
                Character.UnicodeScript.MYANMAR -> myanmar++
                Character.UnicodeScript.KHMER -> khmer++
                Character.UnicodeScript.LAO -> lao++
                Character.UnicodeScript.GEORGIAN -> georgian++
                Character.UnicodeScript.ARMENIAN -> armenian++
                else -> Unit
            }
        }

        val candidates = listOf(
            "ja" to kana,
            "ko" to hangul,
            "th" to thai,
            "bn" to bengali,
            "ta" to tamil,
            "te" to telugu,
            "gu" to gujarati,
            "pa" to gurmukhi,
            "kn" to kannada,
            "ml" to malayalam,
            "he" to hebrew,
            "el" to greek,
            "my" to myanmar,
            "km" to khmer,
            "lo" to lao,
            "ka" to georgian,
            "hy" to armenian,
            "zh" to if (kana == 0 && hangul == 0) han else 0,
        )
        val best = candidates.maxByOrNull { it.second } ?: return ""
        return if (best.second > 0) best.first else ""
    }

    fun resolveLanguage(langField: String, text: String): String =
        normalizeCode(langField).ifEmpty { detectScriptLanguage(text) }
}
